import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.List;

public interface PemindaiWajah {
    List<HasilScanWajah> deteksiDanKenali(BufferedImage gambar);
    boolean simpanSampelWajah(BufferedImage gambar, String nim, int nomorSampel) throws IOException;
    void latihModel() throws IOException;
    boolean sudahTerlatih();
    int jumlahSampel(String nim);
}