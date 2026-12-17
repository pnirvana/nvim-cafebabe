package cafebabe;

import com.google.gson.*;

import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

/** The imported Maven reactor (or a synthetic single module for loose files). */
public final class Project {
    public record Dep(String groupId, String artifactId, String version, String classifier, String scope, Path file, boolean reactor) {
        public boolean onCompile() { return !"test".equals(scope) && !"runtime".equals(scope); }
        public boolean onRuntime() { return "compile".equals(scope) || "runtime".equals(scope); }
        public String ga() { return groupId + ":" + artifactId; }
    }

    public static final class Module {
        public JsonObject json = new JsonObject();
        public String groupId = "", artifactId = "", version = "", packaging = "jar";
        public Path dir, pom, target, classes, testClasses;
        public List<Path> mainRoots = new ArrayList<>(), testRoots = new ArrayList<>();
        public List<Dep> deps = new ArrayList<>();
        public String ga() { return groupId + ":" + artifactId; }
        public final Scope main = new Scope(this, false), test = new Scope(this, true);
        public Scope scope(boolean t) { return t ? test : main; }
        public JsonObject compiler() { return J.sub(json, "compiler"); }
        /** Folders of classes compiled by the build from other languages, e.g. Kotlin. */
        public List<Path> otherClasses = new ArrayList<>(), testOtherClasses = new ArrayList<>();
        /** Where resources go when not next to the classes, as with Gradle. */
        public Path resourcesOutput, testResourcesOutput;
        public boolean gradle() { return json.has("path"); }
        public JsonObject surefire() { return J.sub(json, "surefire"); }

        /** Java language level as a plain major version. */
        public int level() {
            for (String k : new String[] {"release", "source", "target"}) {
                String v = J.str(compiler(), k);
                if (v == null) continue;
                try { return Integer.parseInt(v.startsWith("1.") ? v.substring(2) : v); } catch (NumberFormatException ignored) { }
            }
            return 0;
        }
        @Override public String toString() { return artifactId; }
    }

    /** Main or test view of a module: what its sources can see. */
    public static final class Scope {
        public final Module module;
        public final boolean test;
        private Set<Scope> visible;
        private List<Path> jars;
        Project project;
        Scope(Module m, boolean test) { module = m; this.test = test; }

        /** This scope and every reactor scope whose sources it can see, nearest first. */
        public Set<Scope> visible() {
            if (visible == null) {
                Set<Scope> s = new LinkedHashSet<>();
                s.add(this);
                if (test) s.add(module.main);
                for (Dep d : module.deps) {
                    if (!d.reactor || !test && !d.onCompile()) continue;
                    Module m = project.module(d.ga());
                    if (m != null) s.add("tests".equals(d.classifier) ? m.test : m.main);
                }
                visible = s;
            }
            return visible;
        }

        public List<Path> jars() {
            if (jars == null) {
                jars = new ArrayList<>();
                for (Dep d : module.deps) if (!d.reactor && d.file != null && (test || d.onCompile())) jars.add(d.file);
            }
            return jars;
        }

        public List<Path> roots() { return test ? module.testRoots : module.mainRoots; }
        public Path output() { return test ? module.testClasses : module.classes; }
        public Path resourcesOutput() {
            Path r = test ? module.testResourcesOutput : module.resourcesOutput;
            return r != null ? r : output();
        }
        public List<Path> otherClasses() { return test ? module.testOtherClasses : module.otherClasses; }

        /** Compiler settings of this scope: Gradle has them per source set. */
        public JsonObject compiler() {
            return test && module.json.has("testCompiler") ? J.sub(module.json, "testCompiler") : module.compiler();
        }

        /** Folder for the code of annotation processors; null when they are switched off. */
        public Path annotations() {
            if ("none".equals(J.str(compiler(), "proc"))) return null;
            String a = J.str(module.json, test ? "testAnnotations" : "annotations");
            if (a != null) return Path.of(a);
            return module.target.resolve(test ? "generated-test-sources/test-annotations" : "generated-sources/annotations");
        }

        /** Compile classpath with output directories of visible scopes. */
        public List<Path> classpath() {
            List<Path> cp = new ArrayList<>();
            for (Scope s : visible()) {
                if (s != this) cp.add(s.output());
                cp.addAll(s.otherClasses());
            }
            cp.addAll(jars());
            return cp;
        }

        /** Runtime classpath, outputs first. */
        public List<Path> runtime() {
            LinkedHashSet<Path> cp = new LinkedHashSet<>();
            cp.add(output());
            cp.add(resourcesOutput());
            cp.addAll(otherClasses());
            if (test) { cp.add(module.classes); cp.add(module.main.resourcesOutput()); cp.addAll(module.otherClasses); }
            for (Dep d : module.deps) {
                if (!test && !d.onRuntime()) continue;
                Module m = d.reactor ? project.module(d.ga()) : null;
                if (m != null) {
                    Scope s = "tests".equals(d.classifier) ? m.test : m.main;
                    cp.add(s.output());
                    cp.add(s.resourcesOutput());
                    cp.addAll(s.otherClasses());
                } else if (d.file != null) cp.add(d.file);
            }
            return new ArrayList<>(cp);
        }

        @Override public String toString() { return module.artifactId + (test ? " (test)" : ""); }
    }

