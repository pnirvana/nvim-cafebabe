package cafebabe;

import cafebabe.Project.Scope;
import cafebabe.groovy.GroovyAnalyzer;
import cafebabe.java.*;

import org.jetbrains.java.decompiler.main.decompiler.BaseDecompiler;
import org.jetbrains.java.decompiler.main.extern.*;

import java.io.*;
import java.lang.module.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.Manifest;
import java.util.zip.*;

/** Classes outside the project: name index, attached sources and decompilation. */
public final class Library {
    private final Path cache;
    private final Map<Path, Set<String>> classes = new ConcurrentHashMap<>();
    private volatile Map<String, String> jdkClasses;
    private final Map<Path, Map<String, String>> jdkSources = new ConcurrentHashMap<>();
    private final Map<Path, List<Decl>> decls = new ConcurrentHashMap<>();
    /** Extracted library file to the scope it was opened from, so it can be analysed too. */
    public final Map<Path, Scope> origins = new ConcurrentHashMap<>();
    public volatile Path jdk = Path.of(System.getProperty("java.home"));
    public java.util.function.BiConsumer<Scope, Project.Dep> missingSources = (s, d) -> { };

    /** Compiled classes of the project without source; treated like those of a library. */
    Outputs outputs;

    public Library(Path cache) { this.cache = cache.resolve("library"); }

    public boolean contains(Path p) { return p.startsWith(cache); }

    /** Binary names of classes in a jar, excluding anonymous and synthetic ones. */
    public Set<String> classes(Path jar) {
        return classes.computeIfAbsent(jar, j -> {
            Set<String> out = new LinkedHashSet<>();
            if (!Files.isRegularFile(j)) return out;
            try (ZipFile z = new ZipFile(j.toFile())) {
                for (var e = z.entries(); e.hasMoreElements(); ) {
                    String n = e.nextElement().getName();
                    if (!n.endsWith(".class") || n.startsWith("META-INF/") || n.endsWith("-info.class") || n.matches(".*\\$\\d.*")) continue;
                    out.add(n.substring(0, n.length() - 6).replace('/', '.'));
                }
            } catch (IOException e) {
                Log.info("cannot read " + j + ": " + e);
            }
            return out;
        });
    }

    private final Map<Path, Map<String, Boolean>> visibility = new ConcurrentHashMap<>();

    /** Which of these classes of a jar are not public; each class file is read once, up to its access flags. */
    public Set<String> hidden(Path jar, Collection<String> names) {
        Map<String, Boolean> known = visibility.computeIfAbsent(jar, j -> new ConcurrentHashMap<>());
        List<String> unknown = new ArrayList<>();
        for (String n : names) if (!known.containsKey(n)) unknown.add(n);
        if (!unknown.isEmpty()) {
            try (ZipFile z = new ZipFile(jar.toFile())) {
                for (String n : unknown) {
                    ZipEntry x = z.getEntry(n.replace('.', '/') + ".class");
                    boolean pub = true;
                    if (x != null) try (DataInputStream in = new DataInputStream(new BufferedInputStream(z.getInputStream(x)))) {
                        pub = isPublic(in);
                    } catch (IOException | RuntimeException ignored) { }
                    known.put(n, pub);
                }
            } catch (IOException e) {
                for (String n : unknown) known.put(n, true);
            }
        }
        Set<String> out = new HashSet<>();
        for (String n : names) if (!known.getOrDefault(n, true)) out.add(n);
        return out;
    }

