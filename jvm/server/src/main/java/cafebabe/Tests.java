package cafebabe;

import cafebabe.Decl.Kind;
import cafebabe.Sources.Source;

import com.google.gson.*;

import java.nio.file.*;
import java.util.*;

/** Finds tests and main methods, and pairs classes with their tests. */
public final class Tests {
    private static final Set<String> MARKS = Set.of("Test", "ParameterizedTest", "RepeatedTest", "TestFactory", "TestTemplate", "Property", "Example");

    private static boolean marked(Decl d) { return d.annotations.stream().anyMatch(a -> MARKS.contains(Sym.simple(a))); }

    /** Nested {name, class, kind: class|method, line, children}; empty when the file holds no tests. */
    public static JsonArray of(Engine e, Source s) {
        JsonArray out = new JsonArray();
        if (e.library.contains(s.path)) return out;
        for (Decl d : e.decls(s)) if (d.isType()) { JsonObject o = type(e, s, d); if (o != null) out.add(o); }
        return out;
    }

    private static JsonObject type(Engine e, Source s, Decl t) {
        boolean junit3 = t.supers.stream().anyMatch(x -> Sym.simple(x).equals("TestCase")), all = marked(t); // TestNG allows @Test on the class
        JsonArray kids = new JsonArray();
        for (Decl c : t.children) {
            if (c.isType()) {
                JsonObject o = type(e, s, c);
                if (o != null) kids.add(o);
            } else if (test(c, junit3, all))
                kids.add(J.obj("name", c.name, "class", t.owner, "kind", "method", "line", s.text.line(c.span.start()), "endLine", s.text.line(c.full.end()), "spock", c.kind == Kind.FEATURE, "abstract", t.isAbstract));
        }
        if (kids.isEmpty() && !inherits(e, s, t)) return null;
        return J.obj("name", t.name, "class", t.owner, "kind", "class", "line", s.text.line(t.span.start()), "endLine", s.text.line(t.full.end()), "abstract", t.isAbstract, "children", kids);
    }

    private static boolean test(Decl c, boolean junit3, boolean all) {
        return c.kind == Kind.FEATURE || c.kind == Kind.METHOD && (marked(c) || junit3 && c.name.startsWith("test") && c.params.isEmpty() || all && !c.isPrivate && !c.isStatic);
    }

    /** Whether all tests of a class come from a class above it. */
    private static boolean inherits(Engine e, Source s, Decl t) {
        if (t.kind != Kind.CLASS || t.supers.isEmpty() || s.scope == null || !s.scope.test) return false;
        for (String x : e.unit(s).supertypes().getOrDefault(t.owner, Set.of())) {
            Engine.Found f = x.startsWith("java.") ? null : e.find(s.scope, Sym.type(x));
            if (f != null && f.decl().isType() && f.decl().children.stream().anyMatch(c -> test(c, false, marked(f.decl())))) return true;
        }
        return false;
    }

    /** The classes that run the tests of an abstract class: [{name, class, file, module}]. */
    public static JsonArray runnable(Engine e, Source s, String type) {
        return J.arr(e.subtypes(s.scope, type).stream().filter(f -> f.source() != null && f.source().scope != null && f.source().scope.test && f.decl().kind == Kind.CLASS && !f.decl().isAbstract)
                .sorted(Comparator.comparing(f -> f.decl().owner)).toList(),
            f -> J.obj("name", f.decl().name, "class", f.decl().owner, "file", f.path().toString(), "module", f.source().scope.module.ga()));
    }

    /** Main classes of one file or of the whole project. */
    public static JsonArray mains(Engine e, Source only) {
        JsonArray out = new JsonArray();
        for (Source s : only != null ? List.of(only) : e.sources.all()) {
            if (s.scope == null || e.library.contains(s.path) || Text.find(s.text.s, "main", 0) < 0) continue;
            Decl.walk(e.decls(s), d -> {
                for (Decl c : d.children)
                    if (d.isType() && c.kind == Kind.METHOD && c.name.equals("main") && c.isStatic && c.params.size() <= 1)
                        out.add(J.obj("class", d.owner, "file", s.path.toString(), "line", s.text.line(c.span.start()), "module", s.scope.module.ga(), "test", s.scope.test));
            });
        }
        return out;
    }

