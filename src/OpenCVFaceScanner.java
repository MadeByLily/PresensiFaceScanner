import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

import org.bytedeco.javacpp.indexer.FloatIndexer;
import org.bytedeco.javacv.Frame;
import org.bytedeco.javacv.Java2DFrameConverter;
import org.bytedeco.javacv.OpenCVFrameConverter;
import org.bytedeco.opencv.opencv_core.*;
import org.bytedeco.opencv.opencv_objdetect.FaceDetectorYN;
import org.bytedeco.opencv.opencv_objdetect.FaceRecognizerSF;

import static org.bytedeco.opencv.global.opencv_core.CV_32FC1;
import static org.bytedeco.opencv.global.opencv_imgcodecs.*;

public class OpenCVFaceScanner implements PemindaiWajah {

    private static final String FILE_YUNET = "model/face_detection_yunet_2023mar.onnx";
    private static final String FILE_SFACE = "model/face_recognition_sface_2021dec.onnx";
    private static final String FILE_FITUR = "model/sface_embeddings.csv";
    private static final String FOLDER_DATASET = "dataset";

    private static final int UKURAN_ALIGNED = 112;
    private static final int UKURAN_WAJAH_MIN = 60; // abaikan wajah kecil di kejauhan
    private static final float AMBANG_DETEKSI = 0.75f;

    // Cosine Similarity SFace: makin TINGGI makin mirip!
    // Standar OpenCV = 0.363. Kita pakai 0.42 agar lebih aman dari salah orang.
    // Jika wajah sendiri sering dianggap "Wajah Baru", turunkan ke 0.36 - 0.38.
    // Jika masih ada yang tertukar, naikkan ke 0.48 - 0.52.
    private double ambangBatas = 0.42;

    private final FaceDetectorYN detector;
    private final FaceRecognizerSF recognizer;
    private final Map<String, List<Mat>> fiturPerNim = new LinkedHashMap<>();

    private final Java2DFrameConverter java2dConverter = new Java2DFrameConverter();
    private final OpenCVFrameConverter.ToMat toMatConverter = new OpenCVFrameConverter.ToMat();

    private int lebarInputTerakhir = 320;
    private int tinggiInputTerakhir = 320;
    private boolean modelTerlatih = false;

    public OpenCVFaceScanner() {
        try {
            Files.createDirectories(Path.of("model"));
            Files.createDirectories(Path.of(FOLDER_DATASET));
        } catch (IOException e) {
            throw new IllegalStateException("Gagal membuat folder model/ atau dataset/", e);
        }

        if (!Files.exists(Path.of(FILE_YUNET)) || !Files.exists(Path.of(FILE_SFACE))) {
            throw new IllegalStateException(
                    "Model AI belum lengkap!\nPastikan 2 file ini ada di folder model/:\n"
                            + "- face_detection_yunet_2023mar.onnx\n"
                            + "- face_recognition_sface_2021dec.onnx");
        }

        try (Size awal = new Size(lebarInputTerakhir, tinggiInputTerakhir)) {
            this.detector = FaceDetectorYN.create(
                    FILE_YUNET, "", awal, AMBANG_DETEKSI, 0.3f, 5000, 0, 0);
        }
        this.recognizer = FaceRecognizerSF.create(FILE_SFACE, "");

        muatModelJikaAda();
    }

    public double getAmbangBatas() {
        return ambangBatas;
    }

    public void setAmbangBatas(double ambangBatas) {
        this.ambangBatas = ambangBatas;
    }

    @Override
    public boolean sudahTerlatih() {
        return modelTerlatih;
    }

    @Override
    public synchronized List<HasilScanWajah> deteksiDanKenali(BufferedImage gambar) {
        List<HasilScanWajah> hasil = new ArrayList<>();
        if (gambar == null) {
            return hasil;
        }

        try (Mat bgr = konversiKeBgr(gambar);
             Mat faces = new Mat()) {

            pastikanUkuranInput(bgr.cols(), bgr.rows());
            detector.detect(bgr, faces);

            if (faces.empty() || faces.rows() == 0) {
                return hasil;
            }

            try (FloatIndexer idx = faces.createIndexer()) {
                for (int i = 0; i < faces.rows(); i++) {
                    int x = Math.max(0, Math.round(idx.get(i, 0)));
                    int y = Math.max(0, Math.round(idx.get(i, 1)));
                    int w = Math.min(Math.round(idx.get(i, 2)), bgr.cols() - x);
                    int h = Math.min(Math.round(idx.get(i, 3)), bgr.rows() - y);

                    if (w < UKURAN_WAJAH_MIN || h < UKURAN_WAJAH_MIN) {
                        continue;
                    }

                    Rectangle area = new Rectangle(x, y, w, h);

                    if (!modelTerlatih) {
                        hasil.add(new HasilScanWajah(null, -1, area));
                        continue;
                    }

                    try (Mat faceRow = faces.row(i);
                         Mat aligned = new Mat();
                         Mat queryFeat = new Mat()) {

                        recognizer.alignCrop(bgr, faceRow, aligned);
                        if (aligned.empty()) {
                            continue;
                        }

                        recognizer.feature(aligned, queryFeat);
                        HasilCocok cocok = cariNimTerdekat(queryFeat);

                        String nim = (cocok.skor >= ambangBatas) ? cocok.nim : null;
                        hasil.add(new HasilScanWajah(nim, cocok.skor, area));
                    }
                }
            }
        }
        return hasil;
    }

