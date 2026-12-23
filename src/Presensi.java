import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

public class Presensi {
    private Mahasiswa mahasiswa;
    private String status;
    private LocalTime jam;

    public Presensi(Mahasiswa mahasiswa, String status) {
        this.mahasiswa = mahasiswa;
        this.status = status;
        this.jam = LocalTime.now();
    }

    public Mahasiswa getMahasiswa() { return mahasiswa; }
    public String getStatus() { return status; }

    public String getJam() {
        return jam.format(DateTimeFormatter.ofPattern("HH:mm:ss"));
    }
}