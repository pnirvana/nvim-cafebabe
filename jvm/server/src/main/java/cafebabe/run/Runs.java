package cafebabe.run;

import cafebabe.*;
import cafebabe.Project.Module;
import cafebabe.Project.Scope;
import cafebabe.Rpc.RpcError;
import cafebabe.gradle.Gradle;
import cafebabe.maven.*;

import com.google.gson.*;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/** Launches tests and main classes directly on the JVM, without a Maven round trip. */
public final class Runs {
    private static final String PLATFORM = "1.13.4", VINTAGE = "5.13.4", TESTNG = "1.0.6";

    private final Engine engine;
    private final Builder builder;
    private final Maven maven;
    private final Gradle gradle;
    private final BiConsumer<String, JsonObject> notify;
    private final Map<Integer, Process> running = new ConcurrentHashMap<>();
    private final AtomicInteger ids = new AtomicInteger();

    public Runs(Engine e, Builder b, Maven m, Gradle g, BiConsumer<String, JsonObject> notify) {
        gradle = g;
        engine = e;
        builder = b;
        maven = m;
        this.notify = notify;
    }

    public void stopAll() { running.values().forEach(Process::destroyForcibly); }

    public boolean stop(int id) {
        Process p = running.get(id);
        if (p == null) return false;
        p.destroy();
        return true;
    }