    /** Which of these JDK classes (name to module) are not public, read from the running JDK's image. */
    public Set<String> hiddenJdk(Map<String, String> names) {
        Map<String, Boolean> known = visibility.computeIfAbsent(Path.of("jrt:"), j -> new ConcurrentHashMap<>());
        FileSystem jrt = null;
        Set<String> out = new HashSet<>();
        for (var e : names.entrySet()) {
            Boolean pub = known.get(e.getKey());
            if (pub == null) {
                pub = true;
                try {
                    if (jrt == null) jrt = FileSystems.getFileSystem(java.net.URI.create("jrt:/"));
                    try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(jrt.getPath("modules", e.getValue(), e.getKey().replace('.', '/') + ".class"))))) {
                        pub = isPublic(in);
                    }
                } catch (IOException | RuntimeException ignored) { }
                known.put(e.getKey(), pub);
            }
            if (!pub) out.add(e.getKey());
        }
        return out;
    }

    /** Reads a class file up to its access flags. */
    static boolean isPublic(DataInputStream in) throws IOException {
        if (in.readInt() != 0xCAFEBABE) return true;
        in.readInt();
        int count = in.readUnsignedShort();
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1 -> in.skipNBytes(in.readUnsignedShort());
                case 3, 4, 9, 10, 11, 12, 17, 18 -> in.skipNBytes(4);
                case 5, 6 -> { in.skipNBytes(8); i++; }
                case 7, 8, 16, 19, 20 -> in.skipNBytes(2);
                case 15 -> in.skipNBytes(3);
                default -> { return true; }
            }
        }
        return (in.readUnsignedShort() & 0x0001) != 0;
    }

    /** Exported JDK class names to their module. */
    public Map<String, String> jdk() {
        if (jdkClasses == null) synchronized (this) {
            if (jdkClasses != null) return jdkClasses;
            Map<String, String> out = new LinkedHashMap<>();
            for (ModuleReference r : ModuleFinder.ofSystem().findAll()) {
                Set<String> exported = new HashSet<>();
                for (ModuleDescriptor.Exports x : r.descriptor().exports()) if (!x.isQualified()) exported.add(x.source());
                String m = r.descriptor().name();
                if (!m.startsWith("java.") && !m.startsWith("jdk.h")) continue;
                try (ModuleReader rd = r.open()) {
                    rd.list().forEach(n -> {
                        if (!n.endsWith(".class") || n.endsWith("-info.class") || n.matches(".*\\$\\d.*")) return;
                        String c = n.substring(0, n.length() - 6).replace('/', '.');
                        if (exported.contains(c.substring(0, Math.max(0, c.lastIndexOf('.'))))) out.put(c, m);
                    });
                } catch (IOException ignored) { }
            }
            jdkClasses = out;
        }
        return jdkClasses;
    }

    private final Map<Scope, Map<String, List<String>>> byName = new ConcurrentHashMap<>();

    public void reset() { byName.clear(); }

    /** Simple name to fully qualified binary names, over the JDK and the scope's jars. */
    public Map<String, List<String>> names(Scope s) {
        return byName.computeIfAbsent(s, k -> {
            Map<String, List<String>> out = new HashMap<>();
            for (String c : jdk().keySet()) out.computeIfAbsent(Sym.simple(c), n -> new ArrayList<>(1)).add(c);
            for (Path j : k.jars()) for (String c : classes(j)) out.computeIfAbsent(Sym.simple(c), n -> new ArrayList<>(1)).add(c);
            if (outputs != null) for (String c : outputs.names(k)) out.computeIfAbsent(Sym.simple(c), n -> new ArrayList<>(1)).add(c);
            return out;
        });
    }

    private static String top(String fqn) {
        int d = fqn.indexOf('$', fqn.lastIndexOf('.') + 2);
        return d > 0 ? fqn.substring(0, d) : fqn;
    }

    /** The sources archive next to the jar: in the same folder for Maven, in a sibling folder in Gradle's cache. */
    static Path sources(Path jar, String id) {
        Path src = jar.resolveSibling(id + "-sources.jar");
        if (Files.exists(src)) return src;
        Path version = jar.getParent() == null ? null : jar.getParent().getParent();
        if (version == null || !jar.toString().contains("files-2.1")) return null;
        try (var dirs = Files.list(version)) {
            for (Path d : dirs.toList()) if (Files.exists(d.resolve(id + "-sources.jar"))) return d.resolve(id + "-sources.jar");
        } catch (IOException ignored) { }
        return null;
    }

    /** A readable source file for the type, extracted from a sources archive or decompiled. */
    public Path source(Scope scope, String fqn) {
        String top = top(fqn), rel = top.replace('.', '/');
        try {
            for (Path jar : scope == null ? List.<Path>of() : scope.jars()) {
                if (!classes(jar).contains(top)) continue;
                String id = id(jar);
                Path dir = cache.resolve(id);
                Path src = sources(jar, id);
                if (src != null) {
                    for (String ext : new String[] {".java", ".groovy"}) {
                        Path out = dir.resolve(rel + ext);
                        if (Files.exists(out) || extract(src, rel + ext, out)) return known(out, scope);
                    }
                } else {
                    for (Project.Dep d : scope.module.deps) if (jar.equals(d.file())) missingSources.accept(scope, d);
                }
                Path out = cache.resolve(id + DECOMPILED).resolve(rel + ".java");
                if (Files.exists(out) || decompile(jar, rel, out)) return known(out, scope);
                return null;
            }
            Outputs.Found own = scope == null || outputs == null ? null : outputs.find(scope, top);
            if (own != null) {
                Path src = Outputs.source(own.scope(), top);
                if (src != null) return src;
                Path dir = own.scope().output(), out = cache.resolve("classes-" + dir.toString().replaceAll("[^\\w.@-]+", "_") + DECOMPILED).resolve(rel + ".java");
                if (Files.exists(out) && out.toFile().lastModified() < own.file().toFile().lastModified()) { Files.delete(out); decls.remove(out); }
                if (Files.exists(out) || decompile(dir, rel, out)) return known(out, scope);
                return null;
            }
            for (Path home : List.of(jdk, Path.of(System.getProperty("java.home")))) {
                Path zip = home.resolve("lib/src.zip");
                if (!Files.exists(zip)) continue;
                String entry = jdkSources.computeIfAbsent(zip, Library::index).get(rel + ".java");
                if (entry == null) continue;
                Path out = cache.resolve("jdk-" + home.toString().replaceAll("[^\\w.@-]+", "_")).resolve(entry);
                if (Files.exists(out) || extract(zip, entry, out)) return known(out, scope);
            }
        } catch (IOException | RuntimeException e) {
            Log.warn("source of " + fqn, e);
        }
        return null;
    }

    private static final String DECOMPILED = "-decompiled";

    public boolean decompiled(Path p) { return contains(p) && cache.relativize(p).getName(0).toString().endsWith(DECOMPILED); }

    /** Directory of files decompiled from a jar. */
    public Path decompiled(Project.Dep d) { return cache.resolve(id(d.file()) + DECOMPILED); }

    private static String id(Path jar) { return jar.getFileName().toString().replaceAll("\\.jar$", ""); }

    /** The dependency a library file belongs to, or null. */
    public Project.Dep dependency(Project project, Path p) { var e = owner(project, p); return e == null ? null : e.getValue(); }

    private Map.Entry<Scope, Project.Dep> owner(Project project, Path p) {
        if (!contains(p)) return null;
        String id = cache.relativize(p).getName(0).toString().replaceAll(DECOMPILED + "$", "");
        for (Project.Module m : project.modules) for (Project.Dep d : m.deps) if (d.file() != null && !d.reactor() && id(d.file()).equals(id)) return Map.entry(m.test, d);
        return null;
    }

    /** The scope to analyse a library file in: where it was opened from, or a module that uses the library. */
    public Scope origin(Project project, Path p) {
        Scope s = origins.get(p);
        if (s != null && project.modules.contains(s.module)) return s;
        var e = owner(project, p);
        return e == null ? null : e.getKey();
    }

    private Path known(Path p, Scope s) { origins.put(p, s); return p; }

    private static Map<String, String> index(Path zip) {
        Map<String, String> out = new HashMap<>();
        try (ZipFile z = new ZipFile(zip.toFile())) {
            for (var e = z.entries(); e.hasMoreElements(); ) {
                String n = e.nextElement().getName();
                // Either "java.base/java/..." or, before JDK 9, "java/...".
                int i = n.indexOf('/');
                if (n.endsWith(".java")) { out.put(n, n); if (i > 0 && n.substring(0, i).contains(".")) out.putIfAbsent(n.substring(i + 1), n); }
            }
        } catch (IOException ignored) { }
        return out;
    }

    private static boolean extract(Path zip, String entry, Path out) throws IOException {
        try (ZipFile z = new ZipFile(zip.toFile())) {
            ZipEntry e = z.getEntry(entry);
            if (e == null) return false;
            write(out, z.getInputStream(e).readAllBytes());
            return true;
        }
    }

    /** A text file from a jar, copied to where it can be opened; null when it is binary or not there. */
    public Path file(Path jar, String entry) throws IOException {
        Path dir = cache.resolve(id(jar) + "-files"), out = dir.resolve(entry).normalize();
        if (!out.startsWith(dir)) return null;
        try (ZipFile z = new ZipFile(jar.toFile())) {
            ZipEntry e = z.getEntry(entry);
            if (e == null) return null;
            byte[] b = z.getInputStream(e).readAllBytes();
            for (int i = 0; i < Math.min(b.length, 8000); i++) if (b[i] == 0) return null;
            // Always fresh: a snapshot may have changed under the same name.
            if (!Files.exists(out) || !Arrays.equals(Files.readAllBytes(out), b)) { Files.deleteIfExists(out); write(out, b); }
            return out;
        }
    }

    private static void write(Path out, byte[] b) throws IOException {
        Files.createDirectories(out.getParent());
        Files.write(out, b);
        out.toFile().setWritable(false);
    }

    private boolean decompile(Path jar, String rel, Path out) throws IOException {
        Path dir = Files.createTempDirectory("cafebabe-decompile");
        String[] result = {null};
        try {
            if (Files.isDirectory(jar)) {
                Path from = jar.resolve(rel + ".class"), to = dir.resolve(rel).getParent();
                String base = from.getFileName().toString().replaceAll("\\.class$", "");
                Files.createDirectories(to);
                try (var s = Files.list(from.getParent())) {
                    for (Path f : s.toList()) {
                        String n = f.getFileName().toString();
                        if (n.equals(base + ".class") || n.startsWith(base + "$") && n.endsWith(".class")) Files.copy(f, to.resolve(n));
                    }
                }
            } else try (ZipFile z = new ZipFile(jar.toFile())) {
                for (var e = z.entries(); e.hasMoreElements(); ) {
                    ZipEntry x = e.nextElement();
                    if (!x.getName().equals(rel + ".class") && !(x.getName().startsWith(rel + "$") && x.getName().endsWith(".class"))) continue;
                    Path f = dir.resolve(x.getName()).normalize();
                    if (!f.startsWith(dir)) continue;
                    Files.createDirectories(f.getParent());
                    Files.write(f, z.getInputStream(x).readAllBytes());
                }
            }
            IResultSaver saver = new IResultSaver() {
                @Override public void saveFolder(String p) { }
                @Override public void copyFile(String s, String p, String e) { }
                @Override public void saveClassFile(String p, String q, String e, String content, int[] m) { if (q.equals(rel)) result[0] = content; }
                @Override public void createArchive(String p, String a, Manifest m) { }
                @Override public void saveDirEntry(String p, String a, String e) { }
                @Override public void copyEntry(String s, String p, String a, String e) { }
                @Override public void saveClassEntry(String p, String a, String q, String e, String content) { if (q.equals(rel)) result[0] = content; }
                @Override public void closeArchive(String p, String a) { }
            };
            BaseDecompiler d = new BaseDecompiler(saver, new HashMap<>(Map.of(IFernflowerPreferences.INDENT_STRING, "    ")), IFernflowerLogger.NO_OP);
            d.addSource(dir.toFile());
            d.addLibrary(jar.toFile());
            d.decompileContext();
        } finally {
            try (var s = Files.walk(dir)) { s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
        }
        if (result[0] == null) return false;
        write(out, ("// Decompiled from " + (Files.isDirectory(jar) ? jar : jar.getFileName()) + " - no sources attached\n" + result[0]).getBytes(StandardCharsets.UTF_8));
        return true;
    }

    public List<Decl> decls(Path file) {
        return decls.computeIfAbsent(file, f -> {
            try {
                String s = Files.readString(f);
                return f.toString().endsWith(".groovy") ? GroovyAnalyzer.decls(f.toString(), s) : JavaDecls.of(JavaAnalyzer.parse(f.getFileName().toString(), s));
            } catch (IOException e) {
                return List.of();
            }
        });
    }
}
