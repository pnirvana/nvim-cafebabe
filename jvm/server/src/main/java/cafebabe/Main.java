package cafebabe;

import cafebabe.Project.Module;
import cafebabe.Rpc.RpcError;
import cafebabe.Sources.Source;
import cafebabe.debug.DebugServer;
import cafebabe.gradle.Gradle;
import cafebabe.maven.*;
import cafebabe.run.*;

import com.google.gson.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

/**
 * Language server entry point. The main thread reads messages; everything touching the analysers runs in arrival
 * order on one analysis thread; builds, tests, Maven and Gradle run on their own threads.
 */
public final class Main {
    private static final class Cancelled extends RuntimeException {
        Cancelled() { super("cancelled", null, false, false); }
    }

    private record Task(JsonElement id, String name, Runnable run) { }

    private final Rpc rpc;
    private final LinkedBlockingQueue<Task> queue = new LinkedBlockingQueue<>();
    /** Tasks that arrived before the project was imported. */
    private final ArrayDeque<Task> held = new ArrayDeque<>();
    private static final Set<String> EARLY = Set.of("initialize", "initialized", "shutdown", "project", "$/setTrace", "cafebabe/describe");
    private final Set<JsonElement> cancelled = ConcurrentHashMap.newKeySet();
    private volatile JsonElement current;

    private Engine engine;
    private Actions actions;
    private final Format format = new Format();
    private Maven maven;
    private Gradle gradle;
    private Builder builder;
    private Runs runs;
    private Path root, dist;
    private JsonObject settings = new JsonObject();
    private final Map<Path, Text> poms = new LinkedHashMap<>();
    private final Map<Path, Integer> pomVersions = new HashMap<>();
    /** Open files whose diagnostics are out of date, most recently edited first. */
    private final LinkedHashSet<Path> dirty = new LinkedHashSet<>();
    private boolean ready;
    private volatile boolean importing;
    private volatile String importError;
    private volatile String plainSignature;
    private final Set<String> fetched = ConcurrentHashMap.newKeySet();

    private Main(InputStream in, OutputStream out) { rpc = new Rpc(in, out); }

