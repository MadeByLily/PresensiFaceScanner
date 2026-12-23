import com.github.sarxos.webcam.Webcam;
import com.github.sarxos.webcam.WebcamResolution;

import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.event.AncestorEvent;
import javax.swing.event.AncestorListener;
import javax.swing.table.DefaultTableModel;

public class PresensiFrame extends JFrame {

    // file penyimpanan data (dibuat otomatis)
    private static final String FILE_MAHASISWA = "mahasiswa.csv";
    private static final String FILE_PRESENSI = "presensi.csv";
    private static final String FOLDER_DATASET = "dataset";

    // pengaturan scan & auto-daftar wajah
    private static final int TARGET_SAMPEL_WAJAH = 15;
    private static final int TARGET_KONFIRMASI = 3;
    private static final int TARGET_WAJAH_BARU = 8;
    private static final long JEDA_COOLDOWN_MS = 5000;
    private static final long JEDA_COOLDOWN_POPUP_MS = 10000;
    private static final long JEDA_SAMPEL_MS = 250;

    // data (aman diakses kamera & tampilan secara bersamaan)
    private final Map<String, Mahasiswa> daftar = new ConcurrentHashMap<>();
    private final Set<String> sudahHadir = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> cooldownNim = new ConcurrentHashMap<>();
    private final penyimpanan Penyimpanan = new PenyimpananCSV();
    private PemindaiWajah pemindaiWajah;

    // komponen tampilan (GUI)
    private final JTextField inputNim = new JTextField(12);
    private final JTextField inputNama = new JTextField(16);
    private final JComboBox<String> pilihStatus =
            new JComboBox<>(new String[]{"Hadir", "Terlambat"});
    private final JButton tombolPresensi = new JButton("Presensi");
    private final JButton tombolDaftarWajah = new JButton("Daftar Wajah");
    private final JButton tombolLatih = new JButton("Latih Model");
    private final JButton tombolDataMahasiswa = new JButton("Data Mahasiswa");
    private final JCheckBox cekAutoDaftar = new JCheckBox("Auto-Daftar Wajah Baru", true);
    private final JLabel labelStatus = new JLabel("Status: Menyiapkan kamera...");
    private final DefaultTableModel model =
            new DefaultTableModel(new String[]{"Jam", "NIM", "Nama", "Status"}, 0);
    private final JTable tabel = new JTable(model);
    private final PanelKamera panelKamera = new PanelKamera();

    // kamera & proses background
    private Webcam webcam;
    private volatile boolean berjalan = false;
    private Thread threadKamera;

    // penanda saat sedang merekam wajah baru
    private volatile String nimSedangDaftar = null;
    private volatile int nomorAwalSampel = 0;
    private volatile int jumlahSampelDiambil = 0;
    private long waktuSampelTerakhir = 0;

    // penanda konfirmasi agar tidak salah orang / popup spam
    private String kandidatNim = "";
    private int hitunganKandidat = 0;
    private volatile int hitunganWajahBaru = 0;
    private volatile boolean popupDaftarTerbuka = false;
    private volatile long waktuBolehPopupLagi = 0;

