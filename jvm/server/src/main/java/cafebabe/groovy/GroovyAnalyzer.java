package cafebabe.groovy;

import cafebabe.*;
import cafebabe.Project.Scope;
import cafebabe.Sources.Source;
import cafebabe.java.JavaAnalyzer;

import groovy.lang.GroovyClassLoader;
import org.codehaus.groovy.ast.*;
import org.codehaus.groovy.control.*;
import org.codehaus.groovy.control.io.StringReaderSource;
import org.codehaus.groovy.control.messages.*;
import org.codehaus.groovy.syntax.SyntaxException;
import org.codehaus.groovy.tools.javac.JavaStubGenerator;

import java.net.*;
import java.nio.file.*;
import java.util.*;

/** Runs the Groovy compiler front end over project sources. Confined to the analysis thread. */
public final class GroovyAnalyzer {
    /** Outcome of parsing; text has broken lines blanked out (same offsets) when the original didn't parse. */
    public static final class Parsed {
        String text;
        ModuleNode module;
        final List<SyntaxException> errors = new ArrayList<>();
        List<Decl> decls;
        String stub;
        long stamp;
    }

    private final Sources sources;
    private JavaAnalyzer java;
    private final Map<Scope, GroovyClassLoader> loaders = new HashMap<>();
    private final Map<Source, Parsed> parsed = new WeakHashMap<>();
    private final Map<Source, GroovyUnit> cache = new LinkedHashMap<>(16, .75f, true);
    private final Map<Source, Long> cacheStamp = new HashMap<>();
    private final GroovyClassLoader transforms = new GroovyClassLoader(getClass().getClassLoader());

    public GroovyAnalyzer(Sources sources) { this.sources = sources; }

    public void java(JavaAnalyzer j) { java = j; }

    public void reset() {
        loaders.clear();
        parsed.clear();
        cache.clear();
        cacheStamp.clear();
    }

    GroovyClassLoader loader(Scope scope) {
        return loaders.computeIfAbsent(scope, s -> {
            List<URL> urls = new ArrayList<>();
            boolean groovy = false;
            try {
                for (Path p : s.jars()) {
                    urls.add(p.toUri().toURL());
                    groovy |= p.getFileName().toString().matches("groovy(-all)?-\\d.*");
                }
                for (Scope v : s.visible()) urls.add(new URI(Uris.of(v.output()) + "/").toURL());
                // Loose scripts: fall back to the Groovy we ship with.
                if (!groovy) urls.add(groovy.lang.GroovyObject.class.getProtectionDomain().getCodeSource().getLocation());
            } catch (MalformedURLException | URISyntaxException e) {
                throw new IllegalStateException(e);
            }
            return new GroovyClassLoader(new ProjectLoader(urls), config());
        });
    }

