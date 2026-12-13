package cafebabe;

import cafebabe.Project.Scope;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** In-memory copy and outline index of every project source file, with unsaved editor buffers overlaid. */
public final class Sources {
    public static final class Source {
        public final Path path;
        public final boolean groovy;
        public Scope scope;
        public Text text;
        public long mtime;
        public boolean open;
        public int version;          // editor version while open
        public long stamp;           // bumped on each content change
        public Lexer.Outline outline;

        Source(Path path) {
            this.path = path;
            groovy = path.toString().endsWith(".groovy") || path.toString().endsWith(".gvy");
        }
        public String pkg() { return outline.pkg(); }
        public String fqn(Lexer.Type t) { return pkg().isEmpty() ? t.name() : pkg() + "." + t.name(); }
        public String base() { String n = path.getFileName().toString(); return n.substring(0, n.lastIndexOf('.')); }
        /** Top-level type FQNs; a Groovy script contributes its script class. */
        public List<String> topLevel() {
            List<String> out = new ArrayList<>();
            for (Lexer.Type t : outline.types()) if (t.depth() == 0) out.add(fqn(t));
            if (groovy && out.isEmpty() && Character.isJavaIdentifierStart(base().charAt(0))) out.add(pkg().isEmpty() ? base() : pkg() + "." + base());
            return out;
        }
        @Override public String toString() { return path.getFileName().toString(); }
    }

    private final Map<Path, Source> files = new LinkedHashMap<>();
    private final Map<Scope, Map<String, List<Source>>> packages = new HashMap<>();
    private final Map<Scope, Map<String, Source>> types = new HashMap<>();
    private Project project;
    /** Changes whenever any source changes; caches key off it. */
    public volatile long stamp = 1;
    /** Like stamp, but ignores edits that cannot affect other files' view of Java declarations. */
    public volatile long javaStamp = 1;

    public static boolean isSource(Path p) {
        String n = p.toString();
        return (n.endsWith(".java") || n.endsWith(".groovy") || n.endsWith(".gvy")) && !n.endsWith("module-info.java") && !n.endsWith("package-info.java");
    }

    public synchronized void project(Project p) {
        project = p;
        Map<Path, Source> open = new HashMap<>();
        for (Source s : files.values()) if (s.open) open.put(s.path, s);
        files.clear();
        packages.clear();
        types.clear();
        files.putAll(open);
        for (Source s : open.values()) { s.scope = p.scopeOf(s.path); index(s); }
        rescan();
        stamp++;
        javaStamp++;
    }

    /** Syncs with the disk; returns true if anything changed. */
    public synchronized boolean rescan() {
        if (project == null) return false;
        project.generated();
        Set<Path> seen = new HashSet<>();
        boolean[] changed = {false};
        for (Project.Module m : project.modules) for (Scope sc : List.of(m.main, m.test)) for (Path r : sc.roots()) {
            if (!Files.isDirectory(r)) continue;
            try {
                Files.walkFileTree(r, EnumSet.of(FileVisitOption.FOLLOW_LINKS), 64, new SimpleFileVisitor<>() {
                    @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                        if (!isSource(f) || !seen.add(f)) return FileVisitResult.CONTINUE;
                        Source s = files.get(f);
                        if (s != null && (s.open || s.mtime == a.lastModifiedTime().toMillis())) return FileVisitResult.CONTINUE;
                        changed[0] |= load(f, project.scopeOf(f), a.lastModifiedTime().toMillis()) != null;
                        return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult visitFileFailed(Path f, IOException e) { return FileVisitResult.CONTINUE; }
                });
            } catch (IOException ignored) { }
        }
        for (Source s : new ArrayList<>(files.values())) if (!s.open && !seen.contains(s.path)) { remove(s); changed[0] = true; }
        return changed[0];
    }

    private Source load(Path f, Scope scope, long mtime) {
        try {
            byte[] b = Files.readAllBytes(f);
            Source s = files.get(f);
            if (s == null) s = new Source(f);
            s.mtime = mtime;
            s.scope = scope;
            put(s, new String(b, StandardCharsets.UTF_8));
            return s;
        } catch (IOException e) {
            return null;
        }
    }

    private void put(Source s, String text) {
        if (s.text != null && s.text.s.equals(text) && files.get(s.path) == s) return;
        unindex(s);
        s.text = new Text(text);
        s.outline = Lexer.outline(text, s.groovy);
        s.stamp = ++stamp;
        if (!s.groovy) javaStamp++;
        files.put(s.path, s);
        index(s);
    }

