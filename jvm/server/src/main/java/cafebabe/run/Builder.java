package cafebabe.run;

import cafebabe.*;
import cafebabe.Project.Module;
import cafebabe.Project.Scope;
import cafebabe.Sources.Source;
import cafebabe.maven.Jdks;

import com.google.gson.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.function.Consumer;

/**
 * Incremental compiler writing to Maven's own output directories. A source is stale when its class file is
 * missing or older; textual dependents of stale sources are recompiled with it.
 */
public final class Builder {
    public static final class Result {
        public boolean ok = true;
        public int compiled;
        public final List<JsonObject> problems = new ArrayList<>();
        /** Classes written by this build, for hot swap. */
        public final List<String> changed = new ArrayList<>();
        public JsonObject json() { return J.obj("ok", ok, "compiled", compiled, "problems", problems); }
    }

    private final Engine engine;
    private final Path runnerJar;
    private Process worker;
    private BufferedReader out;
    private Writer in;
    private Path workerJdk;
    public volatile Jdks.Jdk jdk;

    public Builder(Engine e, Path dist) {
        engine = e;
        runnerJar = dist.resolve("runner.jar");
    }

    public Path runnerJar() { return runnerJar; }

    public synchronized void stop() {
        if (worker != null) worker.destroy();
        worker = null;
    }

    private void worker() throws IOException {
        if (worker != null && worker.isAlive() && jdk.home().equals(workerJdk)) return;
        stop();
        List<String> c = new ArrayList<>(List.of(jdk.home().resolve("bin/java").toString(), "-Xmx1g", "-Xss4m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1"));
        // Lombok and similar processors reach into javac.
        if (jdk.version() >= 9) for (String p : "api code comp file jvm main model parser processing tree util".split(" ")) c.add("--add-opens=jdk.compiler/com.sun.tools.javac." + p + "=ALL-UNNAMED");
        c.addAll(List.of("-cp", runnerJar.toString(), "cafebabe.runner.CompileWorker"));
        worker = new ProcessBuilder(c).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        workerJdk = jdk.home();
        out = new BufferedReader(new InputStreamReader(worker.getInputStream(), StandardCharsets.UTF_8));
        in = new OutputStreamWriter(worker.getOutputStream(), StandardCharsets.UTF_8);
    }

    /** Compiles a module scope after everything it depends on. */
    public synchronized Result build(Module m, boolean test, boolean full, Consumer<String> progress) throws IOException {
        Result r = new Result();
        if (jdk == null) throw new IOException("No JDK found");
        engine.sources.rescan();
        Set<String> touched = new HashSet<>();
        for (Module u : engine.project.upstream(m)) {
            if ("pom".equals(u.packaging)) continue;
            scope(u.main, full && u == m, touched, r, progress);
            if (!r.ok) return r;
            boolean testJar = u != m && m.deps.stream().anyMatch(d -> d.ga().equals(u.ga()) && "tests".equals(d.classifier()));
            if (testJar || u == m && test) scope(u.test, full && u == m, touched, r, progress);
            if (!r.ok) return r;
        }
        return r;
    }

    /** Fingerprint of everything besides sources that compiled classes depend on. */
    private String setup(Scope s) {
        StringBuilder sb = new StringBuilder(jdk.full()).append(s.module.compiler());
        for (Path p : s.jars()) sb.append(p).append(p.toFile().lastModified());
        return Integer.toHexString(sb.toString().hashCode());
    }

    private static Path classFile(Scope s, String fqn) { return s.output().resolve(fqn.replace('.', '/') + ".class"); }

