public class Mahasiswa extends Orang {
    private String nim;

    public Mahasiswa(String nim, String nama) {
        super(nama);  //Inheritence mewarisi nama
        this.nim = nim;
    }

    public String getNim() { //encapsulation
        return nim;
    }

    @Override
    public String getInfo() {
        return nim + " - " + getNama();
    }
}