package cafebabe.gradle;

import cafebabe.*;
import cafebabe.maven.Jdks;
import cafebabe.maven.Maven;

import com.google.gson.*;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.Stream;

/**
 * Runs the user's Gradle (the wrapper when there is one) with an init script that writes the model of every
 * project. The result has the shape of the Maven import, so the rest of the server need not know the difference.
 */
public final class Gradle {
    private final Path cache;
    public volatile String command;

    public Gradle(Path cache) { this.cache = cache; }

    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");
    private static final String PROPERTIES = "gradle/wrapper/gradle-wrapper.properties";
    private static final String[] SETTINGS = {"settings.gradle", "settings.gradle.kts"}, BUILD = {"build.gradle", "build.gradle.kts"};

    /** Whether the directory holds a Gradle build. */
    public static boolean is(Path root) {
        for (String f : SETTINGS) if (Files.isRegularFile(root.resolve(f))) return true;
        for (String f : BUILD) if (Files.isRegularFile(root.resolve(f))) return true;
        return false;
    }

    /** Directory of the build's wrapper: the root itself or one above it in the same repository. */
    static Path wrapper(Path root) {
        for (Path d = root; d != null; d = d.getParent()) {
            if (Files.isRegularFile(d.resolve(WINDOWS ? "gradlew.bat" : "gradlew")) && Files.isRegularFile(d.resolve(PROPERTIES))) return d;
            if (Files.exists(d.resolve(".git"))) return null;
        }
        return null;
    }

    /** The configured executable, else the wrapper, else gradle. */
    public List<String> base(Path root) {
        List<String> c = new ArrayList<>();
        Path w = wrapper(root);
        if (command != null && !command.isBlank()) c.add(command);
        else if (w != null && WINDOWS) c.add(w.resolve("gradlew.bat").toString());
        else if (w != null) {
            Path script = w.resolve("gradlew");
            if (!Files.isExecutable(script)) c.add("sh");
            c.add(script.toString());
        } else c.add("gradle");
        return c;
    }