    private void scope(Scope s, boolean full, Set<String> touched, Result r, Consumer<String> progress) throws IOException {
        resources(s);
        Map<Path, Source> all = new LinkedHashMap<>();
        Path processed = processed(s); // written anew by the annotation processors whenever their classes are compiled
        if (full && processed != null) clear(processed);
        for (Source x : engine.sources.all()) if (x.scope == s && (processed == null || !x.path.startsWith(processed)) && !engine.library.contains(x.path) && Files.exists(x.path)) all.put(x.path, x);
        Path state = s.module.target.resolve(".cafebabe-" + (s.test ? "test" : "main"));
        Set<String> dirty = new HashSet<>();
        Map<String, String> before = new HashMap<>(); // path -> top-level types at the last build
        String setup = setup(s);
        List<String> old = Files.exists(state) ? Files.readAllLines(state) : List.of();
        if (!old.isEmpty() && !old.get(0).equals("#\t" + setup + "\t")) full = true;
        for (String l : old) {
            String[] p = l.split("\t", 3);
            if (p.length < 3 || p[0].equals("#")) continue;
            before.put(p[1], p[2]);
            if (p[0].equals("!")) dirty.add(p[1]);
        }
        Set<Source> stale = new LinkedHashSet<>();
        Set<String> names = new HashSet<>();
        for (Source x : all.values()) {
            long at = x.path.toFile().lastModified();
            boolean out = full || dirty.contains(x.path.toString());
            for (String n : x.topLevel()) out |= Math.max(classFile(s, n).toFile().lastModified(), 0) < at;
            if (out && !x.topLevel().isEmpty()) stale.add(x);
        }
        for (var e : before.entrySet()) {
            Source x = all.get(Path.of(e.getKey()));
            Set<String> gone = new HashSet<>(Arrays.asList(e.getValue().split(",")));
            if (x != null) gone.removeAll(x.topLevel());
            for (String n : gone) if (!n.isEmpty()) { delete(s, n); names.add(Sym.simple(n)); } // removed or renamed types
        }
        for (String t : touched) names.add(Sym.simple(t));
        for (Source x : stale) for (Lexer.Type t : x.outline.types()) names.add(Sym.simple(t.name()));
        // Dependents, widened through subtypes: a changed base class affects users of its subclasses.
        Set<String> seen = new HashSet<>();
        while (!names.isEmpty() && stale.size() < all.size()) {
            seen.addAll(names);
            Set<String> next = new HashSet<>();
            for (Source x : all.values()) {
                if (stale.contains(x) || !mentions(x, names)) continue;
                stale.add(x);
                for (Lexer.Type t : x.outline.types()) {
                    int b = x.text.s.indexOf('{', t.end());
                    String head = x.text.s.substring(t.end(), b < 0 ? x.text.s.length() : b);
                    for (String n : names) if (Text.find(head, n, 0) >= 0) { next.add(Sym.simple(t.name())); break; }
                }
            }
            next.removeAll(seen);
            names = next;
        }
        if (stale.isEmpty()) return;
        progress.accept("Compiling " + stale.size() + " file" + (stale.size() == 1 ? "" : "s") + " in " + s);
        boolean ok = compile(s, stale, r);
        r.compiled += stale.size();
        r.ok &= ok;
        for (Source x : stale) for (String n : x.topLevel()) { touched.add(n); r.changed.add(n); }
        StringBuilder sb = new StringBuilder("#\t" + setup + "\t\n");
        for (Source x : all.values()) sb.append(!ok && stale.contains(x) ? "!" : ".").append('\t').append(x.path).append('\t').append(String.join(",", x.topLevel())).append('\n');
        Files.createDirectories(state.getParent());
        Files.writeString(state, sb);
    }

    /** Folder for the code of annotation processors; null when they are switched off. */
    private static Path processed(Scope s) {
        return "none".equals(J.str(s.module.compiler(), "proc")) ? null : s.module.target.resolve(s.test ? "generated-test-sources/test-annotations" : "generated-sources/annotations");
    }

    private static void clear(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return;
        try (var files = Files.walk(dir)) {
            for (Path f : files.filter(x -> x.toString().endsWith(".java")).toList()) Files.deleteIfExists(f);
        }
    }

    private static boolean mentions(Source x, Set<String> names) {
        for (String n : names) if (Text.find(x.text.s, n, 0) >= 0) return true;
        return false;
    }

    private static void delete(Scope s, String fqn) {
        Path f = classFile(s, fqn);
        String base = Sym.simple(fqn);
        File[] fs = f.getParent().toFile().listFiles((d, n) -> n.equals(base + ".class") || n.startsWith(base + "$") && n.endsWith(".class"));
        if (fs != null) for (File x : fs) x.delete();
    }