    static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { return s.getLocalPort(); }
    }

    private Path java() { return builder.jdk.home().resolve("bin/java"); }

    private static String jdwp(int port) { return "-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,quiet=y,address=127.0.0.1:" + port; }

    private JsonObject compileOrFail(Module m, boolean test, int id) throws IOException {
        Builder.Result r = builder.build(m, test, false, t -> notify.accept("cafebabe/status", J.obj("text", t)));
        return r.ok ? null : J.obj("run", id, "ok", false, "build", r.json());
    }

    private Module module(JsonObject p) {
        String ga = J.str(p, "module"), file = J.str(p, "file");
        if (ga != null) for (Module m : engine.project.modules) if (m.ga().equals(ga) || m.artifactId.equals(ga)) return m;
        Module m = file == null ? null : engine.project.moduleOf(Path.of(file));
        if (m == null) throw new RpcError(-32803, "No module for " + (file == null ? ga : file));
        return m;
    }

    /** Classpath for the JVM command line, through an argument file where supported. */
    private List<String> classpath(List<Path> cp) throws IOException {
        String joined = String.join(File.pathSeparator, cp.stream().map(Path::toString).toList());
        if (builder.jdk.version() < 9) return List.of("-cp", joined);
        Path f = Files.createTempFile("cafebabe-cp", ".args");
        f.toFile().deleteOnExit();
        Files.writeString(f, "-cp\n\"" + joined.replace("\\", "\\\\").replace("\"", "\\\"") + "\"\n");
        return List.of("@" + f);
    }

    static List<String> split(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        StringBuilder cur = new StringBuilder();
        char q = 0;
        boolean any = false;
        for (char c : s.toCharArray()) {
            if (q != 0) { if (c == q) q = 0; else cur.append(c); }
            else if (c == '"' || c == '\'') { q = c; any = true; }
            else if (Character.isWhitespace(c)) { if (any || !cur.isEmpty()) out.add(cur.toString()); cur.setLength(0); any = false; }
            else cur.append(c);
        }
        if (any || !cur.isEmpty()) out.add(cur.toString());
        return out;
    }

    /** Version embedded in a jar name on the classpath, or null. */
    private static String version(List<Path> cp, String artifact) {
        for (Path p : cp) {
            String n = p.getFileName().toString();
            if (n.startsWith(artifact + "-") && n.endsWith(".jar") && Character.isDigit(n.charAt(artifact.length() + 1))) return n.substring(artifact.length() + 1, n.length() - 4);
        }
        return null;
    }

    private Path artifact(String g, String a, String v) {
        if ("gradle".equals(engine.project.tool)) {
            notify.accept("cafebabe/status", J.obj("text", "Downloading " + a + " " + v));
            for (Path p : gradle.fetch(engine.project.root, builder.jdk.home(), engine.project.json, g + ":" + a + ":" + v))
                if (p.getFileName().toString().equals(a + "-" + v + ".jar")) return p;
            throw new RpcError(-32803, "Could not download " + g + ":" + a + ":" + v + ", which is needed to run tests");
        }
        Path jar = engine.project.localRepository().resolve(g.replace('.', '/')).resolve(a).resolve(v).resolve(a + "-" + v + ".jar");
        if (!Files.exists(jar)) {
            notify.accept("cafebabe/status", J.obj("text", "Downloading " + a + " " + v));
            maven.fetch(engine.project.root, builder.jdk.home(), g + ":" + a + ":" + v);
        }
        if (!Files.exists(jar)) throw new RpcError(-32803, "Could not download " + g + ":" + a + ":" + v + ", which is needed to run tests");
        return jar;
    }

    /** Adds whatever is missing to launch the project's tests on the JUnit Platform. */
    private void platform(List<Path> cp) {
        String engineVersion = version(cp, "junit-platform-engine");
        boolean hasEngine = version(cp, "junit-jupiter-engine") != null || version(cp, "spock-core") != null || version(cp, "junit-vintage-engine") != null || version(cp, "jqwik-engine") != null;
        String spock = version(cp, "spock-core");
        if (spock != null && spock.startsWith("1.")) hasEngine = false; // Spock 1 is a JUnit 4 runner
        String platform = engineVersion != null ? engineVersion : PLATFORM;
        if (!hasEngine && version(cp, "junit-jupiter-api") != null) { // Surefire adds the engine by itself as well
            cp.add(artifact("org.junit.jupiter", "junit-jupiter-engine", version(cp, "junit-jupiter-api")));
            hasEngine = true;
        }
        if (!hasEngine && version(cp, "testng") != null) { cp.add(artifact("org.junit.support", "testng-engine", TESTNG)); hasEngine = true; }
        if (!hasEngine) {
            if (version(cp, "junit") == null && version(cp, "junit-dep") == null) throw new RpcError(-32803, "No test framework on the test classpath");
            String v = engineVersion == null ? VINTAGE : engineVersion.startsWith("1.") ? "5" + engineVersion.substring(1) : engineVersion;
            cp.add(artifact("org.junit.vintage", "junit-vintage-engine", v));
        }
        if (version(cp, "junit-platform-launcher") == null) cp.add(artifact("org.junit.platform", "junit-platform-launcher", platform));
        if (engineVersion == null) {
            cp.add(artifact("org.junit.platform", "junit-platform-engine", platform));
            cp.add(artifact("org.junit.platform", "junit-platform-commons", platform));
            if (version(cp, "opentest4j") == null) cp.add(artifact("org.opentest4j", "opentest4j", "1.3.0"));
        }
    }

    /** params: {file|module, classes[], methods["cls#name"], uids[], package, all, debug, jvmArgs[]}. Events arrive as cafebabe/test. */
    public JsonObject test(JsonObject p) throws IOException {
        int id = ids.incrementAndGet();
        Module m = module(p);
        JsonObject failed = compileOrFail(m, true, id);
        if (failed != null) return failed;
        List<Path> cp = new ArrayList<>(m.test.runtime());
        platform(cp);
        cp.add(0, builder.runnerJar());

        ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        server.setSoTimeout(0);
        List<String> a = new ArrayList<>(List.of("port=" + server.getLocalPort()));
        for (String c : J.strs(p, "classes")) a.add("class=" + c);
        for (String c : J.strs(p, "methods")) a.add("method=" + c.replace("\n", "\\n"));
        for (String c : J.strs(p, "uids")) a.add("uid=" + c.replace("\n", "\\n"));
        if (J.str(p, "package") != null) a.add("package=" + J.str(p, "package"));
        if (J.bool(p, "all", false)) a.add("root=" + m.testClasses);
        JsonObject sf = m.surefire();
        for (String x : J.strs(sf, "includes")) { String r = pattern(x); if (r != null) a.add("include=" + r); }
        for (String x : J.strs(sf, "excludes")) { String r = pattern(x); if (r != null) a.add("exclude=" + r); }
        if (J.strs(sf, "includes").isEmpty()) a.add("include=^(.*\\.)?(Test[^.]*|[^.]*(Test|Tests|TestCase|Spec|Specification))(\\$.*)?$");
        Path args = Files.createTempFile("cafebabe-test", ".args");
        Files.write(args, a);

        List<String> c = new ArrayList<>(List.of(java().toString()));
        boolean debug = J.bool(p, "debug", false);
        int port = debug ? freePort() : 0;
        if (debug) c.add(jdwp(port));
        String line = J.str(sf, "argLine");
        // @{...} and ${...} are late-bound by other plugins (e.g. JaCoCo) and have no value here.
        if (line != null) c.addAll(split(line.replaceAll("[@$]\\{[^}]*}", "")));
        J.map(sf, "systemProperties").forEach((k, v) -> c.add("-D" + k + "=" + v));
        c.addAll(List.of("-Dbasedir=" + m.dir, "-Dfile.encoding=UTF-8", "-ea"));
        c.addAll(J.strs(p, "jvmArgs"));
        c.addAll(classpath(cp));
        c.addAll(List.of("cafebabe.runner.TestMain", args.toString()));
        String wd = J.str(sf, "workingDirectory");
        ProcessBuilder pb = new ProcessBuilder(c).directory(wd == null ? m.dir.toFile() : new File(wd)).redirectErrorStream(true);
        pb.environment().putAll(J.map(sf, "environment"));
        pb.environment().put("JAVA_HOME", builder.jdk.home().toString());
        Process proc = pb.start();
        proc.getOutputStream().close();
        running.put(id, proc);

        var reported = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.function.IntConsumer done = code -> { if (reported.compareAndSet(false, true)) notify.accept("cafebabe/test", J.obj("run", id, "event", "done", "code", code)); };
        Thread pump = Thread.startVirtualThread(() -> {
            // Output that bypasses System.out, e.g. from the JVM itself.
            try (BufferedReader r = proc.inputReader(StandardCharsets.UTF_8)) {
                for (String l; (l = r.readLine()) != null; ) if (!l.startsWith("Listening for transport")) notify.accept("cafebabe/test", J.obj("run", id, "event", "out", "text", l + "\n"));
            } catch (IOException ignored) { }
        });
        Thread.startVirtualThread(() -> {
            try (server; Socket s = server.accept(); BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))) {
                for (String l; (l = r.readLine()) != null; ) {
                    JsonObject e = JsonParser.parseString(l).getAsJsonObject();
                    e.addProperty("run", id);
                    // Results are complete here, even if the program takes its time to shut down.
                    if ("end".equals(J.str(e, "event"))) done.accept(0);
                    else notify.accept("cafebabe/test", e);
                }
            } catch (IOException | RuntimeException e) {
                if (proc.isAlive()) Log.warn("test events", e);
            }
        });
        Thread.startVirtualThread(() -> {
            int code = -1;
            try {
                code = proc.waitFor();
                pump.join(2000);
                server.close(); // unblocks accept() if the JVM never connected
                Thread.sleep(100);
                Files.deleteIfExists(args);
            } catch (InterruptedException | IOException ignored) { }
            running.remove(id);
            done.accept(code);
        });
        return J.obj("run", id, "ok", true, "module", m.ga(), "port", debug ? port : null, "command", String.join(" ", c));
    }

    /** Surefire file pattern to class name regex. */
    static String pattern(String p) {
        if (p.startsWith("%regex[") || p.contains("#") || p.startsWith("!")) return null;
        String s = p.replaceAll("\\.(java|class|groovy)$", "").replace('\\', '/');
        boolean any = s.startsWith("**/");
        if (any) s = s.substring(3);
        StringBuilder sb = new StringBuilder(any || !s.contains("/") ? "^(.*\\.)?" : "^");
        for (int i = 0; i < s.length(); i++) {
            if (s.startsWith("**/", i)) { sb.append("(.*\\.)?"); i += 2; }
            else if (s.startsWith("**", i)) { sb.append(".*"); i++; }
            else if (s.charAt(i) == '*') sb.append("[^.]*");
            else if (s.charAt(i) == '/') sb.append("\\.");
            else if (s.charAt(i) == '?') sb.append("[^.]");
            else sb.append(java.util.regex.Pattern.quote("" + s.charAt(i)));
        }
        return sb + "(\\$.*)?$";
    }

    /** Compiles and returns the command for a main class, so the editor can run it in a real terminal. */
    public JsonObject main(JsonObject p) throws IOException {
        Module m = module(p);
        boolean test = J.bool(p, "test", false);
        JsonObject failed = compileOrFail(m, test, 0);
        if (failed != null) return failed;
        List<String> c = new ArrayList<>(List.of(java().toString()));
        int port = 0;
        if (J.bool(p, "debug", false)) { port = freePort(); c.add(jdwp(port)); }
        c.addAll(J.strs(p, "jvmArgs"));
        c.addAll(classpath((test ? m.test : m.main).runtime()));
        c.add(J.str(p, "class"));
        c.addAll(J.strs(p, "args"));
        return J.obj("ok", true, "cmd", c, "cwd", m.dir.toString(), "port", port == 0 ? null : port, "env", J.obj("JAVA_HOME", builder.jdk.home().toString()));
    }
}
