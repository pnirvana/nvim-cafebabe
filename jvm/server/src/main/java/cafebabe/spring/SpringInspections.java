package cafebabe.spring;

import static cafebabe.Finding.*;

import cafebabe.*;
import cafebabe.Finding.*;
import cafebabe.Lexer.*;
import cafebabe.Sources.Source;
import cafebabe.Text.*;

import java.util.*;
import java.util.regex.*;

/** Mistakes in Spring code that compile and then fail, or do nothing, at run time. */
final class SpringInspections {
    /** Annotations that work through a proxy, and what has to switch them on outside Spring Boot's defaults. */
    private static final Map<String, String> PROXIED = new TreeMap<>(Map.of("Transactional", "", "Async", "EnableAsync", "Cacheable", "EnableCaching", "CacheEvict", "EnableCaching", "CachePut", "EnableCaching", "Retryable", "EnableRetry|EnableResilientMethods", "Scheduled", "EnableScheduling"));
    /** Injectable without being beans, or registered by code that cannot be read from here. */
    private static final Pattern RESOLVABLE = Pattern.compile("org\\.springframework\\.(beans|context|core|web\\.context|test|boot\\.test|data|security|cloud|kafka|jms|amqp|integration|batch|ws|mock)\\..*|(jakarta|javax)\\..*|org\\.(spockframework|mockito|junit|hibernate)\\..*|java\\.(?!time\\.Clock$).*|org\\.slf4j\\..*|io\\.micrometer\\..*");

    private static final Pattern APPLICATION = Pattern.compile("@([\\w.]+\\.)?SpringBootApplication\\b");

    private final Engine engine;
    private final Names names;
    private final Spring spring;

    SpringInspections(Engine e, Names n, Spring s) { engine = e; names = n; spring = s; }

    void inspect(Source s, List<Finding> out) {
        boolean boot = engine.sources.all().stream().anyMatch(x -> x.scope != null && !x.scope.test && APPLICATION.matcher(x.text.s).find());
        Decl.walk(engine.decls(s), d -> {
            if (!d.isType()) return;
            for (Decl m : d.children) if (m.isMethod()) method(s, d, m, boot, out);
            selfCalls(s, d, out);
            for (Decl f : d.children) {
                value(s, d, f, Names.annotation(s, f, "Value"), out);
                if (f.isMethod()) for (Spring.Param p : Spring.params(s, f)) value(s, d, f, p.annotations().stream().filter(a -> a.name().equals("Value")).findFirst().orElse(null), out);
                if (!s.scope.test && f.isVariable() && f.annotations.contains("Autowired")) out.add(new Finding(f.span, "SpringJavaAutowiredFieldsWarningInspection", HINT, "Field injection is not recommended; a constructor makes the dependency visible and testable"));
            }
            if (!s.scope.test) { misplaced(s, d, out); if (boot) unscanned(s, d, out); }
        });
        if (s.scope.test) return;
        mappings(s, out);
        cycles(s, out);
        pointcuts(s, out);
        if (boot) foreign(s, out);
    }

    /** Offsets of a modifier in front of a method, with the space after it. */
    private static Span modifier(Source s, Decl m, String w) {
        List<Anno> as = Names.annotations(s, m);
        for (Token t : Anno.tokens(s.text.s, m.full.start(), m.span.start(), s.groovy)) if (t.is(w) && as.stream().noneMatch(a -> a.start() <= t.start() && t.end() <= a.end())) {
            int e = t.end();
            while (e < m.span.start() && s.text.s.charAt(e) == ' ') e++;
            return new Span(t.start(), e);
        }
        return null;
    }