    @Override
    public synchronized boolean simpanSampelWajah(BufferedImage gambar, String nim, int nomorSampel)
            throws IOException {
        if (gambar == null || nim == null || nim.isBlank()) {
            return false;
        }

        try (Mat bgr = konversiKeBgr(gambar);
             Mat faces = new Mat()) {

            pastikanUkuranInput(bgr.cols(), bgr.rows());
            detector.detect(bgr, faces);

            if (faces.empty() || faces.rows() == 0) {
                return false;
            }

            List<Integer> indeksValid = new ArrayList<>();
            try (FloatIndexer idx = faces.createIndexer()) {
                for (int i = 0; i < faces.rows(); i++) {
                    int w = Math.round(idx.get(i, 2));
                    int h = Math.round(idx.get(i, 3));
                    if (w >= UKURAN_WAJAH_MIN && h >= UKURAN_WAJAH_MIN) {
                        indeksValid.add(i);
                    }
                }
            }

            // WAJIB tepat 1 wajah agar foto tidak tertukar dengan teman di belakang
            if (indeksValid.size() != 1) {
                return false;
            }

            try (Mat faceRow = faces.row(indeksValid.get(0));
                 Mat aligned = new Mat()) {

                recognizer.alignCrop(bgr, faceRow, aligned);
                if (aligned.empty()) {
                    return false;
                }

                Path folderNim = Path.of(FOLDER_DATASET, nim.trim());
                Files.createDirectories(folderNim);

                // Simpan wajah berwarna yang sudah diluruskan otomatis (112x112 BGR)
                Path fileFoto = folderNim.resolve(nomorSampel + ".png");
                return imwrite(fileFoto.toString(), aligned);
            }
        }
    }

    @Override
    public synchronized void latihModel() throws IOException {
        Path rootDataset = Path.of(FOLDER_DATASET);
        if (!Files.exists(rootDataset)) {
            throw new IOException("Folder dataset belum ada.");
        }

        Map<String, List<Mat>> fiturBaru = new LinkedHashMap<>();
        boolean berhasilSemua = false;

        try {
            List<Path> folderMahasiswa;
            try (Stream<Path> s = Files.list(rootDataset)) {
                folderMahasiswa = s.filter(Files::isDirectory)
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .toList();
            }

            for (Path folderNim : folderMahasiswa) {
                String nim = folderNim.getFileName().toString();
                List<Path> filesFoto;
                try (Stream<Path> s = Files.list(folderNim)) {
                    filesFoto = s.filter(this::adalahFileGambar)
                            .sorted()
                            .toList();
                }

                List<Mat> daftarVektor = new ArrayList<>();
                for (Path fileFoto : filesFoto) {
                    try (Mat img = imread(fileFoto.toString(), IMREAD_COLOR);
                         Mat feat = new Mat()) {

                        if (img.empty()
                                || img.channels() != 3
                                || img.cols() != UKURAN_ALIGNED
                                || img.rows() != UKURAN_ALIGNED) {
                            System.err.println("Lewati foto format lama: " + fileFoto);
                            continue;
                        }

                        recognizer.feature(img, feat);
                        daftarVektor.add(feat.clone());
                    }
                }

                if (!daftarVektor.isEmpty()) {
                    fiturBaru.put(nim, daftarVektor);
                }
            }

            if (fiturBaru.isEmpty()) {
                throw new IOException(
                        "Belum ada foto wajah valid (112x112 berwarna) di folder dataset/.\n"
                                + "Hapus isi folder dataset/ lama lalu daftar wajah ulang.");
            }

            simpanFiturKeCsv(fiturBaru);

            tutupSemuaFitur();
            fiturPerNim.putAll(fiturBaru);
            modelTerlatih = true;
            berhasilSemua = true;
        } finally {
            if (!berhasilSemua) {
                for (List<Mat> list : fiturBaru.values()) {
                    for (Mat m : list) {
                        m.close();
                    }
                }
            }
        }
    }

    @Override
    public int jumlahSampel(String nim) {
        Path folderNim = Path.of(FOLDER_DATASET, nim.trim());
        if (!Files.exists(folderNim)) {
            return 0;
        }
        try (Stream<Path> s = Files.list(folderNim)) {
            return (int) s.filter(this::adalahFileGambar).count();
        } catch (IOException e) {
            return 0;
        }
    }

