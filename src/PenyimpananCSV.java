import java.io.IOException;
import java.nio.file.*;
import java.time.LocalDate;

public class PenyimpananCSV implements penyimpanan {
    @Override
    public void simpan(Presensi p) throws IOException {
        String baris = LocalDate.now() + "," + p.getJam() + ","
                + p.getMahasiswa().getNim() + ","
                + p.getMahasiswa().getNama() + "," + p.getStatus() + "\n";
        Files.writeString(Path.of("presensi.csv"), baris,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}