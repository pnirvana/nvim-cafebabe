package h;
public class DbRepo implements Repo {
    public void save(String s) { log(s); }
    void log(String s) { System.out.println(s); }
}