    private HasilCocok cariNimTerdekat(Mat queryFeat) {
        String nimTerbaik = null;
        double skorTerbaik = -1.0;

        for (Map.Entry<String, List<Mat>> entry : fiturPerNim.entrySet()) {
            List<Double> skorSampel = new ArrayList<>();
            for (Mat sampel : entry.getValue()) {
                if (sampel.cols() != queryFeat.cols()) {
                    continue;
                }
                double s = recognizer.match(queryFeat, sampel, FaceRecognizerSF.FR_COSINE);
                skorSampel.add(s);
            }

            if (skorSampel.isEmpty()) {
                continue;
            }

            // Ambil rata-rata dari 3 skor tertinggi agar stabil (tidak gampang ketipu 1 foto blur)
            skorSampel.sort(Comparator.reverseOrder());
            int ambil = Math.min(3, skorSampel.size());
            double total = 0;
            for (int i = 0; i < ambil; i++) {
                total += skorSampel.get(i);
            }
            double rataSkor = total / ambil;

            if (rataSkor > skorTerbaik) {
                skorTerbaik = rataSkor;
                nimTerbaik = entry.getKey();
            }
        }

        return new HasilCocok(nimTerbaik, skorTerbaik);
    }

    private void muatModelJikaAda() {
        Path pathFitur = Path.of(FILE_FITUR);
        if (!Files.exists(pathFitur)) {
            return;
        }

        Map<String, List<Mat>> temp = new LinkedHashMap<>();
        try {
            List<String> baris = Files.readAllLines(pathFitur, StandardCharsets.UTF_8);
            for (String b : baris) {
                String trimmed = b.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                String[] bagian = trimmed.split(",");
                if (bagian.length < 10) {
                    continue;
                }

                String nim = bagian[0].trim();
                int dim = bagian.length - 1;
                Mat vektor = new Mat(1, dim, CV_32FC1);
                try (FloatIndexer idx = vektor.createIndexer()) {
                    for (int c = 0; c < dim; c++) {
                        idx.put(0, c, Float.parseFloat(bagian[c + 1]));
                    }
                }
                temp.computeIfAbsent(nim, k -> new ArrayList<>()).add(vektor);
            }

            if (!temp.isEmpty()) {
                tutupSemuaFitur();
                fiturPerNim.putAll(temp);
                modelTerlatih = true;
            }
        } catch (Exception e) {
            for (List<Mat> list : temp.values()) {
                for (Mat m : list) {
                    m.close();
                }
            }
            System.err.println("Gagal memuat fitur wajah lama: " + e.getMessage());
            modelTerlatih = false;
        }
    }

    private void simpanFiturKeCsv(Map<String, List<Mat>> map) throws IOException {
        List<String> baris = new ArrayList<>();
        for (Map.Entry<String, List<Mat>> entry : map.entrySet()) {
            String nim = entry.getKey();
            for (Mat feat : entry.getValue()) {
                try (FloatIndexer idx = feat.createIndexer()) {
                    StringBuilder sb = new StringBuilder(nim);
                    for (int c = 0; c < feat.cols(); c++) {
                        sb.append(',').append(idx.get(0, c));
                    }
                    baris.add(sb.toString());
                }
            }
        }
        Files.write(Path.of(FILE_FITUR), baris, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private void pastikanUkuranInput(int width, int height) {
        if (width != lebarInputTerakhir || height != tinggiInputTerakhir) {
            try (Size sz = new Size(width, height)) {
                detector.setInputSize(sz);
            }
            lebarInputTerakhir = width;
            tinggiInputTerakhir = height;
        }
    }

    private Mat konversiKeBgr(BufferedImage img) {
        BufferedImage bgr = img;
        if (img.getType() != BufferedImage.TYPE_3BYTE_BGR) {
            bgr = new BufferedImage(img.getWidth(), img.getHeight(), BufferedImage.TYPE_3BYTE_BGR);
            Graphics2D g = bgr.createGraphics();
            g.drawImage(img, 0, 0, null);
            g.dispose();
        }

        Frame frame = java2dConverter.convert(bgr);
        Mat matAsli = toMatConverter.convert(frame);
        // Clone supaya terpisah dari buffer internal converter & aman di-.close()
        return matAsli.clone();
    }

    private void tutupSemuaFitur() {
        for (List<Mat> list : fiturPerNim.values()) {
            for (Mat m : list) {
                m.close();
            }
        }
        fiturPerNim.clear();
    }

    private boolean adalahFileGambar(Path p) {
        if (!Files.isRegularFile(p)) {
            return false;
        }
        String nama = p.getFileName().toString().toLowerCase();
        return nama.endsWith(".png") || nama.endsWith(".jpg") || nama.endsWith(".jpeg");
    }

    private static class HasilCocok {
        final String nim;
        final double skor;

        HasilCocok(String nim, double skor) {
            this.nim = nim;
            this.skor = skor;
        }
    }
}