    public static void main(String[] a) throws Exception {
        PrintStream out = System.out;
        // Started with java -jar: the distribution is where the jar is.
        if (System.getProperty("cafebabe.dist") == null) {
            Path jar = Path.of(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            System.setProperty("cafebabe.dist", jar.getParent().toString());
        }
        String log = System.getProperty("cafebabe.log");
        if (log != null) System.setErr(Log.out = new PrintStream(new FileOutputStream(log), true, "UTF-8"));
        System.setOut(System.err); // stdout carries the protocol
        new Main(System.in, out).run();
        System.exit(0);
    }

    private void run() throws IOException {
        Thread t = new Thread(null, this::analyse, "analysis", 64L << 20);
        t.setDaemon(true);
        t.start();
        for (JsonObject m; (m = rpc.read()) != null; ) {
            String method = J.str(m, "method");
            JsonElement id = m.get("id");
            JsonObject p = J.sub(m, "params");
            if (method.equals("exit")) break;
            if (method.equals("$/cancelRequest")) { cancelled.add(p.get("id")); continue; }
            if (id != null && background(id, method, p)) continue;
            queue.add(new Task(id, method, () -> handle(id, method, p)));
        }
        if (runs != null) runs.stopAll();
        if (builder != null) builder.stop();
    }

    private void analyse() {
        while (true) {
            try {
                Task t = ready && !held.isEmpty() ? held.poll() : dirty.isEmpty() || !ready ? queue.take() : queue.poll(200, TimeUnit.MILLISECONDS);
                if (t == null) { diagnose(); continue; }
                // Until the project is known, answers would be empty: keep everything else back, in order.
                if (!ready && !EARLY.contains(t.name)) { held.add(t); continue; }
                if (t.id != null && cancelled.remove(t.id)) { rpc.fail(t.id, -32800, "cancelled"); continue; }
                current = t.id;
                long at = System.nanoTime();
                try {
                    t.run.run();
                } catch (Cancelled e) {
                    if (t.id != null) rpc.fail(t.id, -32800, "cancelled");
                } catch (RpcError e) {
                    if (t.id != null) rpc.fail(t.id, e.code, e.getMessage());
                } catch (RuntimeException | StackOverflowError | LinkageError | AssertionError e) {
                    Log.warn(t.name, e);
                    if (t.id != null) rpc.fail(t.id, -32603, t.name + ": " + e);
                } finally {
                    current = null;
                    if (t.id != null) cancelled.remove(t.id);
                }
                long ms = (System.nanoTime() - at) / 1_000_000;
                if (ms > 1000) Log.info(t.name + " took " + ms + " ms");
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException | StackOverflowError | LinkageError | AssertionError e) {
                Log.warn("analysis", e);
            }
        }
    }

    private void on(String name, Runnable r) { queue.add(new Task(null, name, r)); }

    /** Runs on the analysis thread and waits; for background work that needs the analysers. */
    private <T> T ask(Callable<T> c) {
        CompletableFuture<T> f = new CompletableFuture<>();
        on("query", () -> { try { f.complete(c.call()); } catch (Throwable e) { f.completeExceptionally(e); } });
        try {
            return f.join();
        } catch (CompletionException e) {
            throw e.getCause() instanceof RuntimeException r ? r : e;
        }
    }

    // ---- diagnostics

    private void touch() {
        for (Source s : engine.sources.all()) if (s.open) dirty.add(s.path);
        dirty.addAll(poms.keySet());
        dirty.addAll(engine.configs.keySet());
    }

    private void edited(Path p) {
        LinkedHashSet<Path> rest = new LinkedHashSet<>(dirty);
        dirty.clear();
        dirty.add(p);
        dirty.addAll(rest);
        for (Source s : engine.sources.all()) if (s.open) dirty.add(s.path);
        dirty.addAll(engine.configs.keySet());
    }

    /** Publishes for one file, so that requests arriving meanwhile wait for at most one analysis. */
    private void diagnose() {
        Path p = dirty.iterator().next();
        dirty.remove(p);
        JsonArray ds;
        Integer version;
        if (poms.containsKey(p)) {
            ds = new Pom(engine.project, p, poms.get(p)).diagnostics(p.equals(root.resolve("pom.xml")) ? importError : null);
            version = pomVersions.get(p);
        } else if (engine.configs.containsKey(p)) {
            ds = engine.project.maven && !"off".equals(J.str(settings, "spring")) ? engine.spring.file(p, engine.configs.get(p)).diagnostics() : new JsonArray();
            version = pomVersions.get(p);
        } else {
            Source s = engine.sources.get(p);
            if (s == null || !s.open) return;
            try {
                ds = engine.diagnostics(s);
            } catch (RuntimeException | StackOverflowError | LinkageError | AssertionError e) {
                Log.warn("diagnostics of " + p, e);
                return;
            }
            // Without dependencies every other name would be reported.
            if (!engine.project.maven && (Files.exists(root.resolve("pom.xml")) || Gradle.is(root))) ds = new JsonArray();
            version = s.version;
        }
        rpc.notify("textDocument/publishDiagnostics", J.obj("uri", Uris.of(p), "version", version, "diagnostics", ds));
    }

    // ---- project

    private int progress;

    private final class Progress implements AutoCloseable {
        final String token = "cafebabe-" + ++progress;
        Progress(String title) {
            rpc.request("window/workDoneProgress/create", J.obj("token", token));
            send(J.obj("kind", "begin", "title", title));
        }
        private void send(JsonObject v) { rpc.notify("$/progress", J.obj("token", token, "value", v)); }
        void report(String m) { send(J.obj("kind", "report", "message", m)); }
        @Override public void close() { send(J.obj("kind", "end")); }
    }

    private void use(Project p) {
        int level = p.modules.stream().mapToInt(Module::level).max().orElse(0);
        Jdks.Jdk jdk = jdk(level == 0 ? 21 : level);
        builder.jdk = jdk;
        engine.project(p, jdk == null ? Path.of(System.getProperty("java.home")) : jdk.home());
        ready = true;
        touch();
        rpc.notify("cafebabe/project", describe());
        rpc.request("workspace/semanticTokens/refresh", null);
        rpc.request("workspace/inlayHint/refresh", null);
    }

    private Jdks.Jdk jdk(int level) {
        String set = J.str(settings, "jdk"), env = System.getenv("JAVA_HOME");
        if (set != null && !set.isBlank()) {
            Jdks.Jdk j = Jdks.read(Path.of(set));
            if (j != null) return j;
            rpc.notify("window/showMessage", J.obj("type", 2, "message", "cafebabe: " + set + " is not a JDK"));
        }
        if (env != null) {
            Jdks.Jdk j = Jdks.read(Path.of(env));
            if (j != null && j.version() >= level) return j;
        }
        return Jdks.pick(level);
    }

    private void load(boolean force) { load(force, false); }

    /** A Gradle build without a pom next to it; a pom wins, as most such builds are being migrated to Maven or from it. */
    private boolean isGradle() { return !Files.exists(root.resolve("pom.xml")) && Gradle.is(root); }

    private String tool() { return isGradle() ? "Gradle" : "Maven"; }

    private JsonObject cached(boolean stale) { return isGradle() ? gradle.cached(root, stale) : maven.cached(root, stale); }

    private void load(boolean force, boolean generate) {
        if (!Files.exists(root.resolve("pom.xml")) && !isGradle()) {
            plainSignature = Plain.signature(root);
            on("project", () -> use(Project.plain(root)));
            return;
        }
        JsonObject c = force ? null : cached(false);
        if (c != null) {
            importError = null;
            on("project", () -> use(Project.of(root, c)));
            boolean missing = isGradle() ? Gradle.missing(c) : Generators.missing(c);
            if (importing || !generate && !(J.bool(settings, "generateSources", true) && (missing || Project.of(root, c).modules.stream().anyMatch(Generators::unprocessed)))) return;
            importing = true;
            Thread.ofPlatform().daemon().name("generate").start(() -> {
                try {
                    generate(c, generate);
                } catch (IOException | RuntimeException e) {
                    Log.warn("generate", e);
                } catch (InterruptedException ignored) {
                } finally {
                    importing = false;
                }
            });
            return;
        }
        if (importing) return;
        importing = true;
        Thread.ofPlatform().daemon().name("import").start(() -> {
            try (Progress p = new Progress("Importing " + tool() + " project")) {
                JsonObject old = cached(true);
                if (old != null) on("project", () -> { if (!engine.project.maven) use(Project.of(root, old)); });
                Jdks.Jdk j = jdk(guess());
                JsonObject json = isGradle() ? gradle.importProject(root, j == null ? null : j.home()) : maven.importProject(root, j == null ? null : j.home());
                importError = null;
                on("project", () -> use(Project.of(root, json)));
                if (generate || J.bool(settings, "generateSources", true)) generate(json, generate);
            } catch (Maven.ImportFailed e) {
                importError = e.getMessage();
                rpc.notify("window/showMessage", J.obj("type", 1, "message", tool() + " import failed: " + e.getMessage().lines().findFirst().orElse("")));
                on("project", () -> { if (!ready) use(engine.project); else touch(); rpc.notify("cafebabe/project", describe()); });
            } catch (IOException | RuntimeException e) {
                Log.warn("import", e);
                importError = "Could not run " + tool() + ": " + e.getMessage();
                rpc.notify("window/showMessage", J.obj("type", 1, "message", importError));
                on("project", () -> { if (!ready) use(engine.project); else touch(); });
            } catch (InterruptedException ignored) {
            } finally {
                importing = false;
            }
        });
    }

    /** Runs generators of the build, then annotation processors whose code is missing. */
    private void generate(JsonObject json, boolean asked) throws IOException, InterruptedException {
        Project now = Project.of(root, json);
        int level = now.modules.stream().mapToInt(Module::level).max().orElse(0);
        Jdks.Jdk j = jdk(Math.max(level == 0 ? 21 : level, 17));
        boolean gradle = "gradle".equals(J.str(json, "tool"));
        if (gradle ? !Gradle.generators(json).isEmpty() : asked || Generators.phase(json) != null) try (Progress p = new Progress("Generating sources")) {
            String failed = gradle ? this.gradle.generate(root, j == null ? null : j.home(), json) : maven.generate(root, j == null ? null : j.home(), json);
            if (failed != null) {
                Log.info("generating sources failed: " + failed);
                rpc.notify("window/showMessage", J.obj("type", 2, "message", "Some sources could not be generated: " + failed.lines().filter(l -> l.startsWith("Failed to execute")).findFirst().orElse(failed.lines().findFirst().orElse(""))));
            }
            on("project", () -> use(Project.of(root, json)));
        }
        ask(() -> null); // the project is in use now
        List<Module> ms = engine.project.modules.stream().filter(Generators::unprocessed).toList();
        if (ms.isEmpty()) return;
        try (Progress p = new Progress("Running annotation processors")) {
            for (Module m : ms) builder.build(m, false, false, p::report); // errors show up in the files themselves
            on("project", this::rescanned);
        }
    }

    private void rescanned() { if (engine.rescan()) touch(); }

    /** Language level from the root pom's text; only decides which JDK runs the first import. */
    private int guess() {
        if (isGradle()) return 21; // adjusted to what the Gradle version runs on
        try {
            Matcher m = Pattern.compile("<(?:maven\\.compiler\\.(?:release|source|target)|java\\.version|release|jdk\\.version)>\\s*(?:1\\.)?(\\d+)").matcher(Files.readString(root.resolve("pom.xml")));
            int v = 0;
            while (m.find()) v = Math.max(v, Integer.parseInt(m.group(1)));
            if (v > 0) return Math.max(v, 17); // current Maven plugins want 17
        } catch (IOException ignored) { }
        return 21;
    }

    private JsonObject describe() {
        Project p = engine.project;
        boolean g = "gradle".equals(p.tool) || !p.maven && isGradle();
        return J.obj("root", root.toString(), "maven", p.maven, "tool", g ? "gradle" : p.maven || Files.exists(root.resolve("pom.xml")) ? "maven" : "plain", "error", importError, "mvn", g ? gradle.base(root) : maven.base(root),
                "mavenVersion", p.json.get(g ? "gradleVersion" : "mavenVersion"),
                "mvnHome", builder.jdk == null ? null : String.valueOf(g ? gradle.jdk(root, builder.jdk.home()) : maven.jdk(builder.jdk.home(), J.str(p.json, "mavenVersion"))), "jdk", builder.jdk == null ? null : J.obj("home", builder.jdk.home().toString(), "version", builder.jdk.full()),
                "profiles", p.json.get("profiles"), "activeProfiles", p.json.get("activeProfiles"),
                "modules", J.arr(p.modules, m -> J.obj("id", m.ga(), "artifactId", m.artifactId, "version", m.version, "name", J.str(m.json, "name"), "packaging", m.packaging, "dir", m.dir.toString(), "pom", m.pom.toString(), "level", m.level(), "path", m.json.get("path"), "tasks", m.json.get("tasks"),
                        "sources", J.arr(m.mainRoots, x -> new JsonPrimitive(x.toString())), "testSources", J.arr(m.testRoots, x -> new JsonPrimitive(x.toString())), "jars", m.main.jars().size(),
                        "plugins", m.json.get("plugins"), "tree", m.json.get("tree"), "problems", m.json.get("problems"))));
    }

    /** Picks up changes made outside the editor. */
    private void rescan() {
        if (engine == null || !ready) return;
        if (engine.rescan()) touch();
        if (engine.project.maven && J.bool(settings, "autoImport", true) && !importing && importError == null && cached(false) == null) load(false);
        if (engine.project.maven || importing) return;
        if (Files.exists(root.resolve("pom.xml")) || isGradle()) {
            if (J.bool(settings, "autoImport", true) && importError == null) load(false); // a build was set up meanwhile
        } else if (!Plain.signature(root).equals(plainSignature)) {
            plainSignature = Plain.signature(root);
            use(Project.plain(root)); // jars or IDE settings changed
        }
    }

    // ---- background requests

    private interface Job { Object run() throws Exception; }

    private void job(JsonElement id, String name, Job j) {
        Thread.ofVirtual().name(name).start(() -> {
            try {
                rpc.reply(id, j.run());
            } catch (RpcError e) {
                rpc.fail(id, e.code, e.getMessage());
            } catch (Exception | LinkageError e) {
                Log.warn(name, e);
                rpc.fail(id, -32603, e.getMessage() == null ? e.toString() : e.getMessage());
            }
        });
    }

    private boolean background(JsonElement id, String method, JsonObject p) {
        switch (method) {
            case "cafebabe/build" -> job(id, method, () -> {
                waitReady();
                try (Progress g = new Progress("Build")) {
                    List<Module> ms = new ArrayList<>();
                    String f = J.str(p, "file"), ga = J.str(p, "module");
                    for (Module m : engine.project.modules) if (f == null && ga == null || m.ga().equals(ga)) ms.add(m);
                    if (f != null) { Module m = engine.project.moduleOf(Path.of(f)); if (m != null) ms.add(m); }
                    Builder.Result all = new Builder.Result();
                    for (Module m : ms) {
                        Builder.Result r = builder.build(m, J.bool(p, "test", true), J.bool(p, "full", false), g::report);
                        all.ok &= r.ok;
                        all.compiled += r.compiled;
                        all.problems.addAll(r.problems);
                        all.changed.addAll(r.changed);
                        if (!r.ok) break;
                    }
                    JsonObject o = all.json();
                    o.add("changed", J.arr(all.changed));
                    return o;
                }
            });
            case "cafebabe/test" -> job(id, method, () -> { waitReady(); return runs.test(p); });
            case "cafebabe/main" -> job(id, method, () -> { waitReady(); return runs.main(p); });
            case "cafebabe/stop" -> job(id, method, () -> runs.stop(J.num(p, "run", 0)));
            case "cafebabe/debug" -> job(id, method, () -> { waitReady(); return J.obj("port", DebugServer.start(engine)); });
            default -> { return false; }
        }
        return true;
    }

    private void waitReady() throws InterruptedException {
        for (int i = 0; i < 3000 && (!ready || importing); i++) Thread.sleep(100);
        if (!ready) throw new RpcError(-32803, "The project is still being imported");
        if (builder.jdk == null) throw new RpcError(-32803, "No JDK found; set opts.jdk");
        ask(() -> null); // let pending edits settle
    }

    // ---- requests on the analysis thread

    private void handle(JsonElement id, String method, JsonObject p) {
        if (method.startsWith("$/") && id == null) return;
        Object r = switch (method) {
            case "initialize" -> initialize(p);
            case "initialized" -> { load(false); yield null; }
            case "shutdown", "workspace/didChangeConfiguration", "textDocument/willSave" -> null;
            case "textDocument/didOpen" -> { open(J.sub(p, "textDocument")); yield null; }
            case "textDocument/didChange" -> { change(p); yield null; }
            case "textDocument/didClose" -> { close(Uris.path(J.str(J.sub(p, "textDocument"), "uri"))); yield null; }
            case "textDocument/didSave" -> { rescan(); yield null; }
            case "cafebabe/rescan" -> { rescan(); yield null; }
            case "cafebabe/reload" -> { if (p.has("profiles")) maven.profiles = J.strs(p, "profiles"); load(true); yield null; }
            case "cafebabe/generateSources" -> { load(false, true); yield null; }
            case "cafebabe/describe" -> describe();
            case "cafebabe/mains" -> Tests.mains(engine, p.has("uri") ? engine.sources.get(Uris.path(J.str(p, "uri"))) : null);
            case "cafebabe/locate" -> locate(p);
            case "cafebabe/allTests" -> {
                JsonArray a = new JsonArray();
                for (Source s : engine.sources.all()) if (s.scope != null && s.scope.test) { JsonArray t = Tests.of(engine, s); if (!t.isEmpty()) a.add(J.obj("file", s.path.toString(), "module", s.scope.module.ga(), "tests", t)); }
                yield a;
            }
            case "cafebabe/classes" -> {
                Path near = null;
                try { if (J.str(p, "uri") != null) near = Uris.path(J.str(p, "uri")); } catch (RuntimeException ignored) { }
                Map<String, Integer> picked = new HashMap<>();
                for (var e : J.sub(p, "picked").entrySet()) if (e.getValue().isJsonPrimitive()) picked.put(e.getKey(), e.getValue().getAsInt());
                List<Path> opened = new ArrayList<>();
                for (String f : J.strs(p, "recent")) try { opened.add(Path.of(f)); } catch (RuntimeException ignored) { }
                yield new Classes(engine).search(J.str(p, "query", ""), near, J.bool(p, "all", true), picked, opened);
            }
            case "cafebabe/class" -> {
                var l = new Classes(engine).locate(p.has("uri") ? Uris.path(J.str(p, "uri")) : null, J.str(p, "class"));
                yield l == null ? null : l.json();
            }
            case "cafebabe/jar" -> new Jars(engine).list(p);
            case "cafebabe/jarFile" -> { Path f = new Jars(engine).extract(p); yield f == null ? null : J.obj("path", f.toString()); }
            case "cafebabe/beans" -> engine.spring.beans();
            case "cafebabe/endpoints" -> engine.spring.endpoints();
            case "workspace/symbol" -> engine.workspaceSymbols(J.str(p, "query", ""));
            case "workspace/willRenameFiles" -> {
                JsonArray all = new JsonArray();
                for (JsonObject f : J.objs(p, "files")) { JsonObject e = engine.willRename(Uris.path(J.str(f, "oldUri")), Uris.path(J.str(f, "newUri"))); if (e != null && e.has("documentChanges")) all.addAll(e.getAsJsonArray("documentChanges")); }
                yield all.isEmpty() ? null : J.obj("documentChanges", all);
            }
            case "completionItem/resolve" -> engine.resolveItem(p);
            case "callHierarchy/incomingCalls" -> engine.incomingCalls(J.sub(p, "item"));
            case "callHierarchy/outgoingCalls" -> engine.outgoingCalls(J.sub(p, "item"), J.bool(p, "implementations", false));
            case "cafebabe/hierarchyItem" -> engine.hierarchyItem(J.sub(p, "item"));
            case "typeHierarchy/supertypes" -> engine.supertypes(J.sub(p, "item"));
            case "typeHierarchy/subtypes" -> engine.subtypes(J.sub(p, "item"));
            default -> document(method, p);
        };
        if (id != null) rpc.reply(id, r);
    }

    private Object document(String method, JsonObject p) {
        String uri = J.str(J.sub(p, "textDocument"), "uri", J.str(p, "uri"));
        Path path = uri == null ? null : Uris.path(uri);
        if (path != null && engine.configs.containsKey(path)) {
            var f = engine.spring.file(path, engine.configs.get(path));
            int o = p.has("position") ? engine.configs.get(path).offset(J.sub(p, "position")) : 0;
            return switch (method) {
                case "textDocument/completion" -> f.complete(o);
                case "textDocument/definition" -> f.definition(o);
                case "textDocument/hover" -> f.hover(o);
                case "textDocument/references" -> f.references(o);
                case "textDocument/documentSymbol" -> f.symbols();
                case "textDocument/codeAction" -> f.actions(J.sub(p, "context"));
                default -> null;
            };
        }
        if (path != null && poms.containsKey(path)) {
            Pom pom = new Pom(engine.project, path, poms.get(path));
            int o = p.has("position") ? poms.get(path).offset(J.sub(p, "position")) : 0;
            return switch (method) {
                case "textDocument/completion" -> pom.complete(o);
                case "textDocument/definition" -> { var l = pom.definition(o); yield l == null ? null : l.json(); }
                case "textDocument/hover" -> pom.hover(o);
                default -> null;
            };
        }
        Source s = path == null ? null : engine.sources.get(path);
        if (s == null) {
            if (uri == null) throw new RpcError(-32601, "Unsupported: " + method);
            return null;
        }
        if (s.scope == null) s.scope = engine.origin(path);
        boolean lib = engine.library.contains(path);
        Text t = s.text;
        int o = p.has("position") ? t.offset(J.sub(p, "position")) : 0;
        JsonObject range = J.sub(p, "range");
        int from = p.has("range") ? t.offset(J.sub(range, "start")) : 0, to = p.has("range") ? t.offset(J.sub(range, "end")) : t.s.length();
        return switch (method) {
            case "textDocument/completion" -> {
                // "{" only starts placeholders; everywhere else it opens a block.
                if ("{".equals(J.str(J.sub(p, "context"), "triggerCharacter"))) yield engine.spring.complete(s, o);
                yield engine.complete(s, o);
            }
            case "textDocument/hover" -> engine.hover(s, o);
            case "textDocument/signatureHelp" -> engine.signatureHelp(s, o);
            case "textDocument/definition", "textDocument/declaration" -> J.arr(engine.definition(s, o), Text.Loc::json);
            case "textDocument/typeDefinition" -> J.arr(engine.typeDefinition(s, o), Text.Loc::json);
            case "textDocument/implementation" -> J.arr(engine.implementation(s, o), Text.Loc::json);
            case "textDocument/references" -> engine.allReferences(s, o, J.bool(J.sub(p, "context"), "includeDeclaration", true));
            case "textDocument/documentHighlight" -> engine.highlights(s, o);
            case "textDocument/documentSymbol" -> engine.documentSymbols(s);
            case "textDocument/semanticTokens/full" -> engine.semanticTokens(s);
            case "textDocument/inlayHint" -> lib ? null : engine.inlayHints(s, from, to);
            case "textDocument/prepareRename" -> engine.prepareRename(s, o);
            case "textDocument/rename" -> engine.rename(s, o, J.str(p, "newName"));
            case "textDocument/codeAction" -> lib ? sourceActions(path) : actions.actions(s, from, to, J.sub(p, "context"));
            case "textDocument/prepareCallHierarchy" -> engine.prepareHierarchy(s, o, false);
            case "textDocument/prepareTypeHierarchy" -> engine.prepareHierarchy(s, o, true);
            case "textDocument/foldingRange" -> folds(s);
            case "textDocument/formatting", "textDocument/rangeFormatting" -> {
                boolean whole = method.equals("textDocument/formatting");
                JsonObject f = J.sub(settings, "format").deepCopy(), given = J.sub(p, "options");
                for (String k : new String[] {"tabSize", "insertSpaces"}) if (!f.has(k) && given.has(k)) f.add(k, given.get(k));
                if (s.groovy) yield Format.groovy(t, whole ? 0 : from, whole ? -1 : to, J.num(J.sub(f, "groovy"), "tabSize", J.num(f, "tabSize", 4)), J.bool(f, "insertSpaces", true), J.sub(f, "groovy"));
                yield format.java(t, whole ? 0 : from, whole ? -1 : to, f, s.scope.module.level());
            }
            case "cafebabe/attached" -> { var l = engine.attached(s, o); yield l == null ? null : l.json(); }
            case "cafebabe/downloadSources" -> {
                Project.Dep d = engine.library.decompiled(path) ? engine.library.dependency(engine.project, path) : null;
                if (d != null) { fetched.add(gav(d)); download(d, true); }
                yield d == null ? "" : d.artifactId();
            }
            case "cafebabe/completeExpression" -> engine.completeExpression(s, J.num(p, "line", 0), J.str(p, "text", ""), J.num(p, "col", 0));
            case "cafebabe/stepTargets" -> cafebabe.debug.StepTargets.of(engine, s, J.num(p, "line", 0));
            case "cafebabe/tests" -> Tests.of(engine, s);
            case "cafebabe/testClasses" -> Tests.runnable(engine, s, J.str(p, "type"));
            case "cafebabe/counterpart" -> J.arr(Tests.counterpart(engine, s), x -> x.path.toString());
            case "cafebabe/createTest" -> Tests.create(engine, s, J.str(p, "type", s.topLevel().isEmpty() ? s.base() : s.topLevel().get(0)), J.str(p, "framework"));
            case "cafebabe/fqn" -> {
                Sym.Ref r = engine.at(s, o);
                yield r == null ? null : r.sym().owner().replace('$', '.') + (r.sym().kind() == Sym.Kind.TYPE ? "" : "#" + r.sym().name());
            }
            default -> throw new RpcError(-32601, "Unsupported: " + method);
        };
    }

    private JsonArray folds(Source s) {
        JsonArray out = new JsonArray();
        var im = new Imports(s.text, s.groovy, s.pkg()).list;
        if (im.size() > 1) out.add(J.obj("startLine", s.text.line(im.get(0).start()), "endLine", s.text.line(im.get(im.size() - 1).start()), "kind", "imports"));
        Deque<Integer> open = new ArrayDeque<>();
        for (Lexer.Token t : Lexer.lex(s.text.s, s.groovy)) {
            if (t.is("{")) open.push(s.text.line(t.start()));
            else if (t.is("}") && !open.isEmpty()) { int a = open.pop(), b = s.text.line(t.start()); if (b > a + 1) out.add(J.obj("startLine", a, "endLine", b - 1)); }
        }
        Matcher m = Pattern.compile("(?s)/\\*.*?\\*/").matcher(s.text.s);
        while (m.find()) if (m.group().contains("\n")) out.add(J.obj("startLine", s.text.line(m.start()), "endLine", s.text.line(m.end() - 1), "kind", "comment"));
        return out;
    }

    /** Source position for a stack trace element. */
    private JsonObject locate(JsonObject p) {
        String cls = J.str(p, "class", "");
        Source s = engine.sources.type(null, cls);
        Path f = s != null ? s.path : null;
        if (f == null) for (Module m : engine.project.modules) if ((f = engine.library.source(m.test, cls)) != null) break;
        return f == null ? null : J.obj("path", f.toString(), "library", engine.library.contains(f));
    }

    private JsonObject initialize(JsonObject p) {
        settings = J.sub(p, "initializationOptions");
        String r = J.str(p, "rootUri");
        root = r != null ? Uris.path(r) : Path.of("").toAbsolutePath();
        dist = Path.of(System.getProperty("cafebabe.dist"));
        Path cache = Path.of(J.str(settings, "cache", System.getProperty("user.home") + "/.cache/cafebabe"));
        engine = new Engine(cache);
        engine.settings = settings;
        engine.checkCancelled = () -> { JsonElement c = current; if (c != null && cancelled.contains(c)) throw new Cancelled(); };
        actions = new Actions(engine);
        maven = new Maven(dist, cache);
        maven.command = J.str(settings, "mvn");
        maven.profiles = J.strs(settings, "profiles");
        gradle = new Gradle(cache);
        gradle.command = J.str(settings, "gradle");
        builder = new Builder(engine, dist);
        runs = new Runs(engine, builder, maven, gradle, rpc::notify);
        engine.project = Project.plain(root);
        engine.library.missingSources = (s, d) -> {
            if (J.bool(settings, "downloadSources", true) && !d.groupId().isEmpty() && fetched.add(gav(d))) download(d, false);
        };
        Log.info("cafebabe for " + root + " on Java " + Runtime.version());
        return J.obj("serverInfo", J.obj("name", "cafebabe", "version", "0.1.0"), "capabilities", J.obj(
                "positionEncoding", "utf-16",
                "textDocumentSync", J.obj("openClose", true, "change", 2, "save", true),
                "completionProvider", J.obj("triggerCharacters", List.of(".", "@", "<", "{"), "resolveProvider", true),
                "signatureHelpProvider", J.obj("triggerCharacters", List.of("(", ",")),
                "hoverProvider", true, "definitionProvider", true, "declarationProvider", true, "typeDefinitionProvider", true, "implementationProvider", true, "referencesProvider", true,
                "documentHighlightProvider", true, "documentSymbolProvider", true, "workspaceSymbolProvider", true, "foldingRangeProvider", true, "inlayHintProvider", true,
                "codeActionProvider", J.obj("codeActionKinds", List.of("quickfix", "refactor.extract", "refactor.inline", "source.organizeImports", "source.generate", "source.implement", "source.test")),
                "documentFormattingProvider", true, "documentRangeFormattingProvider", true,
                "renameProvider", J.obj("prepareProvider", true), "callHierarchyProvider", true, "typeHierarchyProvider", true,
                "semanticTokensProvider", J.obj("legend", J.obj("tokenTypes", Engine.TOKEN_TYPES, "tokenModifiers", Engine.TOKEN_MODIFIERS), "full", true),
                "workspace", J.obj("fileOperations", J.obj("willRename", J.obj("filters", List.of(J.obj("scheme", "file", "pattern", J.obj("glob", "**/*.{java,groovy}"))))))));
    }

    private static String gav(Project.Dep d) { return d.groupId() + ":" + d.artifactId() + ":" + d.version(); }

    /** Fetches a library's sources; the client then swaps them in for decompiled files. */
    private void download(Project.Dep d, boolean asked) {
        Thread.startVirtualThread(() -> {
            boolean ok;
            try (Progress g = new Progress("Downloading sources of " + d.artifactId())) { 
                Path jdk = builder.jdk == null ? null : builder.jdk.home();
                ok = "gradle".equals(engine.project.tool) ? !gradle.fetch(root, jdk, engine.project.json, gav(d) + ":sources").isEmpty() : maven.fetch(root, jdk, gav(d) + ":jar:sources");
            }
            rpc.notify("cafebabe/sources", J.obj("artifact", d.artifactId() + " " + d.version(), "dir", engine.library.decompiled(d).toString(), "ok", ok, "asked", asked));
        });
    }

    private JsonArray sourceActions(Path p) {
        Project.Dep d = engine.library.decompiled(p) ? engine.library.dependency(engine.project, p) : null;
        if (d == null) return new JsonArray();
        String t = "Download sources of " + d.artifactId() + " " + d.version();
        return J.arr(List.of(J.obj("title", t, "kind", "quickfix", "command", J.obj("title", t, "command", "cafebabe.downloadSources"))));
    }

    private void open(JsonObject d) {
        Path p = Uris.path(J.str(d, "uri"));
        if (p == null) return;
        if (p.getFileName().toString().equals("pom.xml") || p.toString().endsWith(".pom")) {
            poms.put(p, new Text(J.str(d, "text", "")));
            pomVersions.put(p, J.num(d, "version", 0));
            dirty.add(p);
        } else if (cafebabe.spring.Config.is(p)) {
            engine.configs.put(p, new Text(J.str(d, "text", "")));
            pomVersions.put(p, J.num(d, "version", 0));
            dirty.add(p);
        } else if (p.toString().matches(".*\\.(java|groovy|gvy)")) {
            engine.open(p, J.str(d, "text", ""), J.num(d, "version", 0));
            edited(p);
        }
    }

    private void change(JsonObject p) {
        JsonObject d = J.sub(p, "textDocument");
        Path path = Uris.path(J.str(d, "uri"));
        Source s = engine.sources.get(path);
        Text t = poms.containsKey(path) ? poms.get(path) : engine.configs.containsKey(path) ? engine.configs.get(path) : s == null ? null : s.text;
        if (t == null) return;
        for (JsonObject c : J.objs(p, "contentChanges")) {
            String n = J.str(c, "text", "");
            if (!c.has("range")) { t = new Text(n); continue; }
            JsonObject r = J.sub(c, "range");
            t = new Text(t.s.substring(0, t.offset(J.sub(r, "start"))) + n + t.s.substring(t.offset(J.sub(r, "end"))));
        }
        int v = J.num(d, "version", 0);
        if (engine.configs.containsKey(path)) { engine.configs.put(path, t); pomVersions.put(path, v); dirty.add(path); }
        else if (poms.containsKey(path)) { poms.put(path, t); pomVersions.put(path, v); dirty.add(path); }
        else { engine.sources.open(path, t.s, v); edited(path); }
    }

    private void close(Path p) {
        if (p == null) return;
        if (poms.remove(p) == null && engine.configs.remove(p) == null) engine.sources.close(p);
        dirty.remove(p);
        rpc.notify("textDocument/publishDiagnostics", J.obj("uri", Uris.of(p), "diagnostics", new JsonArray()));
    }
}