    private static final List<String> SUFFIXES = List.of("Specification", "Tests", "Test", "Spec", "IT", "TestCase");

    /** Tests for a class, or the class for a test. */
    public static List<Source> counterpart(Engine e, Source s) {
        String b = s.base();
        Set<String> names = new LinkedHashSet<>();
        boolean test = s.scope != null && s.scope.test;
        if (test) { for (String x : SUFFIXES) if (b.endsWith(x) && b.length() > x.length()) names.add(b.substring(0, b.length() - x.length())); }
        else for (String x : SUFFIXES) names.add(b + x);
        List<Source> out = new ArrayList<>();
        for (Source o : e.sources.all()) if (o.scope != null && o.scope.test != test && names.contains(o.base())) out.add(o);
        out.sort(Comparator.comparing(o -> o.pkg().equals(s.pkg()) ? 0 : 1));
        return out;
    }

    /** Path and content of a new test. framework: spock, junit5, junit4 or null to detect. */
    public static JsonObject create(Engine e, Source s, String type, String framework) {
        Project.Module m = s.scope.module;
        if (framework == null) framework = has(m, "spock-core") ? "spock" : has(m, "junit-jupiter") || has(m, "junit-jupiter-api") ? "junit5" : has(m, "junit") ? "junit4" : "junit5";
        boolean spock = framework.equals("spock");
        String simple = Sym.simple(type), name = simple + (spock ? "Spec" : "Test"), lang = spock ? "groovy" : "java";
        Path root = m.testRoots.stream().filter(r -> r.endsWith(lang)).findFirst().orElse(m.dir.resolve("src/test/" + lang));
        String var = Character.toLowerCase(simple.charAt(0)) + simple.substring(1), pkg = s.pkg().isEmpty() ? "" : "package " + s.pkg() + (spock ? "" : ";") + "\n\n";
        Decl d = Decl.type(e.decls(s), type);
        boolean plain = d != null && !d.isAbstract && (d.kind == Kind.CLASS) && d.children.stream().filter(c -> c.kind == Kind.CTOR).allMatch(c -> c.params.isEmpty());
        StringBuilder sb = new StringBuilder(pkg);
        List<String> methods = d == null ? List.of() : d.children.stream().filter(c -> c.kind == Kind.METHOD && !c.isPrivate && !c.isAbstract && !c.name.equals("main")).map(c -> c.name).distinct().limit(10).toList();
        if (spock) {
            sb.append("import spock.lang.Specification\nimport spock.lang.Subject\n\nclass ").append(name).append(" extends Specification {\n");
            if (plain) sb.append("\n    @Subject\n    def ").append(var).append(" = new ").append(simple).append("()\n");
            for (String x : methods.isEmpty() ? List.of("works") : methods) sb.append("\n    def \"").append(x).append("\"() {\n        expect:\n        false // TODO\n    }\n");
        } else {
            boolean five = framework.equals("junit5");
            sb.append(five ? "import org.junit.jupiter.api.Test;\n\nimport static org.junit.jupiter.api.Assertions.*;\n\n" : "import org.junit.Test;\n\nimport static org.junit.Assert.*;\n\n").append(five ? "" : "public ").append("class ").append(name).append(" {\n");
            if (plain) sb.append("\n    private final ").append(simple).append(" ").append(var).append(" = new ").append(simple).append("();\n");
            for (String x : methods.isEmpty() ? List.of("works") : methods) sb.append("\n    @Test\n    ").append(five ? "" : "public ").append("void ").append(x).append("() {\n        fail(\"TODO\");\n    }\n");
        }
        sb.append("}\n");
        Path f = root.resolve(s.pkg().replace('.', '/')).resolve(name + "." + lang);
        return J.obj("path", f.toString(), "text", spock ? Format.labelled(sb.toString(), "    ", e.settings) : sb.toString(), "exists", Files.exists(f));
    }

    private static boolean has(Project.Module m, String artifact) { return m.deps.stream().anyMatch(d -> d.artifactId().equals(artifact)); }
}