    public PresensiFrame() {
        super("Presensi Face Scanner");
        muatDataMahasiswa();
        pasangKomponen();
        muatPresensiHariIni();
        inisialisasiPemindaiWajah();

        setSize(1120, 620);
        setMinimumSize(new Dimension(880, 480));
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        setLocationRelativeTo(null);

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                hentikanKamera();
            }
        });

        pasangKamera();
    }

    private void muatDataMahasiswa() {
        Path path = Path.of(FILE_MAHASISWA);
        if (!Files.exists(path)) {
            return;
        }
        try {
            List<String> baris = Files.readAllLines(path, StandardCharsets.UTF_8);
            for (String b : baris) {
                String trimmed = b.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                String[] bagian = trimmed.split(",", 2);
                if (bagian.length == 2) {
                    String nim = bagian[0].trim();
                    String nama = bagian[1].trim();
                    if (!nim.isEmpty() && !nama.isEmpty()) {
                        tambahMahasiswa(nim, nama);
                    }
                }
            }
        } catch (IOException e) {
            System.err.println("Gagal membaca " + FILE_MAHASISWA + ": " + e.getMessage());
        }
    }

    private void muatPresensiHariIni() {
        Path path = Path.of(FILE_PRESENSI);
        if (!Files.exists(path)) {
            return;
        }
        String hariIni = LocalDate.now().toString();
        try {
            List<String> baris = Files.readAllLines(path, StandardCharsets.UTF_8);
            for (String b : baris) {
                String trimmed = b.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                String[] bagian = trimmed.split(",", 5);
                if (bagian.length == 5 && bagian[0].trim().equals(hariIni)) {
                    String jam = bagian[1].trim();
                    String nim = bagian[2].trim();
                    String nama = bagian[3].trim();
                    String status = bagian[4].trim();
                    sudahHadir.add(nim);
                    model.addRow(new Object[]{jam, nim, nama, status});
                }
            }
        } catch (IOException e) {
            System.err.println("Gagal membaca " + FILE_PRESENSI + ": " + e.getMessage());
        }
    }

    private void simpanDataMahasiswa() throws IOException {
        List<String> baris = new ArrayList<>();
        daftar.values().stream()
                .sorted(Comparator.comparing(Mahasiswa::getNim))
                .forEach(m -> baris.add(m.getNim() + "," + m.getNama()));
        Files.write(Path.of(FILE_MAHASISWA), baris, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private void tambahMahasiswa(String nim, String nama) {
        daftar.put(nim, new Mahasiswa(nim, nama));
    }

    private String bersihkanTeksCsv(String teks) {
        return teks.replace("\n", " ").replace("\r", " ").replace(",", " ").trim();
    }

    private void pasangKomponen() {
        JPanel barisInput = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 4));
        barisInput.add(new JLabel("NIM:"));
        barisInput.add(inputNim);
        barisInput.add(new JLabel("Nama:"));
        barisInput.add(inputNama);
        barisInput.add(new JLabel("Status:"));
        barisInput.add(pilihStatus);

        JPanel barisTombol = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 4));
        barisTombol.add(tombolPresensi);

        JSeparator pemisah = new JSeparator(SwingConstants.VERTICAL);
        pemisah.setPreferredSize(new Dimension(2, 22));
        barisTombol.add(pemisah);

        barisTombol.add(tombolDaftarWajah);
        barisTombol.add(tombolLatih);
        barisTombol.add(tombolDataMahasiswa);
        barisTombol.add(cekAutoDaftar);

        JPanel atas = new JPanel();
        atas.setLayout(new BoxLayout(atas, BoxLayout.Y_AXIS));
        atas.setBorder(new EmptyBorder(4, 6, 4, 6));
        atas.add(barisInput);
        atas.add(barisTombol);

        tabel.setDefaultEditor(Object.class, null);
        tabel.setRowHeight(24);
        tabel.getColumnModel().getColumn(0).setPreferredWidth(75);
        tabel.getColumnModel().getColumn(1).setPreferredWidth(95);
        tabel.getColumnModel().getColumn(2).setPreferredWidth(140);
        tabel.getColumnModel().getColumn(3).setPreferredWidth(85);

        JScrollPane scrollTabel = new JScrollPane(tabel);
        scrollTabel.setMinimumSize(new Dimension(320, 300));
        panelKamera.setMinimumSize(new Dimension(400, 300));

        JSplitPane splitPane = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, panelKamera, scrollTabel);
        splitPane.setResizeWeight(0.60);
        splitPane.setContinuousLayout(true);

        labelStatus.setBorder(new EmptyBorder(6, 10, 6, 10));
        labelStatus.setFont(labelStatus.getFont().deriveFont(Font.PLAIN, 13f));

        add(atas, BorderLayout.NORTH);
        add(splitPane, BorderLayout.CENTER);
        add(labelStatus, BorderLayout.SOUTH);

        tombolPresensi.addActionListener(new TombolListener());
        inputNim.addActionListener(new ScanListener());
        inputNama.addActionListener(e -> mulaiDaftarWajahManual());
        tombolDaftarWajah.addActionListener(e -> mulaiDaftarWajahManual());
        tombolLatih.addActionListener(e -> latihUlangModel());
        tombolDataMahasiswa.addActionListener(e -> tampilkanDataMahasiswa());
    }

    private void inisialisasiPemindaiWajah() {
        try {
            pemindaiWajah = new OpenCVFaceScanner();
            if (daftar.isEmpty() || !pemindaiWajah.sudahTerlatih()) {
                aturStatus("Siap! Hadapkan 1 wajah saja ke kamera untuk daftar otomatis.");
            } else {
                aturStatus("Model wajah siap (" + daftar.size()
                        + " mahasiswa). Arahkan wajah ke kamera untuk auto hadir.");
            }
        } catch (Exception e) {
            pemindaiWajah = null;
            tombolDaftarWajah.setEnabled(false);
            tombolLatih.setEnabled(false);
            cekAutoDaftar.setSelected(false);
            cekAutoDaftar.setEnabled(false);
            aturStatus("Face scanner nonaktif: " + e.getMessage());
            JOptionPane.showMessageDialog(this, e.getMessage(),
                    "Konfigurasi Face Scanner", JOptionPane.WARNING_MESSAGE);
        }
    }

    private void pasangKamera() {
        webcam = Webcam.getDefault();
        if (webcam == null) {
            aturStatus("Webcam tidak ditemukan. Gunakan input NIM manual.");
            JOptionPane.showMessageDialog(this, "Webcam tidak ditemukan");
            return;
        }

        webcam.setViewSize(WebcamResolution.VGA.getSize());
        berjalan = true;

        threadKamera = new Thread(this::loopKamera, "Thread-Face-Scanner");
        threadKamera.setDaemon(true);
        threadKamera.start();
    }

    private void loopKamera() {
        try {
            if (!webcam.isOpen()) {
                webcam.open();
            }
        } catch (Exception e) {
            aturStatus("Gagal membuka kamera: " + e.getMessage());
            return;
        }

        while (berjalan) {
            BufferedImage gambar = webcam.getImage();
            if (gambar == null) {
                tidurSebentar(50);
                continue;
            }

            List<HasilScanWajah> hasilScan = (pemindaiWajah != null)
                    ? pemindaiWajah.deteksiDanKenali(gambar)
                    : Collections.emptyList();

            // Mode 1: Sedang merekam foto wajah baru (WAJIB 1 wajah saja!)
            String nimAktif = nimSedangDaftar;
            if (nimAktif != null && pemindaiWajah != null) {
                String banner;
                if (hasilScan.isEmpty()) {
                    banner = "Wajah tidak terlihat - hadapkan wajah ke kamera!";
                } else if (hasilScan.size() > 1) {
                    banner = "STOP! Ada " + hasilScan.size() + " wajah - minta teman geser dulu!";
                    aturStatus("Perekaman dijeda sementara: harus tepat 1 wajah saja di kamera.");
                } else {
                    prosesDaftarWajah(gambar);
                    banner = (nimSedangDaftar != null)
                            ? "Merekam " + nimAktif + ": "
                                    + jumlahSampelDiambil + "/" + TARGET_SAMPEL_WAJAH
                                    + " (jangan ada orang lain di belakang)"
                            : "Selesai merekam " + nimAktif + "!";
                }

                panelKamera.tampilkanFrame(gambar, hasilScan, banner, true);
                tidurSebentar(60);
                continue;
            }

            // Mode 2: Presensi otomatis / deteksi wajah baru
            String banner = null;
            if (popupDaftarTerbuka) {
                banner = "Wajah Baru Terdeteksi - Silakan isi NIM & Nama di popup";
            } else if (hitunganWajahBaru >= 2) {
                banner = "Wajah baru terdeteksi (" + hitunganWajahBaru + "/" + TARGET_WAJAH_BARU + ")...";
            }

            panelKamera.tampilkanFrame(gambar, hasilScan, banner, false);
            prosesHasilScan(hasilScan);

            tidurSebentar(70);
        }
    }

    private void prosesDaftarWajah(BufferedImage gambar) {
        long sekarang = System.currentTimeMillis();
        if (sekarang - waktuSampelTerakhir < JEDA_SAMPEL_MS) {
            return;
        }

        String nim = nimSedangDaftar;
        try {
            boolean berhasil = pemindaiWajah.simpanSampelWajah(
                    gambar, nim, nomorAwalSampel + jumlahSampelDiambil + 1);
            if (berhasil) {
                jumlahSampelDiambil++;
                waktuSampelTerakhir = sekarang;
                aturStatus("Merekam wajah " + nim + ": "
                        + jumlahSampelDiambil + "/" + TARGET_SAMPEL_WAJAH
                        + " (miringkan sedikit wajah agar akurat)");

                if (jumlahSampelDiambil >= TARGET_SAMPEL_WAJAH) {
                    nimSedangDaftar = null;
                    kandidatNim = "";
                    hitunganKandidat = 0;
                    hitunganWajahBaru = 0;
                    waktuBolehPopupLagi = System.currentTimeMillis() + 3000;

                    aturStatus("Melatih model pengenalan wajah...");
                    pemindaiWajah.latihModel();

                    SwingUtilities.invokeLater(() -> {
                        aturTombolAksi(true);
                        String nama = daftar.containsKey(nim) ? daftar.get(nim).getNama() : nim;
                        inputNim.setText("");
                        inputNama.setText("");

                        boolean baruHadir = false;
                        if (!sudahHadir.contains(nim)) {
                            cooldownNim.put(nim, System.currentTimeMillis());
                            catatPresensi(nim, (String) pilihStatus.getSelectedItem(), false);
                            baruHadir = sudahHadir.contains(nim);
                        }

                        if (baruHadir) {
                            aturStatus("Selesai! " + nama + " (" + nim + ") terdaftar & otomatis HADIR.");
                            JOptionPane.showMessageDialog(this,
                                    "Pendaftaran wajah " + nama + " (" + nim + ") berhasil!\n"
                                            + "Presensi hari ini langsung tercatat OTOMATIS.\n"
                                            + "Besok tinggal hadapkan wajah ke kamera untuk auto hadir!");
                        } else {
                            aturStatus("Selesai! Data wajah " + nama + " (" + nim + ") berhasil diperbarui.");
                            JOptionPane.showMessageDialog(this,
                                    "Data wajah " + nama + " (" + nim + ") berhasil diperbarui & model sudah dilatih!");
                        }
                    });
                }
            }
        } catch (IOException e) {
            nimSedangDaftar = null;
            waktuBolehPopupLagi = System.currentTimeMillis() + JEDA_COOLDOWN_POPUP_MS;
            SwingUtilities.invokeLater(() -> {
                aturTombolAksi(true);
                aturStatus("Gagal menyimpan/melatih wajah: " + e.getMessage());
                JOptionPane.showMessageDialog(this,
                        "Gagal mendaftarkan wajah: " + e.getMessage());
            });
        }
    }

    private void prosesHasilScan(List<HasilScanWajah> hasilScan) {
        if (pemindaiWajah == null) {
            return;
        }

        if (hasilScan.isEmpty()) {
            kandidatNim = "";
            hitunganKandidat = 0;
            hitunganWajahBaru = 0;
            return;
        }

        // Prioritaskan wajah paling depan / terbesar di layar
        List<HasilScanWajah> terurut = new ArrayList<>(hasilScan);
        terurut.sort((a, b) -> Integer.compare(
                b.getArea().width * b.getArea().height,
                a.getArea().width * a.getArea().height));

        boolean adaDikenal = false;
        if (pemindaiWajah.sudahTerlatih()) {
            for (HasilScanWajah h : terurut) {
                if (!h.dikenal()) {
                    continue;
                }

                String nim = h.getNim();
                Mahasiswa m = daftar.get(nim);
                if (m == null) {
                    continue;
                }

                adaDikenal = true;
                hitunganWajahBaru = 0;

                if (sudahHadir.contains(nim)) {
                    kandidatNim = "";
                    hitunganKandidat = 0;
                    aturStatus(m.getNama() + " (" + nim + ") sudah presensi hari ini.");
                    return;
                }

                long sekarang = System.currentTimeMillis();
                if (sekarang - cooldownNim.getOrDefault(nim, 0L) < JEDA_COOLDOWN_MS) {
                    return;
                }

                if (nim.equals(kandidatNim)) {
                    hitunganKandidat++;
                } else {
                    kandidatNim = nim;
                    hitunganKandidat = 1;
                }

                if (hitunganKandidat >= TARGET_KONFIRMASI) {
                    kandidatNim = "";
                    hitunganKandidat = 0;
                    cooldownNim.put(nim, sekarang);

                    SwingUtilities.invokeLater(() ->
                            catatPresensi(nim, (String) pilihStatus.getSelectedItem(), false));
                }
                return;
            }
        }

        // Popup auto-daftar hanya terbuka kalau tepat 1 wajah di kamera
        if (!adaDikenal) {
            kandidatNim = "";
            hitunganKandidat = 0;

            if (hasilScan.size() > 1) {
                hitunganWajahBaru = 0;
                aturStatus("Ada " + hasilScan.size() + " wajah belum dikenal. Maju satu per satu untuk daftar.");
                return;
            }

            if (cekAutoDaftar.isSelected()
                    && !popupDaftarTerbuka
                    && System.currentTimeMillis() >= waktuBolehPopupLagi) {
                hitunganWajahBaru++;
                aturStatus("Wajah baru terdeteksi (" + hitunganWajahBaru + "/" + TARGET_WAJAH_BARU
                        + "). Tetap hadap kamera untuk daftar otomatis...");

                if (hitunganWajahBaru >= TARGET_WAJAH_BARU) {
                    hitunganWajahBaru = 0;
                    popupDaftarTerbuka = true;
                    SwingUtilities.invokeLater(this::tampilkanPopupWajahBaru);
                }
            } else {
                hitunganWajahBaru = 0;
            }
        }
    }

    private void tampilkanPopupWajahBaru() {
        try {
            if (!berjalan || nimSedangDaftar != null || pemindaiWajah == null) {
                return;
            }

            String nimAwal = inputNim.getText().trim();
            String namaAwal = inputNama.getText().trim();

            while (true) {
                JTextField fieldNim = new JTextField(nimAwal, 16);
                JTextField fieldNama = new JTextField(namaAwal, 16);

                fieldNim.addAncestorListener(new AncestorListener() {
                    @Override
                    public void ancestorAdded(AncestorEvent e) {
                        SwingUtilities.invokeLater(fieldNim::requestFocusInWindow);
                    }
                    @Override public void ancestorRemoved(AncestorEvent e) {}
                    @Override public void ancestorMoved(AncestorEvent e) {}
                });

                JPanel panel = new JPanel(new GridBagLayout());
                GridBagConstraints gbc = new GridBagConstraints();
                gbc.insets = new Insets(4, 4, 4, 4);
                gbc.anchor = GridBagConstraints.WEST;

                gbc.gridx = 0; gbc.gridy = 0; gbc.gridwidth = 2;
                panel.add(new JLabel("Wajah belum dikenal! Pastikan hanya 1 orang di kamera:"), gbc);

                gbc.gridwidth = 1;
                gbc.gridx = 0; gbc.gridy = 1;
                panel.add(new JLabel("NIM:"), gbc);
                gbc.gridx = 1;
                panel.add(fieldNim, gbc);

                gbc.gridx = 0; gbc.gridy = 2;
                panel.add(new JLabel("Nama Lengkap:"), gbc);
                gbc.gridx = 1;
                panel.add(fieldNama, gbc);

                gbc.gridx = 0; gbc.gridy = 3; gbc.gridwidth = 2;
                JLabel info = new JLabel("<html><i>Setelah klik OK, kamera merekam 15 foto &amp; langsung mencatat Hadir.</i></html>");
                info.setForeground(new Color(71, 85, 105));
                panel.add(info, gbc);

                int hasil = JOptionPane.showConfirmDialog(this, panel,
                        "Wajah Baru Terdeteksi!",
                        JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);

                if (hasil != JOptionPane.OK_OPTION) {
                    waktuBolehPopupLagi = System.currentTimeMillis() + JEDA_COOLDOWN_POPUP_MS;
                    aturStatus("Pendaftaran dilewati. Popup akan jeda 10 detik.");
                    return;
                }

                String nim = fieldNim.getText().trim();
                String nama = bersihkanTeksCsv(fieldNama.getText());
                nimAwal = nim;
                namaAwal = nama;

                if (nim.isEmpty()) {
                    JOptionPane.showMessageDialog(this, "NIM tidak boleh kosong.");
                    continue;
                }
                if (!nim.matches("[a-zA-Z0-9_-]+")) {
                    JOptionPane.showMessageDialog(this,
                            "NIM hanya boleh berisi huruf, angka, tanda '-' atau '_' (tanpa spasi/simbol).");
                    continue;
                }

                if (!daftar.containsKey(nim) && nama.isEmpty()) {
                    JOptionPane.showMessageDialog(this, "Nama Lengkap wajib diisi untuk mahasiswa baru.");
                    continue;
                }

                if (daftar.containsKey(nim)) {
                    Mahasiswa lama = daftar.get(nim);
                    String namaTampil = nama.isEmpty() ? lama.getNama() : nama;
                    int konfirm = JOptionPane.showConfirmDialog(this,
                            "NIM " + nim + " sudah terdaftar atas nama \"" + lama.getNama()
                                    + "\".\nTambahkan sampel wajah baru agar lebih akurat"
                                    + (nama.isEmpty() ? "?" : " (nama: \"" + namaTampil + "\")?"),
                            "NIM Sudah Terdaftar", JOptionPane.YES_NO_CANCEL_OPTION);
                    if (konfirm == JOptionPane.CANCEL_OPTION || konfirm == JOptionPane.CLOSED_OPTION) {
                        waktuBolehPopupLagi = System.currentTimeMillis() + JEDA_COOLDOWN_POPUP_MS;
                        return;
                    }
                    if (konfirm == JOptionPane.NO_OPTION) {
                        continue;
                    }
                    if (!nama.isEmpty() && !nama.equals(lama.getNama())) {
                        tambahMahasiswa(nim, nama);
                        simpanDataMahasiswa();
                    }
                } else {
                    tambahMahasiswa(nim, nama);
                    simpanDataMahasiswa();
                }

                mulaiProsesRekam(nim, daftar.get(nim).getNama());
                return;
            }
        } catch (IOException e) {
            waktuBolehPopupLagi = System.currentTimeMillis() + JEDA_COOLDOWN_POPUP_MS;
            JOptionPane.showMessageDialog(this,
                    "Gagal menyimpan data mahasiswa ke " + FILE_MAHASISWA + ": " + e.getMessage());
        } finally {
            hitunganWajahBaru = 0;
            popupDaftarTerbuka = false;
        }
    }

    private void mulaiDaftarWajahManual() {
        if (pemindaiWajah == null || webcam == null || !webcam.isOpen()) {
            JOptionPane.showMessageDialog(this, "Kamera atau face scanner belum siap.");
            return;
        }
        if (nimSedangDaftar != null) {
            return;
        }

        String nim = inputNim.getText().trim();
        if (nim.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Ketik NIM terlebih dahulu.");
            inputNim.requestFocus();
            return;
        }
        if (!nim.matches("[a-zA-Z0-9_-]+")) {
            JOptionPane.showMessageDialog(this,
                    "NIM hanya boleh berisi huruf, angka, tanda '-' atau '_' (tanpa spasi/simbol).");
            inputNim.requestFocus();
            return;
        }

        String namaInput = bersihkanTeksCsv(inputNama.getText());

        try {
            if (!daftar.containsKey(nim)) {
                if (namaInput.isEmpty()) {
                    String hasil = JOptionPane.showInputDialog(this,
                            "NIM " + nim + " belum terdaftar.\nMasukkan Nama Lengkap:",
                            "Daftar Mahasiswa Baru", JOptionPane.QUESTION_MESSAGE);
                    if (hasil == null || bersihkanTeksCsv(hasil).isEmpty()) {
                        return;
                    }
                    namaInput = bersihkanTeksCsv(hasil);
                }
                tambahMahasiswa(nim, namaInput);
                simpanDataMahasiswa();
            } else if (!namaInput.isEmpty() && !namaInput.equals(daftar.get(nim).getNama())) {
                Mahasiswa lama = daftar.get(nim);
                int pilihan = JOptionPane.showConfirmDialog(this,
                        "NIM " + nim + " sudah terdaftar atas nama \"" + lama.getNama()
                                + "\".\nUbah nama menjadi \"" + namaInput
                                + "\" dan tambah sampel wajah baru?",
                        "Konfirmasi Perbarui Data", JOptionPane.YES_NO_CANCEL_OPTION);
                if (pilihan == JOptionPane.CANCEL_OPTION || pilihan == JOptionPane.CLOSED_OPTION) {
                    return;
                }
                if (pilihan == JOptionPane.YES_OPTION) {
                    tambahMahasiswa(nim, namaInput);
                    simpanDataMahasiswa();
                }
            }
        } catch (IOException e) {
            JOptionPane.showMessageDialog(this,
                    "Gagal menyimpan data mahasiswa ke " + FILE_MAHASISWA + ": " + e.getMessage());
            return;
        }

        mulaiProsesRekam(nim, daftar.get(nim).getNama());
    }

    private void mulaiProsesRekam(String nim, String namaAktif) {
        inputNim.setText(nim);
        inputNama.setText(namaAktif);
        aturTombolAksi(false);
        nomorAwalSampel = cariNomorSampelAwal(nim);
        jumlahSampelDiambil = 0;
        waktuSampelTerakhir = 0;
        hitunganWajahBaru = 0;
        nimSedangDaftar = nim;
        aturStatus("Merekam wajah " + namaAktif + " (" + nim + "). Pastikan hanya 1 orang di kamera...");
    }

    private int cariNomorSampelAwal(String nim) {
        Path folder = Path.of(FOLDER_DATASET, nim);
        if (!Files.exists(folder)) {
            return 0;
        }
        int max = 0;
        try (Stream<Path> s = Files.list(folder)) {
            for (Path p : s.toList()) {
                String namaFile = p.getFileName().toString();
                int titik = namaFile.lastIndexOf('.');
                if (titik > 0) {
                    try {
                        int n = Integer.parseInt(namaFile.substring(0, titik));
                        if (n > max) {
                            max = n;
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        } catch (IOException ignored) {
        }
        return max;
    }

    private void tampilkanDataMahasiswa() {
        if (daftar.isEmpty()) {
            JOptionPane.showMessageDialog(this,
                    "Belum ada mahasiswa terdaftar.\n"
                            + "Hadapkan 1 wajah ke kamera untuk daftar otomatis.",
                    "Data Mahasiswa", JOptionPane.INFORMATION_MESSAGE);
            return;
        }

        DefaultTableModel modelDaftar = new DefaultTableModel(
                new String[]{"NIM", "Nama", "Sampel Wajah"}, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return false;
            }
        };

        daftar.values().stream()
                .sorted(Comparator.comparing(Mahasiswa::getNim))
                .forEach(m -> {
                    int jumlah = (pemindaiWajah != null)
                            ? pemindaiWajah.jumlahSampel(m.getNim())
                            : 0;
                    modelDaftar.addRow(new Object[]{m.getNim(), m.getNama(), jumlah + " foto"});
                });

        JTable tabelDaftar = new JTable(modelDaftar);
        tabelDaftar.setRowHeight(22);
        JScrollPane scroll = new JScrollPane(tabelDaftar);
        scroll.setPreferredSize(new Dimension(420, 220));

        JOptionPane.showMessageDialog(this, scroll,
                "Daftar Mahasiswa Terdaftar (" + daftar.size() + " orang)",
                JOptionPane.PLAIN_MESSAGE);
    }

    private void latihUlangModel() {
        if (pemindaiWajah == null) {
            return;
        }

        aturTombolAksi(false);
        aturStatus("Melatih ulang model dari folder dataset/...");

        new SwingWorker<Void, Void>() {
            @Override
            protected Void doInBackground() throws Exception {
                pemindaiWajah.latihModel();
                return null;
            }

            @Override
            protected void done() {
                aturTombolAksi(true);
                try {
                    get();
                    aturStatus("Model wajah berhasil dilatih ulang.");
                    JOptionPane.showMessageDialog(PresensiFrame.this,
                            "Model wajah berhasil dilatih ulang!");
                } catch (Exception e) {
                    String pesan = (e.getCause() != null) ? e.getCause().getMessage() : e.getMessage();
                    aturStatus("Gagal melatih model: " + pesan);
                    JOptionPane.showMessageDialog(PresensiFrame.this,
                            "Gagal melatih model: " + pesan);
                }
            }
        }.execute();
    }

    private void aturTombolAksi(boolean aktif) {
        tombolDaftarWajah.setEnabled(aktif);
        tombolLatih.setEnabled(aktif);
        tombolDataMahasiswa.setEnabled(aktif);
        cekAutoDaftar.setEnabled(aktif);
        inputNim.setEnabled(aktif);
        inputNama.setEnabled(aktif);
    }

    private void aturStatus(String pesan) {
        SwingUtilities.invokeLater(() -> labelStatus.setText("Status: " + pesan));
    }

    private void hentikanKamera() {
        berjalan = false;
        if (webcam != null && webcam.isOpen()) {
            webcam.close();
        }
    }

    private void tidurSebentar(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private void catatPresensi(String nim) {
        catatPresensi(nim, "Hadir");
    }

    private void catatPresensi(String nim, String status) {
        catatPresensi(nim, status, true);
    }

    private void catatPresensi(String nim, String status, boolean tampilkanPopup) {
        try {
            Mahasiswa m = daftar.get(nim);
            if (m == null) {
                throw new IllegalArgumentException("NIM kosong atau tidak terdaftar");
            }
            if (sudahHadir.contains(nim)) {
                throw new PresensiGandaException(m.getNama() + " sudah presensi");
            }
            Presensi p = new Presensi(m, status);
            Penyimpanan.simpan(p);
            sudahHadir.add(nim);
            model.addRow(new Object[]{p.getJam(), nim, m.getNama(), status});
            aturStatus("Berhasil presensi: " + m.getInfo() + " (" + status + ")");
        } catch (IllegalArgumentException | PresensiGandaException e) {
            aturStatus(e.getMessage());
            if (tampilkanPopup) {
                JOptionPane.showMessageDialog(this, e.getMessage());
            }
        } catch (IOException e) {
            aturStatus("Gagal menyimpan data ke CSV");
            if (tampilkanPopup) {
                JOptionPane.showMessageDialog(this, "Gagal menyimpan data");
            }
        }
        if (tampilkanPopup) {
            inputNim.setText("");
            inputNim.requestFocus();
        }
    }

    private class TombolListener implements ActionListener {
        @Override
        public void actionPerformed(ActionEvent e) {
            catatPresensi(inputNim.getText().trim(),
                    (String) pilihStatus.getSelectedItem());
        }
    }

    private class ScanListener implements ActionListener {
        @Override
        public void actionPerformed(ActionEvent e) {
            catatPresensi(inputNim.getText().trim());
        }
    }

    private class PanelKamera extends JPanel {
        private volatile BufferedImage frameTerbaru;
        private volatile List<HasilScanWajah> hasilTerbaru = Collections.emptyList();
        private volatile String bannerAtas = null;
        private volatile boolean modeRekam = false;

        public PanelKamera() {
            setBackground(Color.BLACK);
        }

        public void tampilkanFrame(BufferedImage img, List<HasilScanWajah> hasil,
                                   String banner, boolean modeRekam) {
            this.frameTerbaru = img;
            this.hasilTerbaru = hasil;
            this.bannerAtas = banner;
            this.modeRekam = modeRekam;
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            BufferedImage img = frameTerbaru;
            if (img == null) {
                g.setColor(Color.LIGHT_GRAY);
                g.drawString("Menunggu kamera...", 20, 30);
                return;
            }

            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

            double skala = Math.min(
                    (double) getWidth() / img.getWidth(),
                    (double) getHeight() / img.getHeight());
            int lebar = (int) (img.getWidth() * skala);
            int tinggi = (int) (img.getHeight() * skala);
            int offsetX = (getWidth() - lebar) / 2;
            int offsetY = (getHeight() - tinggi) / 2;

            g2.drawImage(img, offsetX, offsetY, lebar, tinggi, null);

            g2.setStroke(new BasicStroke(2.5f));
            g2.setFont(new Font("SansSerif", Font.BOLD, 13));
            FontMetrics fm = g2.getFontMetrics();

            String nimRekam = nimSedangDaftar;

            for (HasilScanWajah h : hasilTerbaru) {
                Rectangle r = h.getArea();
                int x = offsetX + (int) (r.x * skala);
                int y = offsetY + (int) (r.y * skala);
                int w = (int) (r.width * skala);
                int ht = (int) (r.height * skala);

                Color warna;
                String teks;
                if (modeRekam) {
                    if (hasilTerbaru.size() == 1 && nimRekam != null) {
                        warna = new Color(37, 99, 235); // biru: aman merekam
                        teks = "Merekam: " + nimRekam + " (" + jumlahSampelDiambil + "/" + TARGET_SAMPEL_WAJAH + ")";
                    } else {
                        warna = new Color(220, 38, 38); // merah: lebih dari 1 wajah
                        teks = "Geser dulu! (Harus 1 wajah)";
                    }
                } else if (h.dikenal()) {
                    Mahasiswa m = daftar.get(h.getNim());
                    if (m == null) {
                        warna = new Color(220, 38, 38);
                        teks = String.format("NIM %s tdk ada di CSV (skor %.2f)",
                                h.getNim(), h.getConfidence());
                    } else if (sudahHadir.contains(h.getNim())) {
                        warna = new Color(217, 119, 6);
                        teks = String.format("%s [Sudah Hadir] (skor %.2f)",
                                m.getInfo(), h.getConfidence());
                    } else {
                        warna = new Color(22, 163, 74);
                        teks = String.format("%s (skor %.2f)", m.getInfo(), h.getConfidence());
                    }
                } else {
                    warna = new Color(220, 38, 38);
                    teks = (h.getConfidence() > -1.0)
                            ? String.format("Wajah Baru (skor %.2f)", Math.max(0.0, h.getConfidence()))
                            : "Wajah Baru Terdeteksi";

                }

                g2.setColor(warna);
                g2.drawRoundRect(x, y, w, ht, 8, 8);

                int lebarTeks = fm.stringWidth(teks) + 12;
                int tinggiTeks = fm.getHeight() + 4;
                int xLabel = Math.min(x, Math.max(offsetX, offsetX + lebar - lebarTeks));
                int yLabel = Math.max(offsetY, y - tinggiTeks);
                g2.fillRect(xLabel, yLabel, lebarTeks, tinggiTeks);
                g2.setColor(Color.WHITE);
                g2.drawString(teks, xLabel + 6, yLabel + fm.getAscent() + 2);
            }

            if (bannerAtas != null) {
                Color warnaBanner = bannerAtas.startsWith("STOP!")
                        ? new Color(220, 38, 38, 225)
                        : new Color(37, 99, 235, 220);
                g2.setColor(warnaBanner);
                g2.fillRect(offsetX, offsetY, lebar, 34);
                g2.setColor(Color.WHITE);
                g2.drawString(bannerAtas, offsetX + 12, offsetY + 22);
            }

            g2.dispose();
        }
    }
}
