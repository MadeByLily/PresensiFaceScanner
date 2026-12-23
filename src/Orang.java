public abstract class Orang { //kelas abstrak (tidak bisa membuat objek langsung)
    private String nama;

    public Orang(String nama) {
        this.nama = nama;
    }

    public String getNama() { //encapsulation
        return nama;
    }

    public abstract String getInfo();
}