    private void index(Source s) {
        if (s.scope == null) return;
        packages.computeIfAbsent(s.scope, k -> new HashMap<>()).computeIfAbsent(s.pkg(), k -> new ArrayList<>()).add(s);
        for (String n : s.topLevel()) types.computeIfAbsent(s.scope, k -> new HashMap<>()).putIfAbsent(n, s);
    }

    private void unindex(Source s) {
        if (s.scope == null || s.outline == null) return;
        Map<String, List<Source>> p = packages.get(s.scope);
        if (p != null && p.containsKey(s.pkg())) p.get(s.pkg()).remove(s);
        Map<String, Source> t = types.get(s.scope);
        if (t != null) t.values().removeIf(x -> x == s);
    }

    private void remove(Source s) {
        unindex(s);
        files.remove(s.path);
        stamp++;
        javaStamp++;
    }

    public synchronized Source get(Path p) { return p == null ? null : files.get(p); }

    /** A file that can be analysed without taking part in the project. */
    public synchronized Source detached(Path p, String text, Scope scope) {
        Source s = new Source(p);
        s.text = new Text(text);
        s.outline = Lexer.outline(text, s.groovy);
        s.stamp = ++detached;
        s.scope = scope;
        return s;
    }
    private long detached = Long.MIN_VALUE;

    public synchronized List<Source> all() { return new ArrayList<>(files.values()); }

    public synchronized Source open(Path p, String text, int version) {
        Source s = files.get(p);
        if (s == null) {
            s = new Source(p);
            s.scope = project == null ? null : project.scopeOf(p);
        }
        s.open = true;
        s.version = version;
        put(s, text);
        return s;
    }

    public synchronized void close(Path p) {
        Source s = files.get(p);
        if (s == null) return;
        s.open = false;
        // Library files only take part while they are open.
        if (project == null || project.scopeOf(p) == null) remove(s); else changedOnDisk(p);
    }

    public synchronized boolean changedOnDisk(Path p) {
        Source s = files.get(p);
        if (s != null && s.open) return false;
        if (!Files.isRegularFile(p)) {
            if (s == null) return false;
            remove(s);
            return true;
        }
        if (!isSource(p) || project == null) return false;
        Scope sc = project.scopeOf(p);
        if (s == null && (sc == null || sc.roots().stream().noneMatch(p::startsWith))) return false;
        long before = stamp;
        load(p, sc, p.toFile().lastModified());
        return stamp != before;
    }

    public synchronized List<Source> inPackage(Scope scope, String pkg) {
        List<Source> out = new ArrayList<>();
        for (Scope s : scope.visible()) {
            Map<String, List<Source>> m = packages.get(s);
            if (m != null) out.addAll(m.getOrDefault(pkg, List.of()));
        }
        return out;
    }

    public synchronized Set<String> packageNames(Scope scope) {
        Set<String> out = new TreeSet<>();
        for (Scope s : scope.visible()) packages.getOrDefault(s, Map.of()).forEach((k, v) -> { if (!v.isEmpty()) out.add(k); });
        return out;
    }

    /** Source declaring the (possibly nested, '$'-separated) type, as seen from scope; null scope searches everywhere. */
    public synchronized Source type(Scope scope, String fqn) {
        int d = fqn.indexOf('$', fqn.lastIndexOf('.') + 2);
        String top = d > 0 ? fqn.substring(0, d) : fqn;
        for (Scope s : scope == null ? types.keySet() : scope.visible()) {
            Source x = types.getOrDefault(s, Map.of()).get(top);
            if (x != null) return x;
        }
        return null;
    }

    /** Every file visible from the scope. */
    public synchronized List<Source> visible(Scope scope) {
        List<Source> out = new ArrayList<>();
        for (Source s : files.values()) if (s.scope != null && scope.visible().contains(s.scope)) out.add(s);
        return out;
    }

    /** Files whose text contains any of the words and which can see the given scope (null: all). */
    public synchronized List<Source> mentioning(Scope from, Collection<String> words) {
        List<Source> out = new ArrayList<>();
        for (Source s : files.values()) {
            if (from != null && (s.scope == null || !s.scope.visible().contains(from))) continue;
            for (String w : words) if (Text.find(s.text.s, w, 0) >= 0) { out.add(s); break; }
        }
        return out;
    }
}
