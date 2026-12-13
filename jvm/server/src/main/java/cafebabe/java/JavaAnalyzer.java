package cafebabe.java;

import cafebabe.*;
import cafebabe.Project.Scope;
import cafebabe.Sources.Source;

import com.sun.source.tree.*;
import com.sun.source.util.*;
import com.sun.tools.javac.api.JavacTaskImpl;
import com.sun.tools.javac.api.JavacTool;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Function;

import javax.annotation.processing.Processor;
import javax.lang.model.element.TypeElement;
import javax.tools.*;

/** Drives javac as an in-process analyser. Not thread-safe: all calls come from the analysis thread. */
public final class JavaAnalyzer {
    private final Sources sources;
    /** Java text (stubs) for a Groovy file, supplied by the Groovy side. */
    private final Function<Source, String> stubs;
    private final Map<Scope, StandardJavaFileManager> managers = new HashMap<>();
    private final Map<Scope, Optional<URLClassLoader>> lombok = new HashMap<>();
    private final Map<Source, String> expanded = new WeakHashMap<>();
    private final Map<Source, Long> expandedStamp = new WeakHashMap<>();
    private final Map<Source, JavaUnit> cache = new LinkedHashMap<>(16, .75f, true);
    private final Map<Source, Long> cacheStamp = new HashMap<>();
    public Path jdk;

    public JavaAnalyzer(Sources sources, Function<Source, String> stubs) {
        this.sources = sources;
        this.stubs = stubs;
    }

    public void reset() {
        for (StandardJavaFileManager m : managers.values()) try { m.close(); } catch (IOException ignored) { }
        managers.clear();
        lombok.clear();
        expanded.clear();
        expandedStamp.clear();
        cache.clear();
        cacheStamp.clear();
        worlds.clear();
        worldStamps.clear();
    }

    private StandardJavaFileManager manager(Scope scope) {
        return managers.computeIfAbsent(scope, s -> {
            StandardJavaFileManager m = JavacTool.create().getStandardFileManager(d -> { }, Locale.ENGLISH, StandardCharsets.UTF_8);
            try {
                List<Path> cp = new ArrayList<>();
                for (Path p : s.jars()) if (Files.exists(p)) cp.add(p);
                // Compiled output last: covers classes produced by tools we don't index (e.g. other JVM languages).
                for (Scope v : s.visible()) if (Files.isDirectory(v.output())) cp.add(v.output());
                m.setLocationFromPaths(StandardLocation.CLASS_PATH, cp);
                if (jdk != null && Files.exists(jdk.resolve("lib/modules")) && !jdk.equals(Path.of(System.getProperty("java.home"))))
                    m.handleOption("--system", List.of(jdk.toString()).iterator());
            } catch (IOException | IllegalArgumentException e) {
                Log.warn("classpath of " + s, e);
            }
            return m;
        });
    }

    /** Class loader holding the project's Lombok, if it uses one. */
    private URLClassLoader lombok(Scope scope) {
        return lombok.computeIfAbsent(scope, s -> {
            List<Path> candidates = new ArrayList<>(s.jars());
            for (String p : J.strs(s.module.compiler(), "processorPath")) candidates.add(Path.of(p));
            for (Path p : candidates) {
                if (!p.getFileName().toString().startsWith("lombok-") || p.getFileName().toString().contains("mapstruct")) continue;
                // Lombok breaks on compilers newer than itself, and we run our own JDK's compiler: prefer the bundled, newer one.
                Path bundled = Path.of(System.getProperty("cafebabe.dist", "."), "lombok.jar");
                if (Files.exists(bundled)) p = bundled;
                try {
                    return Optional.of(new URLClassLoader(new URL[] {p.toUri().toURL()}, getClass().getClassLoader()));
                } catch (MalformedURLException ignored) { }
            }
            return Optional.empty();
        }).orElse(null);
    }

    private static boolean usesLombok(String text) { return text.contains("lombok."); }

