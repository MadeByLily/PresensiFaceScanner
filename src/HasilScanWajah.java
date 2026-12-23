import java.awt.Rectangle;

public class HasilScanWajah {
    private final String nim;       // null jika wajah belum dikenal
    private final double confidence; // nilai jarak LBPH (makin kecil makin mirip)
    private final Rectangle area;

    public HasilScanWajah(String nim, double confidence, Rectangle area) {
        this.nim = nim;
        this.confidence = confidence;
        this.area = area;
    }

    public String getNim() {
        return nim;
    }

    public double getConfidence() {
        return confidence;
    }

    public Rectangle getArea() {
        return area;
    }

    public boolean dikenal() {
        return nim != null && !nim.isEmpty();
    }
}