    private void method(Source s, Decl d, Decl m, boolean boot, List<Finding> out) {
        for (String a : PROXIED.keySet()) if (m.annotations.contains(a) && d.kind != Decl.Kind.INTERFACE) {
            for (String w : a.equals("Scheduled") ? new String[0] : new String[] {"private", "final", "static"}) {
                Span at = modifier(s, m, w);
                if (at != null) out.add(new Finding(m.span, "SpringProxiedMethod", WARNING, "@" + a + " has no effect on a " + w + " method", new Fix("Remove '" + w + "'", new Edit(at.start(), at.end(), ""))));
            }
            String on = PROXIED.get(a);
            if (boot && !on.isEmpty() && !s.scope.test && engine.sources.all().stream().noneMatch(x -> Pattern.compile("@(\\w+\\.)*(" + on + ")\\b").matcher(x.text.s).find()) && !spring.registersByHand())
                out.add(new Finding(m.span, "SpringMissingEnable", WARNING, "@" + a + " has no effect without @" + on.replaceAll("\\|.*", "") + " on a configuration class"));
        }
        if (m.annotations.contains("Bean") && d.annotations.contains("Configuration")) {
            Anno c = Names.annotation(s, d, "Configuration");
            boolean proxy = c == null || !c.args().containsKey("proxyBeanMethods");
            for (String w : proxy ? new String[] {"private", "final"} : new String[0]) {
                Span at = modifier(s, m, w);
                if (at != null) out.add(new Finding(m.span, "SpringProxiedMethod", ERROR, "A @Bean method must not be " + w + ": the application will not start", new Fix("Remove '" + w + "'", new Edit(at.start(), at.end(), ""))));
            }
        }
        Anno c = Names.annotation(s, m, "Scheduled");
        if (c == null) return;
        if (!m.params.isEmpty()) out.add(new Finding(m.span, "SpringScheduledMethod", ERROR, "A @Scheduled method must not have parameters"));
        if (c.args().keySet().stream().noneMatch(k -> k.startsWith("cron") || k.startsWith("fixed") || k.startsWith("initialDelay"))) out.add(new Finding(new Span(c.start(), c.end()), "SpringScheduledMethod", ERROR, "@Scheduled needs 'cron', 'fixedDelay' or 'fixedRate'"));
        String cron = names.string(s, d.owner, c.args().get("cron"));
        if (cron != null && !cron.matches(".*[$…#@].*") && !cron.equals("-") && cron.trim().split("\\s+").length != 6) {
            int n = cron.trim().split("\\s+").length;
            Token t = c.args().get("cron").get(0);
            out.add(new Finding(new Span(t.start(), t.end()), "SpringScheduledMethod", ERROR, "Spring's cron expressions have 6 fields, starting with seconds, not " + n,
                    n == 5 && t.type() == T.STRING ? new Fix[] {new Fix("Start at second 0", new Edit(t.start() + 1, t.start() + 1, "0 "))} : new Fix[0]));
        }
    }

    /** Calls within a class go past the proxy that implements the annotation. */
    private void selfCalls(Source s, Decl d, List<Finding> out) {
        Map<String, String> by = new HashMap<>();
        for (Decl m : d.children) if (m.kind == Decl.Kind.METHOD && !m.isPrivate) for (String a : PROXIED.keySet()) if (!a.equals("Scheduled") && m.annotations.contains(a) && d.children.stream().filter(x -> x.isMethod() && x.name.equals(m.name)).count() == 1) by.put(m.name, a);
        if (by.isEmpty()) return;
        for (Decl m : d.children) {
            if (!m.isMethod()) continue;
            List<Token> ts = Anno.tokens(s.text.s, m.span.end(), Math.max(m.span.end(), m.full.end()), s.groovy);
            for (int i = 1; i + 1 < ts.size(); i++) {
                String a = ts.get(i).type() == T.IDENT && ts.get(i + 1).is("(") ? by.get(ts.get(i).text()) : null;
                boolean own = !ts.get(i - 1).is(".") && !ts.get(i - 1).is("?.") && !ts.get(i - 1).is("new") || i > 1 && ts.get(i - 1).is(".") && ts.get(i - 2).is("this") && (i < 3 || !ts.get(i - 3).is("."));
                // Inside the same kind of annotation the caller's transaction or thread is usually what is wanted.
                if (a == null || !own || m.annotations.contains(a) || a.equals("Transactional") && d.annotations.contains(a)) continue;
                out.add(new Finding(new Span(ts.get(i).start(), ts.get(i).end()), "SpringTransactionalMethodCallsInspection", WARNING, "@" + a + " has no effect here: a call within the class does not go through Spring's proxy"));
            }
        }
    }

