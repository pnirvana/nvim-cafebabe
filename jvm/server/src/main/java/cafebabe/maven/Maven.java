package cafebabe.maven;

import cafebabe.*;

import com.google.gson.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.*;
import java.util.stream.Stream;

/** Runs the user's Maven. */
public final class Maven {
    public static final class ImportFailed extends Exception {
        public ImportFailed(String m) { super(m); }
    }

    public static ImportFailed failed(String m) { return new ImportFailed(m); }

    private final Path dist, cache;
    public volatile List<String> profiles = List.of();
    public volatile String command;

    public Maven(Path dist, Path cache) {
        this.dist = dist;
        this.cache = cache;
    }

    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");
    private static final String PROPERTIES = ".mvn/wrapper/maven-wrapper.properties";

    /** Directory of the project's usable wrapper: the root itself or a directory above it in the same repository. */
    static Path wrapper(Path root) {
        Path found = null;
        for (Path d = root; d != null; d = d.getParent()) {
            // Without its properties the script fails, e.g. when .mvn was not committed.
            if (found == null && Files.isRegularFile(d.resolve(WINDOWS ? "mvnw.cmd" : "mvnw")) && Files.isRegularFile(d.resolve(PROPERTIES))) {
                if (d.equals(root)) return d;
                found = d;
            }
            if (Files.exists(d.resolve(".git"))) return found;
        }
        return null;
    }

    /** The configured executable, else the project's wrapper, else mvn. */
    public List<String> base(Path root) {
        List<String> c = new ArrayList<>();
        Path w = wrapper(root);
        if (command != null && !command.isBlank()) c.add(command);
        else if (w != null && WINDOWS) c.add(w.resolve("mvnw.cmd").toString());
        else if (w != null) {
            Path script = w.resolve("mvnw");
            if (!Files.isExecutable(script)) c.add("sh"); // the mode is lost in archives and commits from Windows
            c.add(script.toString());
        } else c.add("mvn");
        if (!profiles.isEmpty()) c.add("-P" + String.join(",", profiles));
        return c;
    }

    /** Topmost directory whose pom (transitively) contains start's module. */
    public static Path root(Path start) {
        Path best = null;
        for (Path d = start; d != null; d = d.getParent()) {
            if (Files.isRegularFile(d.resolve("pom.xml"))) {
                if (best == null || lists(d, best)) best = d;
                if (Files.isDirectory(d.resolve(".mvn"))) break;
            } else if (best != null && best.getParent() != d) break;
            if (Files.exists(d.resolve(".git"))) break;
        }
        return best;
    }

    private static boolean lists(Path parent, Path child) {
        try {
            String pom = Files.readString(parent.resolve("pom.xml"));
            var m = java.util.regex.Pattern.compile("<module>\\s*(.*?)\\s*</module>").matcher(pom);
            while (m.find()) if (child.startsWith(parent.resolve(m.group(1)).normalize())) return true;
        } catch (IOException ignored) { }
        return false;
    }

    private Path cacheFile(Path root) { return cache.resolve("projects").resolve(root.toString().replaceAll("[^\\w.-]+", "_") + ".json"); }

    private String fingerprint(Path root, JsonObject json) {
        StringBuilder sb = new StringBuilder().append(profiles).append(command);
        Path w = wrapper(root);
        if (w != null) sb.append(w).append(w.resolve(PROPERTIES).toFile().lastModified());
        for (String f : new String[] {"maven.config", "jvm.config", "extensions.xml"}) sb.append(root.resolve(".mvn").resolve(f).toFile().lastModified());
        try { sb.append(Files.getLastModifiedTime(dist.resolve("maven-ext.jar"))); } catch (IOException ignored) { }
        for (JsonObject m : J.objs(json, "modules")) for (String k : new String[] {"pom", "parent"}) {
            String p = J.str(m, k);
            if (p != null) sb.append(p).append(Path.of(p).toFile().lastModified());
        }
        return Integer.toHexString(sb.toString().hashCode()) + sb.length();
    }