    /** Types come from the project's jars, but the checker must share Groovy's own runtime classes with us. */
    private static final class ProjectLoader extends URLClassLoader {
        ProjectLoader(List<URL> urls) { super(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader()); }

        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("groovy.") || name.startsWith("org.codehaus.groovy.") || name.startsWith("org.apache.groovy.")) {
                try {
                    return Class.forName(name, false, GroovyAnalyzer.class.getClassLoader());
                } catch (ClassNotFoundException e) { /* optional Groovy module on the project's classpath */ }
            }
            return super.loadClass(name, resolve);
        }
    }

    private static CompilerConfiguration config() {
        CompilerConfiguration c = new CompilerConfiguration();
        c.setTolerance(Integer.MAX_VALUE);
        c.setDisabledGlobalASTTransformations(Set.of("groovy.grape.GrabAnnotationTransformation", "org.spockframework.compiler.SpockTransform"));
        Map<String, Boolean> o = new HashMap<>(c.getOptimizationOptions());
        o.put("asmResolving", true);
        o.put("classLoaderResolving", false);
        o.put(CompilerConfiguration.GROOVYDOC, true);
        c.setOptimizationOptions(o);
        return c;
    }

    /** Keeps going where the stock collector aborts the compilation. */
    private static final class Collector extends ErrorCollector {
        Collector(CompilerConfiguration c) { super(c); }
        @Override protected void failIfErrors() { }
        List<Message> messages() { return errors == null ? List.of() : errors; }
    }

    private static ModuleNode parse(String name, String text, List<SyntaxException> errors) {
        CompilerConfiguration c = config();
        Collector ec = new Collector(c);
        SourceUnit su = new SourceUnit(name, new StringReaderSource(text, c), c, null, ec);
        ModuleNode m = null;
        try {
            su.parse();
            su.completePhase();
            su.nextPhase();
            su.buildAST();
            m = su.getAST();
        } catch (RuntimeException | StackOverflowError | AssertionError e) {
            if (!(e instanceof CompilationFailedException) && ec.messages().isEmpty()) Log.info("parse " + name + ": " + e);
        }
        for (Message x : ec.messages()) if (x instanceof SyntaxErrorMessage s) errors.add(s.getCause());
        return ec.messages().isEmpty() ? m : null;
    }

    /** Parses, blanking offending lines until something parses. */
    static Parsed parseTolerant(String name, String text) {
        Parsed p = new Parsed();
        p.text = text;
        p.module = parse(name, text, p.errors);
        if (p.module != null) return p;
        Set<Integer> blanked = new HashSet<>();
        for (int attempt = 0; attempt < 12 && p.module == null; attempt++) {
            List<SyntaxException> errs = new ArrayList<>();
            if (attempt > 0) p.module = parse(name, p.text, errs); else errs = p.errors;
            if (p.module != null || errs.isEmpty()) break;
            Text t = new Text(p.text);
            int line = Math.max(0, Math.min(errs.get(0).getStartLine() - 1, t.lineCount() - 1));
            while (line > 0 && (blanked.contains(line) || t.lineText(line).isBlank())) line--;
            if (!blanked.add(line)) break;
            String l = t.lineText(line);
            // Keep braces so that the surrounding structure survives.
            StringBuilder sb = new StringBuilder();
            for (Lexer.Token k : Lexer.lex(l, true)) {
                while (sb.length() < k.start()) sb.append(' ');
                if (k.is("{") || k.is("}")) sb.append(k.text());
            }
            while (sb.length() < l.length()) sb.append(' ');
            p.text = p.text.substring(0, t.lineStart(line)) + sb + p.text.substring(t.lineEnd(line));
        }
        return p;
    }

    /** The text, or a repaired version of it that parses. */
    public static String tolerant(Source s, String text) { return parseTolerant(s.path.toString(), text).text; }

    public Parsed parsed(Source s) {
        Parsed p = parsed.get(s);
        if (p != null && p.stamp == s.stamp) return p;
        Parsed n = parseTolerant(s.path.toString(), s.text.s);
        n.stamp = s.stamp;
        if (n.module == null && p != null) { // keep the last usable structure
            n.module = p.module;
            n.decls = p.decls;
            n.stub = p.stub;
        }
        parsed.put(s, n);
        return n;
    }

    /** Java source with the same API as the Groovy file, for javac. */
    public String stub(Source s) {
        Parsed p = parsed(s);
        if (p.stub == null) {
            StringBuilder sb = new StringBuilder();
            if (p.module != null) {
                try {
                    // Stub generation mutates the tree, so it works on a private copy.
                    ModuleNode m = parseTolerant(s.path.toString(), p.text).module;
                    boolean pkg = false;
                    for (ClassNode c : new ArrayList<>(m.getClasses())) {
                        if (c instanceof InnerClassNode) continue;
                        JavaStubGenerator g = new JavaStubGenerator(null, false, "UTF-8");
                        g.generateClass(c);
                        for (var f : g.getJavaStubCompilationUnitSet()) {
                            String t = f.getCharContent(true).toString();
                            if (pkg) { // several top-level classes share one compilation unit: hoist imports
                                int at = sb.indexOf("\n") + 1;
                                for (String l : t.split("\n")) {
                                    if (l.startsWith("package ")) continue;
                                    if (l.startsWith("import ")) { if (sb.indexOf(l + "\n") < 0) sb.insert(at, l + "\n"); }
                                    else sb.append(l).append('\n');
                                }
                            } else sb.append(t).append('\n');
                        }
                        pkg = true;
                    }
                } catch (Exception | LinkageError | AssertionError | StackOverflowError e) {
                    Log.info("stub for " + s + ": " + e);
                    sb.setLength(0);
                }
            }
            if (sb.isEmpty()) {
                if (!s.pkg().isEmpty()) sb.append("package ").append(s.pkg()).append(";\n");
                for (String n : s.topLevel()) sb.append("public class ").append(Sym.simple(n)).append(" {}\n");
            }
            p.stub = sb.toString();
        }
        return p.stub;
    }

    public List<Decl> decls(Source s) {
        Parsed p = parsed(s);
        if (p.decls == null) p.decls = p.module == null ? List.of() : GroovyDecls.of(p.module, new Text(p.text));
        return p.decls;
    }

    /** Declarations in a Groovy file outside the project. */
    public static List<Decl> decls(String name, String text) {
        Parsed p = parseTolerant(name, text);
        return p.module == null ? List.of() : GroovyDecls.of(p.module, new Text(p.text));
    }

    public GroovyUnit analyze(Source s) {
        GroovyUnit u = cache.get(s);
        if (u != null && Objects.equals(cacheStamp.get(s), sources.stamp)) return u;
        long stamp = sources.stamp;
        Parsed p = parsed(s);
        u = analyze(s, p.module == null ? s.text.s : p.text);
        u.syntaxErrors = p.errors;
        cache.put(s, u);
        cacheStamp.put(s, stamp);
        while (cache.size() > 12) {
            Source eldest = cache.keySet().iterator().next();
            cache.remove(eldest);
            cacheStamp.remove(eldest);
        }
        return u;
    }

    public GroovyUnit analyze(Source s, String text) {
        GroovyUnit u = new GroovyUnit(s, text.equals(s.text.s) ? s.text : new Text(text));
        Scope scope = s.scope;
        CompilerConfiguration c = config();
        GroovyClassLoader loader = loader(scope);
        u.loader = loader;
        CompilationUnit cu = new CompilationUnit(c, null, loader, transforms);
        Collector ec = new Collector(c);
        // The collector is fixed at construction, so swap it before any source is added.
        try {
            var f = ProcessingUnit.class.getDeclaredField("errorCollector");
            f.setAccessible(true);
            f.set(cu, ec);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        Resolver resolver = new Resolver(scope, s);
        cu.setClassNodeResolver(resolver);
        SourceUnit su = new SourceUnit(s.path.toString(), new StringReaderSource(text, c), c, loader, ec);
        cu.addSource(su);
        u.sourceUnit = su;
        u.resolver = resolver;
        u.unit = cu;
        try {
            cu.compile(Phases.SEMANTIC_ANALYSIS);
        } catch (RuntimeException | LinkageError | AssertionError | StackOverflowError e) {
            Log.warn("groovy analysis of " + s, e);
        }
        u.module = su.getAST();
        for (Message m : ec.messages()) if (m instanceof SyntaxErrorMessage x && s.path.toString().equals(x.getCause().getSourceLocator())) u.errors.add(x.getCause());
        if (u.module == null) return u;
        for (ClassNode k : new ArrayList<>(u.module.getClasses())) {
            if (k.getOuterClass() != null) continue;
            Checker ck = new Checker(su, k);
            u.checkers.add(ck);
            try {
                ck.setCompilationUnit(cu);
                ck.initialize();
                ck.visitClass(k);
                ck.performSecondPass();
            } catch (RuntimeException | LinkageError | AssertionError | StackOverflowError e) {
                Log.warn("type inference in " + k.getName(), e);
            }
        }
        return u;
    }

    /** Resolves project sources (either language) ahead of compiled classes. */
    final class Resolver extends ClassNodeResolver {
        private final Scope scope;
        private final Source self;
        private final Map<Source, SourceUnit> units = new HashMap<>();
        private Mirror mirror;

        Resolver(Scope scope, Source self) {
            this.scope = scope;
            this.self = self;
        }

        @Override public LookupResult findClassNode(String name, CompilationUnit cu) {
            Source s = sources.type(scope, name);
            if (s == null) return super.findClassNode(name, cu);
            if (!s.groovy) {
                if (mirror == null) mirror = new Mirror(java.world(scope), this, cu);
                ClassNode n = mirror.find(name);
                return n == null ? null : new LookupResult(null, n);
            }
            ClassNode known = cu.getAST().getClass(name);
            if (known != null) return new LookupResult(null, known);
            if (s == self || units.containsKey(s)) return null;
            Parsed p = parsed(s);
            if (p.module == null) return null;
            // Only answer for types the file declares, otherwise the compiler waits for a class that never comes.
            String simple = s.pkg().isEmpty() ? name : name.substring(s.pkg().length() + 1);
            if (s.outline.types().stream().noneMatch(t -> t.name().equals(simple)) && !simple.equals(s.base())) return null;
            SourceUnit su = new SourceUnit(s.path.toString(), new StringReaderSource(p.text, cu.getConfiguration()), cu.getConfiguration(), cu.getClassLoader(), cu.getErrorCollector());
            units.put(s, su);
            cu.addSource(su);
            return new LookupResult(su, null);
        }

        /** Source lookups depend on compile progress, so negative results must not stick. */
        @Override public void cacheClass(String name, ClassNode res) {
            if (res == NO_CLASS && sources.type(scope, name) != null) return;
            super.cacheClass(name, res);
        }
    }
}