    private void value(Source s, Decl d, Decl f, Anno a, List<Finding> out) {
        if (a == null || a.args().get("value") == null || a.args().get("value").size() != 1) return;
        Token t = a.args().get("value").get(0);
        if (t.type() != T.STRING || !Anno.unquote(t.text()).matches("[a-z][\\w-]*(\\.[a-z][\\w-]*)+")) return;
        String k = Anno.unquote(t.text());
        boolean known = spring.settings.metadata(s.scope).find(k) != null || spring.settings.files(s.scope).stream().anyMatch(c -> c.entries.stream().anyMatch(e -> Config.canon(e.key()).equals(Config.canon(k))));
        out.add(new Finding(new Span(t.start(), t.end()), "SpringValueWithoutPlaceholder", known ? WARNING : INFO, "This injects the text itself; a property needs ${...}", new Fix("Change to ${" + k + "}", new Edit(t.start() + 1, t.end() - 1, (s.groovy && t.text().startsWith("\"") ? "\\" : "") + "${" + k + "}"))));
    }

    // ---- beans

    private void misplaced(Source s, Decl d, List<Finding> out) {
        if (d.isAbstract || d.kind != Decl.Kind.CLASS || d.annotations.contains("Configurable") || d.annotations.contains("Aspect")) return;
        List<Decl> at = d.children.stream().filter(c -> c.annotations.contains("Autowired") && c.kind != Decl.Kind.CTOR).toList();
        if (at.isEmpty() || spring.all().stream().anyMatch(b -> b.type() != null && spring.supers(b.type()).contains(d.owner))) return;
        for (Source x : engine.sources.mentioning(null, List.of(d.name))) // somebody else may create or register it
            if (x != s && !x.scope.test || Pattern.compile("new\\s+" + d.name + "\\b").matcher(x.text.s).find()) return;
        out.add(new Finding(at.get(0).span, "SpringJavaAutowiredMembersInspection", WARNING, "'" + d.name + "' is not a bean, so nothing is injected"));
    }

    private void unscanned(Source s, Decl d, List<Finding> out) {
        if (spring.all().stream().noneMatch(b -> b.decl() == d) || d.annotations.contains("SpringBootApplication") || d.annotations.contains("AutoConfiguration") || d.annotations.contains("FeignClient") || d.kind == Decl.Kind.INTERFACE || d.owner.contains("$")) return;
        List<Source> apps = engine.sources.all().stream().filter(x -> x.scope != null && !x.scope.test && APPLICATION.matcher(x.text.s).find() && x.scope.visible().contains(s.scope)).toList();
        if (apps.isEmpty()) return;
        for (Source a : apps) if (s.pkg().equals(a.pkg()) || s.pkg().startsWith(a.pkg() + ".") || a.pkg().isEmpty()) return;
        for (Source x : engine.sources.all()) if (x.scope != null && !x.scope.test && Pattern.compile("@(ComponentScan|Import|ImportAutoConfiguration|EntityScan|ConfigurationPropertiesScan|EnableConfigurationProperties)\\b|scanBasePackage|SpringApplicationBuilder").matcher(x.text.s).find()) return;
        out.add(new Finding(d.span, "SpringComponentScan", WARNING, "Not found by the component scan: the package is not below '" + apps.get(0).pkg() + "'"));
    }

    private void foreign(Source s, List<Finding> out) {
        for (Spring.Injection i : spring.foreign()) {
            if (i.source() != s || i.lenient() || RESOLVABLE.matcher(i.type()).matches()) continue;
            String t = Sym.simple(i.type());
            if (!spring.providers(i).isEmpty() || spring.all().stream().anyMatch(b -> b.shown() != null && Sym.simple(Names.raw(b.shown())).equals(t))) continue;
            Libraries.Index l = spring.libraries(s.scope);
            // Without auto-configuration on the class path there is nothing to compare with.
            if (l.beans().size() < 20 || l.beans().stream().anyMatch(b -> spring.assignable(s.scope, b.type(), i.type()) || spring.assignable(s.scope, i.type(), b.type()) && !b.type().startsWith("java."))) continue;
            if (spring.registersByHand()) continue;
            // Beans declared with a project subtype or registered through a component scan of the library.
            String pkg = i.type().substring(0, i.type().lastIndexOf('.'));
            if (engine.sources.all().stream().anyMatch(x -> x.text.s.contains("ComponentScan") && x.text.s.contains(pkg.substring(0, Math.max(pkg.lastIndexOf('.'), 0))))) continue;
            out.add(new Finding(i.span(), "SpringJavaInjectionPointsAutowiringInspection", WARNING, "No bean of type " + t + " found, neither in the project nor in the libraries' configurations"));
        }
    }