    private boolean compile(Scope s, Set<Source> files, Result r) throws IOException {
        worker();
        List<String> a = new ArrayList<>();
        boolean groovy = false;
        for (Source x : files) {
            a.add((x.groovy ? "groovy=" : "java=") + x.path);
            groovy |= x.groovy;
            for (String n : x.topLevel()) if (!n.isEmpty()) delete(s, n);
        }
        a.add("out=" + s.output());
        a.add("cp=" + s.output());
        for (Path p : s.classpath()) a.add("cp=" + p);
        JsonObject c = s.module.compiler();
        int level = s.module.level();
        List<String> o = new ArrayList<>(List.of("-g", "-encoding", "UTF-8", "-nowarn"));
        if (level > 0 && level <= jdk.version()) {
            boolean exports = J.strs(c, "args").stream().anyMatch(x -> x.startsWith("--add-exports"));
            String l = level < 9 && jdk.version() < 9 ? "1." + level : "" + level;
            if (jdk.version() >= 9 && !exports) o.addAll(List.of("--release", l)); else o.addAll(List.of("-source", l, "-target", l));
            a.add("target=" + level);
        }
        if ("true".equals(J.str(c, "parameters"))) { o.add("-parameters"); a.add("groovyopt=parameters"); }
        if ("true".equals(J.str(c, "enablePreview"))) o.add("--enable-preview");
        o.addAll(J.strs(c, "args"));
        String proc = J.str(c, "proc");
        boolean lombok = s.jars().stream().anyMatch(p -> p.getFileName().toString().startsWith("lombok"));
        if (proc != null && !(proc.equals("full") && jdk.version() < 21)) o.add("-proc:" + proc);
        else if (proc == null && jdk.version() >= 23 && lombok) o.add("-proc:full"); // off by default since 23
        Path gen = processed(s);
        if (gen != null) {
            Files.createDirectories(gen);
            o.addAll(List.of("-s", gen.toString()));
        }
        for (String x : o) a.add("javacopt=" + x);
        for (String p : J.strs(c, "processorPath")) a.add("processorpath=" + p);

        Path args = Files.createTempFile("cafebabe-compile", ".args");
        try {
            Files.write(args, a);
            in.write(args + "\n");
            in.flush();
            for (String l; (l = out.readLine()) != null; ) {
                if (l.startsWith("DONE\t")) return l.endsWith("true");
                if (!l.startsWith("D\t")) continue;
                String[] d = l.split("\t", -1);
                String msg = unescape(d[7]);
                int line = Math.max(0, Integer.parseInt(d[3]) - 1), col = Math.max(0, Integer.parseInt(d[4]) - 1);
                r.problems.add(J.obj("severity", d[1], "file", d[2].isEmpty() ? null : unescape(d[2]), "line", line, "col", col, "endLine", Math.max(line, Integer.parseInt(d[5]) - 1), "endCol", Math.max(col, Integer.parseInt(d[6]) - 1), "message", msg, "module", s.toString()));
            }
            throw new IOException("The compiler process died; see the server log");
        } finally {
            Files.deleteIfExists(args);
        }
    }

    private static String unescape(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) { char n = s.charAt(++i); sb.append(n == 'n' ? '\n' : n); } else sb.append(c);
        }
        return sb.toString();
    }

    /** Copies changed resources, applying Maven filtering for known properties. */
    private void resources(Scope s) throws IOException {
        for (JsonObject res : J.objs(s.module.json, s.test ? "testResources" : "resources")) {
            Path dir = Path.of(J.str(res, "dir"));
            if (!Files.isDirectory(dir)) continue;
            String tp = J.str(res, "targetPath");
            Path to = tp == null ? s.output() : s.output().resolve(tp);
            boolean filter = J.bool(res, "filtering", false);
            List<PathMatcher> inc = globs(J.strs(res, "includes")), exc = globs(J.strs(res, "excludes"));
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override public FileVisitResult visitFile(Path f, BasicFileAttributes at) throws IOException {
                    Path rel = dir.relativize(f);
                    if (!inc.isEmpty() && inc.stream().noneMatch(m -> m.matches(rel)) || exc.stream().anyMatch(m -> m.matches(rel))) return FileVisitResult.CONTINUE;
                    Path t = to.resolve(rel);
                    if (Files.exists(t) && Files.getLastModifiedTime(t).compareTo(at.lastModifiedTime()) >= 0) return FileVisitResult.CONTINUE;
                    Files.createDirectories(t.getParent());
                    byte[] b = Files.readAllBytes(f);
                    if (filter && f.toString().matches(".*\\.(properties|ya?ml|xml|txt|json|conf|sql|html)")) b = filter(new String(b, StandardCharsets.UTF_8), s.module).getBytes(StandardCharsets.UTF_8);
                    Files.write(t, b);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
    }

    private static List<PathMatcher> globs(List<String> ps) {
        List<PathMatcher> out = new ArrayList<>();
        for (String p : ps) {
            out.add(FileSystems.getDefault().getPathMatcher("glob:" + p));
            if (p.startsWith("**/")) out.add(FileSystems.getDefault().getPathMatcher("glob:" + p.substring(3)));
        }
        return out;
    }

    private static String filter(String s, Module m) {
        Map<String, String> v = new HashMap<>(J.map(m.json, "properties"));
        v.put("project.version", m.version);
        v.put("project.artifactId", m.artifactId);
        v.put("project.groupId", m.groupId);
        v.put("project.name", J.str(m.json, "name", m.artifactId));
        v.put("project.basedir", m.dir.toString());
        var x = java.util.regex.Pattern.compile("\\$\\{([\\w.-]+)}|@([\\w.-]+)@").matcher(s);
        return x.replaceAll(q -> { String k = q.group(1) != null ? q.group(1) : q.group(2); return java.util.regex.Matcher.quoteReplacement(v.getOrDefault(k, q.group())); });
    }
}