    /** Gradle version the wrapper asks for, or 0 when unknown. */
    public static int[] version(Path root) {
        Path w = wrapper(root);
        if (w == null) return new int[] {0, 0};
        try {
            Matcher m = Pattern.compile("gradle-(\\d+)\\.(\\d+)").matcher(Files.readString(w.resolve(PROPERTIES)));
            if (m.find()) return new int[] {Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))};
        } catch (IOException ignored) { }
        return new int[] {0, 0};
    }

    /** Newest Java the Gradle version can run on, and the oldest it needs. */
    static int[] javaRange(int[] v) {
        int major = v[0], minor = v[1];
        if (major == 0) return new int[] {17, 21};
        int max = major >= 9 ? 25 : major == 8 ? (minor >= 14 ? 24 : minor >= 10 ? 23 : minor >= 5 ? 21 : minor >= 3 ? 20 : 19)
                : major == 7 ? (minor >= 6 ? 19 : minor >= 3 ? 17 : 16) : major == 6 ? (minor >= 7 ? 15 : 14) : 11;
        return new int[] {major >= 9 ? 17 : 8, max};
    }

    /** JDK to run Gradle on: the given one if Gradle supports it, else the newest supported one there is. */
    public Path jdk(Path root, Path jdk) {
        int[] r = javaRange(version(root));
        Jdks.Jdk have = jdk == null ? null : Jdks.read(jdk);
        if (have != null && have.version() >= r[0] && have.version() <= r[1]) return jdk;
        Jdks.Jdk best = null;
        for (Jdks.Jdk j : Jdks.all()) if (j.version() >= r[0] && j.version() <= r[1]) best = j;
        return best != null ? best.home() : jdk;
    }

    private Path script() throws IOException {
        byte[] b;
        try (InputStream in = Gradle.class.getResourceAsStream("/cafebabe/gradle/cafebabe.init.gradle")) {
            b = Objects.requireNonNull(in, "init script missing").readAllBytes();
        }
        Path p = cache.resolve("gradle").resolve("cafebabe-" + Integer.toHexString(Arrays.hashCode(b)) + ".init.gradle");
        if (!Files.exists(p)) {
            Files.createDirectories(p.getParent());
            Path tmp = Files.createTempFile(p.getParent(), "init", ".tmp");
            Files.write(tmp, b);
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING);
        }
        return p;
    }

    private Path cacheFile(Path root) { return cache.resolve("projects").resolve(root.toString().replaceAll("[^\\w.-]+", "_") + ".json"); }

    /** Every file that can change the model without a build file changing. */
    private String fingerprint(Path root, JsonObject json) {
        StringBuilder sb = new StringBuilder().append(command);
        Path w = wrapper(root);
        if (w != null) sb.append(w).append(w.resolve(PROPERTIES).toFile().lastModified());
        for (String f : new String[] {"settings.gradle", "settings.gradle.kts", "gradle.properties", "gradle/libs.versions.toml"}) sb.append(root.resolve(f).toFile().lastModified());
        for (String d : new String[] {"buildSrc", "build-logic"}) newest(root.resolve(d), sb);
        try { sb.append(script()); } catch (IOException ignored) { }
        for (JsonObject m : J.objs(json, "modules")) {
            String p = J.str(m, "pom");
            if (p != null) sb.append(p).append(Path.of(p).toFile().lastModified());
        }
        return Integer.toHexString(sb.toString().hashCode()) + sb.length();
    }

    /** Latest change to the build logic in an included build such as buildSrc. */
    private static void newest(Path dir, StringBuilder sb) {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.walk(dir, 8)) {
            sb.append(s.filter(p -> !p.toString().contains(dir.getFileSystem().getSeparator() + "build" + dir.getFileSystem().getSeparator()) && p.toString().matches(".*\\.(gradle|kts|java|groovy|kt|toml|properties)"))
                    .mapToLong(p -> p.toFile().lastModified()).max().orElse(0));
        } catch (IOException | UncheckedIOException ignored) { }
    }

    /** Previous import if no build file changed since; with stale, any previous import. */
    public JsonObject cached(Path root, boolean stale) {
        try {
            JsonObject o = JsonParser.parseString(Files.readString(cacheFile(root))).getAsJsonObject();
            if (!"gradle".equals(J.str(o, "tool"))) return null;
            if (stale) return o;
            if (!fingerprint(root, o).equals(J.str(o, "fingerprint"))) return null;
            for (JsonObject m : J.objs(o, "modules")) for (JsonObject d : J.objs(m, "dependencies"))
                if (!J.bool(d, "reactor", false) && J.str(d, "file") != null && !Files.exists(Path.of(J.str(d, "file")))) return null;
            return o;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private List<String> command(Path root, String... args) throws IOException {
        List<String> c = base(root);
        c.addAll(List.of("--console=plain", "--init-script", script().toString(), "-Dorg.gradle.configuration-cache=false"));
        c.addAll(List.of(args));
        return c;
    }

    public JsonObject importProject(Path root, Path jdk) throws IOException, InterruptedException, Maven.ImportFailed {
        Path out = Files.createTempDirectory("cafebabe-gradle");
        String log = "";
        try {
            // Offline first: fast, and all that is needed when dependencies are there already.
            for (boolean offline : new boolean[] {true, false}) {
                clear(out);
                List<String> c = command(root, "-q", "-Pcafebabe.out=" + out, "cafebabeModel");
                if (offline) c.add("--offline");
                Maven.Output o = run(c, root, jdk, 900);
                log = o.text();
                if (o.code() != 0 && !Files.exists(out.resolve("root.json"))) continue;
                JsonObject json = combine(out);
                if (json == null) continue;
                boolean incomplete = J.objs(json, "modules").stream().anyMatch(m -> !m.getAsJsonArray("problems").isEmpty());
                if (offline && incomplete) continue;
                json.addProperty("fingerprint", fingerprint(root, json));
                Files.createDirectories(cacheFile(root).getParent());
                if (!incomplete) Files.writeString(cacheFile(root), json.toString());
                return json;
            }
            throw Maven.failed(errors(log));
        } finally {
            clear(out);
            Files.deleteIfExists(out);
        }
    }

    private static void clear(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            for (Path f : s.toList()) Files.deleteIfExists(f);
        }
    }

    static String errors(String log) {
        StringJoiner err = new StringJoiner("\n");
        boolean on = false;
        for (String l : log.lines().toList()) {
            if (l.startsWith("* What went wrong:")) { on = true; continue; }
            if (on && (l.startsWith("* Try:") || l.startsWith("* Exception is:"))) break;
            if (on && !l.isBlank()) err.add(l.strip());
        }
        if (err.length() == 0) log.lines().filter(l -> l.contains("FAILURE") || l.startsWith("e: ") || l.contains("error")).limit(12).forEach(err::add);
        return err.length() == 0 ? log.strip() : err.toString();
    }

    /** The per-project files as one model in the form of the Maven import. */
    static JsonObject combine(Path dir) throws IOException {
        List<JsonObject> raw = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            for (Path f : s.filter(f -> f.toString().endsWith(".json")).sorted().toList()) raw.add(JsonParser.parseString(Files.readString(f)).getAsJsonObject());
        }
        JsonObject root = raw.stream().filter(m -> ":".equals(J.str(m, "path"))).findFirst().orElse(null);
        if (root == null) return null;
        Map<String, JsonObject> byPath = new LinkedHashMap<>();
        Set<String> taken = new HashSet<>();
        String rootName = J.str(root, "name");
        // Root first, then by path; ids must be unique, which group and name need not be.
        raw.sort(Comparator.comparing((JsonObject m) -> !":".equals(J.str(m, "path"))).thenComparing(m -> J.str(m, "path")));
        for (JsonObject r : raw) {
            JsonObject m = new JsonObject();
            String path = J.str(r, "path"), group = J.str(r, "group", "");
            m.addProperty("path", path);
            m.addProperty("groupId", group.isEmpty() ? rootName : group);
            String id = J.str(r, "name");
            if (!taken.add(m.get("groupId").getAsString() + ":" + id)) { id = path.substring(1).replace(':', '-'); taken.add(m.get("groupId").getAsString() + ":" + id); }
            m.addProperty("artifactId", id);
            m.addProperty("version", J.str(r, "version"));
            m.addProperty("name", ":".equals(path) ? rootName : path);
            m.addProperty("packaging", J.str(r, "packaging", "jar"));
            m.addProperty("dir", J.str(r, "dir"));
            m.addProperty("pom", J.str(r, "buildFile"));
            m.addProperty("target", J.str(r, "target"));
            m.addProperty("classes", J.str(r, "classes", J.str(r, "target") + "/classes/java/main"));
            m.addProperty("testClasses", J.str(r, "testClasses", J.str(r, "target") + "/classes/java/test"));
            for (String k : new String[] {"sources", "testSources", "otherClasses", "testOtherClasses", "resources", "testResources", "generators", "tasks", "problems", "tree"})
                m.add(k, r.has(k) && !r.get(k).isJsonNull() ? r.get(k) : new JsonArray());
            for (String k : new String[] {"resourcesOutput", "testResourcesOutput", "annotations", "testAnnotations"}) if (J.str(r, k) != null) m.addProperty(k, J.str(r, k));
            m.add("compiler", r.has("compiler") ? r.get("compiler") : new JsonObject());
            if (r.has("testCompiler")) m.add("testCompiler", r.get("testCompiler"));
            m.add("surefire", surefire(J.sub(r, "test")));
            m.add("plugins", new JsonArray());
            m.add("properties", new JsonObject());
            m.add("raw", J.arr(J.objs(r, "dependencies"), x -> x));
            byPath.put(path, m);
        }
        for (JsonObject m : byPath.values()) {
            JsonArray deps = new JsonArray();
            for (JsonObject d : J.objs(m, "raw")) {
                JsonObject o = new JsonObject();
                Set<String> in = new HashSet<>(J.strs(d, "in"));
                boolean cc = in.contains("cc"), rc = in.contains("rc");
                String scope = cc && rc ? "compile" : cc ? "provided" : rc ? "runtime" : "test";
                JsonObject target = J.str(d, "project") == null ? null : byPath.get(J.str(d, "project"));
                if (target != null) {
                    o.addProperty("groupId", J.str(target, "groupId"));
                    o.addProperty("artifactId", J.str(target, "artifactId"));
                    o.addProperty("version", J.str(target, "version"));
                    o.addProperty("reactor", true);
                } else {
                    o.addProperty("groupId", J.str(d, "groupId", ""));
                    o.addProperty("artifactId", J.str(d, "artifactId", J.str(d, "project", "")));
                    o.addProperty("version", J.str(d, "version", ""));
                    if (J.str(d, "classifier") != null) o.addProperty("classifier", J.str(d, "classifier"));
                    o.addProperty("reactor", false);
                }
                o.addProperty("scope", scope);
                if (target == null) o.addProperty("file", J.str(d, "file"));
                deps.add(o);
            }
            m.remove("raw");
            m.add("dependencies", deps);
            named(m.getAsJsonArray("tree"), byPath);
        }
        JsonObject out = new JsonObject();
        out.addProperty("tool", "gradle");
        out.addProperty("gradleVersion", J.str(root, "gradleVersion"));
        out.addProperty("javaHome", J.str(root, "javaHome"));
        out.add("modules", J.arr(ordered(byPath), x -> x));
        out.add("profiles", new JsonArray());
        out.add("activeProfiles", new JsonArray());
        return out;
    }

    /** Project nodes of a dependency tree get the coordinates the modules have here. */
    private static void named(JsonArray tree, Map<String, JsonObject> byPath) {
        for (JsonElement e : tree) {
            JsonObject n = e.getAsJsonObject();
            JsonObject t = J.str(n, "project") == null ? null : byPath.get(J.str(n, "project"));
            if (t != null) {
                n.addProperty("groupId", J.str(t, "groupId"));
                n.addProperty("artifactId", J.str(t, "artifactId"));
                n.addProperty("version", J.str(t, "version"));
            }
            if (n.has("children")) named(n.getAsJsonArray("children"), byPath);
        }
    }

    /** Projects after those they depend on, as Maven orders its reactor. */
    private static List<JsonObject> ordered(Map<String, JsonObject> byPath) {
        Map<String, JsonObject> byGa = new HashMap<>();
        for (JsonObject m : byPath.values()) byGa.put(J.str(m, "groupId") + ":" + J.str(m, "artifactId"), m);
        List<JsonObject> out = new ArrayList<>();
        Set<JsonObject> done = new HashSet<>(), busy = new HashSet<>();
        for (JsonObject m : byPath.values()) visit(m, byGa, done, busy, out);
        return out;
    }

    private static void visit(JsonObject m, Map<String, JsonObject> byGa, Set<JsonObject> done, Set<JsonObject> busy, List<JsonObject> out) {
        if (done.contains(m) || !busy.add(m)) return;
        for (JsonObject d : J.objs(m, "dependencies")) {
            JsonObject u = J.bool(d, "reactor", false) ? byGa.get(J.str(d, "groupId") + ":" + J.str(d, "artifactId")) : null;
            if (u != null) visit(u, byGa, done, busy, out);
        }
        done.add(m);
        out.add(m);
    }

    /** The test task's settings under the names the test runner knows from Surefire. */
    private static JsonObject surefire(JsonObject t) {
        JsonObject s = new JsonObject();
        List<String> args = new ArrayList<>(J.strs(t, "jvmArgs"));
        if (J.str(t, "maxHeapSize") != null) args.add("-Xmx" + J.str(t, "maxHeapSize"));
        StringJoiner line = new StringJoiner(" ");
        for (String a : args) line.add(a.matches("[^\\s\"']+") ? a : "\"" + a + "\"");
        s.addProperty("argLine", line.toString());
        s.add("systemProperties", t.has("systemProperties") ? t.get("systemProperties") : new JsonObject());
        s.add("environment", t.has("environment") ? t.get("environment") : new JsonObject());
        if (J.str(t, "workingDirectory") != null) s.addProperty("workingDirectory", J.str(t, "workingDirectory"));
        List<String> inc = J.strs(t, "includes");
        // Gradle runs every test class it finds, whatever its name.
        s.add("includes", J.arr(inc.isEmpty() ? List.of("**/*") : inc, JsonPrimitive::new));
        s.add("excludes", J.arr(J.strs(t, "excludes"), JsonPrimitive::new));
        return s;
    }

    // ---- generated sources

    /** Tasks that write sources the compiler then reads, e.g. from an OpenAPI or protobuf plugin. */
    public static List<String> generators(JsonObject project) {
        Set<String> out = new LinkedHashSet<>();
        for (JsonObject m : J.objs(project, "modules")) out.addAll(J.strs(m, "generators"));
        return new ArrayList<>(out);
    }

    /** Whether the generators have not run yet, or their folders are gone, e.g. after gradle clean. */
    public static boolean missing(JsonObject project) {
        for (JsonObject m : J.objs(project, "modules")) {
            if (J.strs(m, "generators").isEmpty()) continue;
            Path target = Path.of(J.str(m, "target"));
            String ann = J.str(m, "annotations"), tann = J.str(m, "testAnnotations");
            for (String k : new String[] {"sources", "testSources"}) for (String s : J.strs(m, k))
                if (Path.of(s).startsWith(target) && !s.equals(ann) && !s.equals(tann) && !Files.isDirectory(Path.of(s))) return true;
        }
        return false;
    }

    /** Runs the generating tasks. Returns what went wrong, or null. */
    public String generate(Path root, Path jdk, JsonObject project) throws IOException, InterruptedException {
        List<String> tasks = generators(project);
        if (tasks.isEmpty()) return null;
        String log = "";
        boolean ok = false;
        for (boolean offline : new boolean[] {true, false}) {
            List<String> c = base(root);
            c.addAll(List.of("-q", "--console=plain", "--continue"));
            c.addAll(tasks);
            if (offline) c.add("--offline");
            Maven.Output o = run(c, root, jdk, 900);
            log = o.text();
            ok = o.code() == 0;
            if (ok || !log.toLowerCase(Locale.ROOT).contains("offline")) break;
        }
        project.addProperty("generated", true);
        if (Files.exists(cacheFile(root))) Files.writeString(cacheFile(root), project.toString());
        return ok ? null : errors(log);
    }

    // ---- artifacts

    /** Resolves artifacts (g:a:v or g:a:v:classifier) through the build's repositories; returns the files. */
    public List<Path> fetch(Path root, Path jdk, JsonObject project, String... gavs) {
        String path = ":";
        for (JsonObject m : J.objs(project, "modules")) if (!J.objs(m, "dependencies").isEmpty()) { path = J.str(m, "path", ":"); break; }
        List<Path> out = new ArrayList<>();
        try {
            Path f = Files.createTempFile("cafebabe-fetch", ".txt");
            try {
                List<String> c = command(root, "-q", "-Pcafebabe.out=" + f, "-Pcafebabe.fetch=" + String.join(",", gavs), (path.equals(":") ? "" : path) + ":cafebabeFetch");
                Maven.Output o = run(c, root, jdk, 300);
                if (o.code() != 0) Log.info("fetch " + Arrays.toString(gavs) + " failed: " + o.text().lines().limit(8).toList());
                for (String l : Files.readAllLines(f)) {
                    if (l.startsWith("!")) Log.info("fetch " + l.substring(1));
                    else if (!l.isBlank()) out.add(Path.of(l));
                }
            } finally {
                Files.deleteIfExists(f);
            }
        } catch (IOException e) {
            Log.warn("fetch " + Arrays.toString(gavs), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return out;
    }

    private Maven.Output run(List<String> cmd, Path dir, Path jdk, int seconds) throws IOException, InterruptedException {
        try {
            return Maven.exec(cmd, dir, jdk(dir, jdk), seconds);
        } catch (IOException e) {
            if (cmd.get(0).equals("gradle")) throw new IOException("gradle is not on the PATH, and the project has no gradlew", e);
            throw e;
        }
    }
}