    /** Previous import if no pom changed since; with stale, any previous import. */
    public JsonObject cached(Path root, boolean stale) {
        try {
            JsonObject o = JsonParser.parseString(Files.readString(cacheFile(root))).getAsJsonObject();
            if (stale) return o;
            if (!fingerprint(root, o).equals(J.str(o, "fingerprint"))) return null;
            for (JsonObject m : J.objs(o, "modules")) for (JsonObject d : J.objs(m, "dependencies"))
                if (!J.bool(d, "reactor", false) && J.str(d, "file") != null && !Files.exists(Path.of(J.str(d, "file")))) return null;
            return o;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    public JsonObject importProject(Path root, Path jdk) throws IOException, InterruptedException, ImportFailed {
        Path out = Files.createTempFile("cafebabe-model", ".json");
        Files.delete(out);
        String log = "";
        // Offline first: fast, and all that is needed when dependencies are already there.
        for (boolean offline : new boolean[] {true, false}) {
            List<String> c = base(root);
            c.addAll(List.of("-B", "-q", "-Dstyle.color=never", "-Dmaven.ext.class.path=" + dist.resolve("maven-ext.jar"), "-Dcafebabe.out=" + out, "validate"));
            if (offline) c.add("-o");
            Output o = run(c, root, jdk, 600);
            log = o.text;
            if (!Files.exists(out)) continue;
            JsonObject json = JsonParser.parseString(Files.readString(out)).getAsJsonObject();
            Files.delete(out);
            boolean incomplete = J.objs(json, "modules").stream().anyMatch(m -> !m.getAsJsonArray("problems").isEmpty());
            if (offline && incomplete) continue;
            json.addProperty("fingerprint", fingerprint(root, json));
            Files.createDirectories(cacheFile(root).getParent());
            if (!incomplete) Files.writeString(cacheFile(root), json.toString());
            return json;
        }
        throw new ImportFailed(errors(log));
    }

    private static String errors(String log) {
        StringJoiner err = new StringJoiner("\n");
        log.lines().filter(l -> l.contains("[ERROR]") || l.contains("[FATAL]")).map(l -> l.replaceFirst("^\\[\\w+]\\s*", "")).filter(l -> !l.isBlank() && !l.contains("re-run Maven") && !l.contains("[Help 1]")).limit(12).forEach(err::add);
        return err.length() == 0 ? log.strip() : err.toString();
    }

    /** Runs the project's generators and adds their folders to the model. Returns what went wrong, or null. */
    public String generate(Path root, Path jdk, JsonObject project) throws IOException, InterruptedException {
        String phase = Generators.phase(project), log = "";
        Path out = Files.createTempFile("cafebabe-roots", ".json");
        try {
            boolean ok = false;
            for (boolean offline : new boolean[] {true, false}) {
                List<String> c = base(root);
                c.addAll(List.of("-B", "-q", "-fae", "-DskipTests", "-Dstyle.color=never", "-Dmaven.ext.class.path=" + dist.resolve("maven-ext.jar"), "-Dcafebabe.roots=" + out, phase == null ? "process-sources" : phase));
                if (offline) c.add("-o");
                Output o = run(c, root, jdk, 900);
                log = o.text;
                ok = o.code == 0;
                if (ok || !log.contains("offline")) break;
            }
            if (Files.size(out) > 0) {
                Generators.merge(project, JsonParser.parseString(Files.readString(out)).getAsJsonObject());
                if (Files.exists(cacheFile(root))) Files.writeString(cacheFile(root), project.toString());
            }
            return ok ? null : errors(log);
        } finally {
            Files.deleteIfExists(out);
        }
    }

    public record Output(int code, String text) { }

    private static final Pattern TOO_OLD = Pattern.compile("Maven.*requires Java (\\d+)");
    private volatile int minimum; // Java version Maven itself asked for

    /** JDK to run Maven on: the project's, unless this Maven needs a newer one. */
    public Path jdk(Path jdk, String mavenVersion) {
        int min = Math.max(minimum, mavenVersion != null && mavenVersion.startsWith("4.") ? 17 : 0);
        Jdks.Jdk have = jdk == null ? null : Jdks.read(jdk);
        if (have == null || have.version() >= min) return jdk;
        Jdks.Jdk j = Jdks.pick(min);
        return j == null || j.version() < min ? jdk : j.home();
    }

    private Output run(List<String> cmd, Path dir, Path jdk, int seconds) throws IOException, InterruptedException {
        Output o;
        try {
            o = exec(cmd, dir, jdk(jdk, null), seconds);
        } catch (IOException e) {
            if (cmd.get(0).equals("mvn")) throw new IOException("mvn is not on the PATH, and the project has no working mvnw", e);
            throw e;
        }
        Matcher m = TOO_OLD.matcher(o.text);
        if (o.code == 0 || !m.find() || Integer.parseInt(m.group(1)) <= minimum) return o;
        minimum = Integer.parseInt(m.group(1));
        return exec(cmd, dir, jdk(jdk, null), seconds);
    }

    public static Output exec(List<String> cmd, Path dir, Path jdk, int seconds) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true);
        if (jdk != null) pb.environment().put("JAVA_HOME", jdk.toString());
        pb.redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile().exists() ? Path.of("/dev/null").toFile() : Path.of("NUL").toFile()));
        Process p = pb.start();
        Thread killer = Thread.startVirtualThread(() -> {
            try { if (!p.waitFor(seconds, TimeUnit.SECONDS)) p.destroyForcibly(); } catch (InterruptedException ignored) { }
        });
        String s = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        killer.interrupt();
        return new Output(code, s);
    }

    /** Ensures artifacts are in the local repository. */
    public boolean fetch(Path root, Path jdk, String gav) {
        try {
            List<String> c = base(root);
            c.addAll(List.of("-B", "-q", "org.apache.maven.plugins:maven-dependency-plugin:3.8.1:get", "-Dartifact=" + gav, "-Dtransitive=" + !gav.contains("sources")));
            Output o = run(c, root, jdk, 300);
            if (o.code != 0) Log.info("fetch " + gav + " failed: " + o.text.lines().limit(5).toList());
            return o.code == 0;
        } catch (IOException e) {
            Log.warn("fetch " + gav, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

}
