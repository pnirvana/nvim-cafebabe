package cafebabe.maven;

import cafebabe.*;

import com.google.gson.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/** Runs the user's Maven. */
public final class Maven {
    public static final class ImportFailed extends Exception {
        ImportFailed(String m) { super(m); }
    }

    private final Path dist, cache;
    public volatile List<String> profiles = List.of();
    public volatile String command;

    public Maven(Path dist, Path cache) {
        this.dist = dist;
        this.cache = cache;
    }

    /** Wrapper if the project has one, else the configured or default executable. */
    public List<String> base(Path root) {
        List<String> c = new ArrayList<>();
        Path w = root.resolve(System.getProperty("os.name").startsWith("Windows") ? "mvnw.cmd" : "mvnw");
        if (command != null && !command.isBlank()) c.add(command);
        else if (Files.isExecutable(w)) c.add(w.toString());
        else c.add("mvn");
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
        StringBuilder sb = new StringBuilder().append(profiles);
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
            if (offline) c.add(1, "-o");
            Output o = exec(c, root, jdk, 600);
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
        StringJoiner err = new StringJoiner("\n");
        log.lines().filter(l -> l.contains("[ERROR]") || l.contains("[FATAL]")).map(l -> l.replaceFirst("^\\[\\w+]\\s*", "")).filter(l -> !l.isBlank() && !l.contains("re-run Maven") && !l.contains("[Help 1]")).limit(12).forEach(err::add);
        throw new ImportFailed(err.length() == 0 ? log.strip() : err.toString());
    }

    public record Output(int code, String text) { }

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
            Output o = exec(c, root, jdk, 300);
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