    public Path root;
    public JsonObject json = new JsonObject();
    public List<Module> modules = new ArrayList<>();
    private final Map<String, Module> byGa = new HashMap<>();
    /** Whether a build tool's import is in use; false for loose files and until an import is there. */
    public boolean maven;
    /** maven or gradle. */
    public String tool = "maven";

    public Module module(String ga) { return byGa.get(ga); }

    public Path localRepository() {
        String r = J.str(json, "localRepository");
        return r != null ? Path.of(r) : Path.of(System.getProperty("user.home"), ".m2", "repository");
    }

    public static Project of(Path root, JsonObject json) {
        Project p = new Project();
        p.root = root;
        p.json = json;
        p.maven = true;
        p.tool = J.str(json, "tool", "maven");
        for (JsonObject o : J.objs(json, "modules")) {
            Module m = new Module();
            m.json = o;
            m.groupId = J.str(o, "groupId");
            m.artifactId = J.str(o, "artifactId");
            m.version = J.str(o, "version");
            m.packaging = J.str(o, "packaging", "jar");
            m.dir = Path.of(J.str(o, "dir"));
            m.pom = Path.of(J.str(o, "pom"));
            m.target = Path.of(J.str(o, "target"));
            m.classes = Path.of(J.str(o, "classes"));
            m.testClasses = Path.of(J.str(o, "testClasses"));
            for (String s : J.strs(o, "otherClasses")) m.otherClasses.add(Path.of(s));
            for (String s : J.strs(o, "testOtherClasses")) m.testOtherClasses.add(Path.of(s));
            if (J.str(o, "resourcesOutput") != null) m.resourcesOutput = Path.of(J.str(o, "resourcesOutput"));
            if (J.str(o, "testResourcesOutput") != null) m.testResourcesOutput = Path.of(J.str(o, "testResourcesOutput"));
            for (String s : J.strs(o, "sources")) if (!s.contains("groovy-stubs")) m.mainRoots.add(Path.of(s).normalize());
            for (String s : J.strs(o, "testSources")) if (!s.contains("groovy-stubs")) m.testRoots.add(Path.of(s).normalize());
            for (JsonObject d : J.objs(o, "dependencies")) {
                String f = J.str(d, "file"), type = J.str(d, "type", "jar");
                if (type.equals("pom")) continue;
                m.deps.add(new Dep(J.str(d, "groupId"), J.str(d, "artifactId"), J.str(d, "version"), J.str(d, "classifier"),
                        J.str(d, "scope", "compile"), f == null ? null : Path.of(f), J.bool(d, "reactor", false)));
            }
            p.add(m);
        }
        p.generated();
        return p;
    }

    /** Takes in folders that a build has created since. */
    public void generated() {
        if (maven && !"gradle".equals(tool)) for (Module m : modules) {
            generated(m.target.resolve("generated-sources"), m.mainRoots);
            generated(m.target.resolve("generated-test-sources"), m.testRoots);
        }
    }

    /** Used for loose files, and until (or if) the Maven import fails. */
    public static Project plain(Path root) {
        Project p = new Project();
        p.root = root;
        Module m = new Module();
        m.artifactId = root.getFileName() == null ? "project" : root.getFileName().toString();
        m.dir = root;
        m.pom = root.resolve("pom.xml");
        m.target = root.resolve("target");
        m.classes = m.target.resolve("classes");
        m.testClasses = m.target.resolve("test-classes");
        boolean std = false;
        for (String l : new String[] {"java", "groovy"}) {
            if (Files.isDirectory(root.resolve("src/main/" + l))) { m.mainRoots.add(root.resolve("src/main/" + l)); std = true; }
            if (Files.isDirectory(root.resolve("src/test/" + l))) { m.testRoots.add(root.resolve("src/test/" + l)); std = true; }
        }
        if (!std && Files.isDirectory(root.resolve("src"))) m.mainRoots.add(root.resolve("src"));
        p.add(m);
        return p;
    }

    private void add(Module m) {
        m.main.project = m.test.project = this;
        modules.add(m);
        byGa.put(m.ga(), m);
    }

    private static void generated(Path dir, List<Path> into) {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(Files::isDirectory).filter(d -> !d.getFileName().toString().contains("stubs")).sorted().forEach(d -> {
                if (into.stream().noneMatch(r -> r.startsWith(d))) into.add(d);
            });
        } catch (IOException ignored) { }
    }

    /** Innermost module containing the path. */
    public Module moduleOf(Path p) {
        Module best = null;
        for (Module m : modules) if (p.startsWith(m.dir) && (best == null || m.dir.startsWith(best.dir))) best = m;
        return best;
    }

    public Scope scopeOf(Path p) {
        Scope best = null;
        int len = -1;
        for (Module m : modules) for (Scope s : List.of(m.main, m.test)) for (Path r : s.roots())
            if (p.startsWith(r) && r.getNameCount() > len) { best = s; len = r.getNameCount(); }
        if (best != null) return best;
        Module m = moduleOf(p);
        return m == null ? null : m.scope(p.toString().contains(File.separator + "test" + File.separator));
    }

    /** Modules in dependency order, restricted to the given one and everything it needs. */
    public List<Module> upstream(Module m) {
        List<Module> out = new ArrayList<>();
        // Maven already sorts the reactor, so filtering keeps build order.
        Set<Module> need = new HashSet<>(Set.of(m));
        for (Dep d : m.deps) if (d.reactor && module(d.ga()) != null) need.add(module(d.ga()));
        for (Module x : modules) if (need.contains(x)) out.add(x);
        return out;
    }
}