    private JavacTaskImpl task(Scope scope, SourceManager fm, DiagnosticListener<JavaFileObject> sink, List<? extends JavaFileObject> roots, boolean lint, boolean process) {
        List<String> o = new ArrayList<>(List.of("-implicit:none", "-Xprefer:source", "-XDshould-stop.ifError=FLOW", "-XDcompilePolicy=attr", "-XDide", "-g", "-parameters", "-Xmaxerrs", "1000", "-Xmaxwarns", "1000"));
        int running = Runtime.version().feature(), level = scope.module.level();
        if (fm.module == null && level >= 8 && level <= running) o.addAll(List.of("-source", "" + level, "-target", "" + level));
        if ("true".equals(J.str(scope.module.compiler(), "enablePreview")) && level == running) o.add("--enable-preview");
        o.add(lint ? "-Xlint:-options,deprecation,removal,unchecked,cast,fallthrough,divzero,empty,finally,overrides,static,try" : "-Xlint:none");
        List<String> args = J.strs(scope.module.compiler(), "args");
        for (int i = 0; i + 1 < args.size(); i++) if (args.get(i).equals("--add-exports") || args.get(i).equals("--add-modules")) o.addAll(List.of(args.get(i), args.get(i + 1)));
        URLClassLoader lk = process ? lombok(scope) : null;
        if (lk == null) o.add("-proc:none");
        JavacTaskImpl t = (JavacTaskImpl) JavacTool.create().getTask(new PrintWriter(Writer.nullWriter()), fm, sink, o, null, roots);
        if (lk != null) {
            List<Processor> ps = new ArrayList<>();
            for (String n : new String[] {"lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "lombok.launch.AnnotationProcessorHider$ClaimingProcessor"}) {
                try {
                    var c = Class.forName(n, true, lk).getDeclaredConstructor();
                    c.setAccessible(true);
                    ps.add((Processor) c.newInstance());
                } catch (ReflectiveOperationException | LinkageError e) {
                    Log.warn("lombok", e);
                }
            }
            t.setProcessors(ps);
        }
        return t;
    }

    /** What other files see of this one: plain text, a Groovy stub, or Lombok-expanded source. */
    private String view(Scope scope, Source s) {
        if (s.groovy) return stubs.apply(s);
        if (!usesLombok(s.text.s)) return s.text.s;
        if (!Objects.equals(expandedStamp.get(s), s.stamp)) expandLombok(s.scope == null ? scope : s.scope);
        return expanded.getOrDefault(s, s.text.s);
    }

    /** Runs Lombok over all stale Lombok users of a scope at once and keeps the pretty-printed result. */
    private void expandLombok(Scope scope) {
        List<Source> stale = new ArrayList<>();
        for (Source s : sources.all())
            if (s.scope == scope && !s.groovy && usesLombok(s.text.s) && !Objects.equals(expandedStamp.get(s), s.stamp)) stale.add(s);
        for (Source s : stale) { expandedStamp.put(s, s.stamp); expanded.put(s, s.text.s); }
        if (lombok(scope) == null || stale.isEmpty()) return;
        SourceManager fm = new SourceManager(manager(scope), scope, sources, s -> s.groovy ? stubs.apply(s) : expanded.getOrDefault(s, s.text.s));
        List<SourceManager.Unit> roots = new ArrayList<>();
        for (Source s : stale) if (!s.topLevel().isEmpty()) roots.add(new SourceManager.Unit(s, s.topLevel().get(0), s.text.s));
        try {
            JavacTaskImpl t = task(scope, fm, d -> { }, roots, false, true);
            List<CompilationUnitTree> cus = new ArrayList<>();
            t.parse().forEach(cus::add);
            t.enter(cus);
            for (int i = 0; i < cus.size(); i++) expanded.put(roots.get(i).source, cus.get(i).toString());
        } catch (Throwable e) {
            Log.warn("lombok expansion in " + scope, e);
        }
    }

    /** Attributed unit for the file's current content, cached until any source changes. */
    public JavaUnit analyze(Source s) {
        JavaUnit u = cache.get(s);
        if (u != null && Objects.equals(cacheStamp.get(s), sources.stamp)) return u;
        long stamp = sources.stamp;
        u = analyze(s, s.text.s, true);
        cache.put(s, u);
        cacheStamp.put(s, stamp);
        while (cache.size() > 12) {
            Source eldest = cache.keySet().iterator().next();
            cache.remove(eldest);
            cacheStamp.remove(eldest);
        }
        return u;
    }

    /** Attributes one file with substituted text; only its own classes are attributed. */
    public JavaUnit analyze(Source s, String text, boolean lint) {
        try {
            return run(s, text, lint, usesLombok(text));
        } catch (RuntimeException | Error e) {
            if (!usesLombok(text)) throw e;
            Log.warn("analysis with Lombok failed, retrying without", e);
            return run(s, text, lint, false);
        }
    }

    /** Where Library keeps the sources of the JDK. */
    private static final java.util.regex.Pattern JDK_FILE = java.util.regex.Pattern.compile("/library/jdk-[^/]+/(\\w+\\.[\\w.]+)/");

    private JavaUnit run(Source s, String text, boolean lint, boolean process) {
        Scope scope = s.scope;
        JavaUnit u = new JavaUnit();
        u.source = s;
        u.text = text.equals(s.text.s) ? s.text : new Text(text);
        SourceManager fm = new SourceManager(manager(scope), scope, sources, x -> view(scope, x));
        List<String> names = s.topLevel();
        fm.target = s;
        fm.targetUnit = new SourceManager.Unit(s, names.isEmpty() ? s.base() : names.get(0), text);
        var jdkFile = JDK_FILE.matcher(s.path.toString().replace('\\', '/'));
        if (jdkFile.find()) fm.module = jdkFile.group(1);
        u.task = task(scope, fm, d -> { if (d.getSource() != null && SourceManager.sourceOf(d.getSource()) == s) u.diagnostics.add(d); }, List.of(fm.targetUnit), lint, process);
        u.cu = u.task.parse().iterator().next();
        u.trees = Trees.instance(u.task);
        u.pos = u.trees.getSourcePositions();
        u.elements = u.task.getElements();
        u.types = u.task.getTypes();
        u.task.enter(List.of(u.cu));
        List<TypeElement> own = new ArrayList<>();
        for (Tree t : u.cu.getTypeDecls())
            if (t instanceof ClassTree && u.trees.getElement(new TreePath(new TreePath(u.cu), t)) instanceof TypeElement e) own.add(e);
        u.task.analyze(own);
        return u;
    }

    private final Map<Scope, JavaUnit> worlds = new HashMap<>();
    private final Map<Scope, Long> worldStamps = new HashMap<>();

    /** A symbol table for a scope with no file under analysis; used to mirror Java types into Groovy. */
    public JavaUnit world(Scope scope) {
        JavaUnit w = worlds.get(scope);
        if (w != null && worldStamps.get(scope) == sources.javaStamp) return w;
        w = new JavaUnit();
        worldStamps.put(scope, sources.javaStamp);
        SourceManager fm = new SourceManager(manager(scope), scope, sources, x -> view(scope, x));
        w.task = task(scope, fm, d -> { }, List.of(new SimpleJavaFileObject(URI.create("mem:///CafebabeWorld.java"), JavaFileObject.Kind.SOURCE) {
            @Override public CharSequence getCharContent(boolean i) { return "class CafebabeWorld$ {}"; }
        }), false, false);
        w.cu = w.task.parse().iterator().next();
        w.task.enter(List.of(w.cu));
        w.trees = Trees.instance(w.task);
        w.pos = w.trees.getSourcePositions();
        w.elements = w.task.getElements();
        w.types = w.task.getTypes();
        worlds.put(scope, w);
        return w;
    }

    /** Parse only, for files outside the project (library sources). */
    public static JavaUnit parse(String name, String text) {
        JavaUnit u = new JavaUnit();
        u.text = new Text(text);
        u.task = (JavacTaskImpl) JavacTool.create().getTask(new PrintWriter(Writer.nullWriter()), null, d -> { }, List.of("-proc:none"), null,
                List.of(new SimpleJavaFileObject(URI.create("mem:///" + name), JavaFileObject.Kind.SOURCE) {
                    @Override public CharSequence getCharContent(boolean i) { return text; }
                    @Override public boolean isNameCompatible(String s, Kind k) { return true; }
                }));
        u.cu = u.task.parse().iterator().next();
        u.trees = Trees.instance(u.task);
        u.pos = u.trees.getSourcePositions();
        return u;
    }
}