    private void cycles(Source s, List<Finding> out) {
        for (Spring.Injection i : spring.injections()) {
            if (i.source() != s || !i.constructor() || i.lenient()) continue;
            List<String> path = new ArrayList<>(List.of(i.owner()));
            if (leads(i, i.owner(), path, new HashSet<>())) {
                StringJoiner j = new StringJoiner(" → ");
                for (String x : path) j.add(Sym.simple(x));
                out.add(new Finding(i.span(), "SpringCircularDependency", ERROR, "Circular dependency, the application will not start: " + j));
            }
        }
    }

    private boolean leads(Spring.Injection i, String to, List<String> path, Set<String> seen) {
        List<Spring.Bean> l = spring.select(i, spring.candidates(i));
        if (l.size() != 1 || l.get(0).type() == null || l.get(0).decl() == null || !l.get(0).decl().isType()) return false;
        String t = l.get(0).type();
        path.add(t);
        if (t.equals(to)) return true;
        if (seen.add(t)) for (Spring.Injection n : spring.injections()) if (n.owner().equals(t) && n.constructor() && !n.lenient() && leads(n, to, path, seen)) return true;
        path.remove(path.size() - 1);
        return false;
    }

    // ---- web and aspects

    private void mappings(Source s, List<Finding> out) {
        Set<Span> done = new HashSet<>();
        for (Spring.Endpoint e : spring.routes()) {
            if (e.source() != s || e.at() != null || !plain(e)) continue;
            for (Spring.Endpoint o : spring.routes()) {
                if (o == e || o.decl() == e.decl() || o.source().scope != s.scope || o.at() != null || !plain(o) || e.path().contains("…") || !e.path().replaceAll("\\{[^}]*}", "{}").equals(o.path().replaceAll("\\{[^}]*}", "{}"))) continue;
                Set<String> both = new HashSet<>(Arrays.asList(e.method().split("\\|")));
                both.retainAll(Arrays.asList(o.method().split("\\|")));
                if (!both.isEmpty() && done.add(e.decl().span)) out.add(new Finding(e.decl().span, "SpringDuplicateMapping", ERROR, e.method() + " " + e.path() + " is also mapped by " + Sym.simple(o.decl().owner) + "." + o.decl().name + "(); the application will not start"));
            }
        }
    }

    /** Mapped by method and path alone, in a controller class. */
    private boolean plain(Spring.Endpoint e) {
        Decl t = names.decl(e.decl().owner);
        if (t == null || t.kind != Decl.Kind.CLASS || t.isAbstract || t.annotations.stream().anyMatch(a -> a.startsWith("Conditional") || a.equals("Profile")) || !t.annotations.stream().anyMatch(a -> a.matches("(Rest)?Controller"))) return false;
        List<Anno> as = new ArrayList<>(Names.annotations(e.source(), e.decl()));
        as.addAll(Names.annotations(e.source(), t));
        return as.stream().noneMatch(a -> a.name().endsWith("Mapping") && a.args().keySet().stream().anyMatch(k -> k.matches("params|headers|consumes|produces|version")));
    }

    private void pointcuts(Source s, List<Finding> out) {
        List<Pointcuts.Target> ts = null;
        for (Pointcuts.Advice a : spring.advices()) {
            if (a.source() != s || a.expression().isBlank() || a.expression().contains("…")) continue;
            if (ts == null) ts = spring.targets();
            String[] bad = {null};
            Span at = new Span(a.anno().start(), a.anno().end());
            boolean hit = false;
            for (Pointcuts.Target t : ts) { hit |= spring.pointcuts().matches(a, t, false, bad); if (bad[0] != null) break; }
            if (bad[0] != null) out.add(new Finding(at, "SpringAopErrorsInspection", ERROR, bad[0]));
            else if (!hit && !ts.isEmpty() && !a.method().annotations.contains("Pointcut")) {
                Set<String> own = engine.sources.packageNames(s.scope), all = engine.packages(s);
                boolean library = Pointcuts.packages(a.expression()).stream().anyMatch(p -> own.stream().noneMatch(o -> o.equals(p) || o.startsWith(p + ".") || p.startsWith(o + ".")) && all.stream().anyMatch(o -> o.equals(p) || o.startsWith(p + ".")));
                if (!library) out.add(new Finding(at, "SpringAopPointcutExpressionInspection", WARNING, "This pointcut matches no method of the project's beans"));
            }
        }
    }
}
