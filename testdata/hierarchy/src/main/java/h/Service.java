package h;
import java.util.List;
public class Service {
    private final Repo repo;
    private final String first = make();
    public Service(Repo repo) { this.repo = repo; }
    static String make() { return "x"; }
    public void store(String s) { repo.save(s); repo.save(s + make()); }
    public void all(List<String> l) { l.forEach(this::store); l.forEach(x -> store(x)); }
    static Service create() { return new Service(new DbRepo()); }
}
