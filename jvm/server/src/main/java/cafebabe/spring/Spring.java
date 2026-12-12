package cafebabe.spring;

import cafebabe.*;
import cafebabe.Lexer.*;
import cafebabe.Project.Scope;
import cafebabe.Sources.Source;
import cafebabe.Text.*;

import com.google.gson.*;

import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;
import java.util.regex.*;

/** Beans, injection points and HTTP endpoints, read from annotations in the project's sources. */
public final class Spring {
    /** type is null when it is not a project class. */
    public record Bean(String name, String type, String shown, Source source, Decl decl, boolean primary, boolean conditional, Loc at) {
        Bean(String name, String type, String shown, Source source, Decl decl, boolean primary, boolean conditional) { this(name, type, shown, source, decl, primary, conditional, new Loc(source.path, source.text, decl.span)); }
        Loc loc() { return at; }
    }
    public record Injection(Source source, String type, String name, String qualifier, Span span, boolean lenient, String owner, boolean constructor) { }
    /** at: the route inside a router function; null for annotated methods. */
    public record Endpoint(String method, String path, Source source, Decl decl, Span at) {
        Loc loc() { return new Loc(source.path, source.text, at != null ? at : decl.span); }
        String title() { return method + " " + path; }
    }

    private static final Set<String> STEREOTYPES = Set.of("Component", "Service", "Repository", "Controller", "RestController", "Configuration", "SpringBootApplication", "ControllerAdvice",
            "RestControllerAdvice", "ConfigurationProperties", "FeignClient", "Mapper", "Endpoint", "WebEndpoint", "RestControllerEndpoint", "ControllerEndpoint", "Named", "Aspect", "AutoConfiguration", "TestConfiguration");
    private static final Map<String, String> MAPPINGS = Map.ofEntries(Map.entry("RequestMapping", ""), Map.entry("GetMapping", "GET"), Map.entry("PostMapping", "POST"), Map.entry("PutMapping", "PUT"),
            Map.entry("DeleteMapping", "DELETE"), Map.entry("PatchMapping", "PATCH"), Map.entry("HttpExchange", ""), Map.entry("GetExchange", "GET"), Map.entry("PostExchange", "POST"),
            Map.entry("PutExchange", "PUT"), Map.entry("DeleteExchange", "DELETE"), Map.entry("PatchExchange", "PATCH"));

    private final Engine engine;
    private final Names names;
    public final Settings settings;
    private final Repositories repositories;
    private final Pointcuts pointcuts;
    private final Spel spel;
    private final SpringInspections inspections;

    private long stamp = -1;
    private List<Bean> beans;
    private List<Injection> injections;
    /** Injection points for library types. */
    private List<Injection> foreign;
    private List<Pointcuts.Advice> advices;
    private List<Endpoint> endpoints;
    private Map<String, Set<String>> supers;

    public Spring(Engine e, Function<Path, Text> open) {
        engine = e;
        names = new Names(e);
        settings = new Settings(e, names, open);
        repositories = new Repositories(e, names);
        pointcuts = new Pointcuts(e, names);
        spel = new Spel(e, names, this);
        inspections = new SpringInspections(e, names, this);
    }

    public Settings.File file(Path p, Text t) { return settings.file(p, t); }

    // ---- index

    static boolean relevant(Source s) { return s.text.s.contains("org.springframework") || s.text.s.contains("jakarta.inject") || s.text.s.contains("javax.inject"); }

    void index() {
        if (stamp == engine.sources.stamp) return;
        beans = new ArrayList<>();
        injections = new ArrayList<>();
        foreign = new ArrayList<>();
        advices = new ArrayList<>();
        endpoints = new ArrayList<>();
        supers = new HashMap<>();
        Map<String, Boolean> custom = new HashMap<>();
        boolean any = false;
        List<Source> all = engine.sources.all();
        for (Source s : all) any |= s.scope != null && relevant(s);
        if (any) engine.parse(all);
        if (any) for (Source s : all) {
            if (s.scope == null || engine.library.contains(s.path)) continue;
            Decl.walk(engine.decls(s), d -> { if (d.isType()) type(s, d, custom); });
            advices.addAll(pointcuts.advices(s));
            routes(s);
        }
        if (any) xml();
        stamp = engine.sources.stamp;
    }

    private void type(Source s, Decl d, Map<String, Boolean> custom) {
        if (d.kind == Decl.Kind.ANNOTATION) return;
        String stereo = null;
        for (String a : d.annotations) if (stereotype(s, d.owner, a, custom)) stereo = a;
        boolean repository = d.kind == Decl.Kind.INTERFACE && s.text.s.contains("org.springframework.data") && !d.annotations.contains("NoRepositoryBean") && d.supers.stream().anyMatch(x -> Names.raw(x).endsWith("Repository"));
        if (repository || stereo != null && !d.isAbstract) {
            Anno a = stereo == null ? null : Names.annotation(s, d, stereo);
            String n = a == null || stereo.equals("ConfigurationProperties") ? null : names.string(s, d.owner, a.args().get("value"));
            beans.add(new Bean(n == null || n.isEmpty() ? decapitalize(d.name) : n, d.owner, d.owner, s, d, d.annotations.contains("Primary"), conditional(d)));
        }
        for (Decl m : d.children) {
            if (m.annotations.contains("Bean") && m.isMethod()) {
                Anno a = Names.annotation(s, m, "Bean");
                String n = a == null ? null : names.string(s, d.owner, a.args().getOrDefault("name", a.args().get("value"))), shown = Settings.returned(m);
                beans.add(new Bean(n == null ? m.name : n, names.project(s, d.owner, shown), shown, s, m, m.annotations.contains("Primary"), conditional(m) || conditional(d)));
                parameters(s, m, injections);
            }
            for (String x : m.annotations) if (m.isMethod() && MAPPINGS.containsKey(x)) endpoints(s, d, m, x);
        }
        injected(s, d, stereo != null);
    }

    private static boolean conditional(Decl d) { return d.annotations.stream().anyMatch(a -> a.startsWith("Conditional") || a.equals("Profile") || a.equals("Fallback")); }

    static String decapitalize(String n) { return n.length() > 1 && Character.isUpperCase(n.charAt(1)) ? n : Character.toLowerCase(n.charAt(0)) + n.substring(1); }

    /** True for Spring's own annotations and for project annotations that carry one. */
    private boolean stereotype(Source s, String owner, String a, Map<String, Boolean> seen) {
        if (STEREOTYPES.contains(a)) return true;
        String t = names.project(s, owner, a);
        if (t == null) return false;
        Boolean known = seen.putIfAbsent(t, false);
        if (known != null) return known;
        Source x = engine.sources.type(null, t);
        Decl d = names.decl(t);
        boolean r = false;
        if (d != null) for (String b : d.annotations) r |= stereotype(x, t, b, seen);
        seen.put(t, r);
        return r;
    }

    private void injected(Source s, Decl d, boolean bean) {
        List<Decl> ctors = d.children.stream().filter(c -> c.kind == Decl.Kind.CTOR).toList();
        for (Decl c : d.children) {
            boolean marked = c.annotations.contains("Autowired") || c.annotations.contains("Inject");
            if (marked && c.isMethod() || bean && c.kind == Decl.Kind.CTOR && ctors.size() == 1 && !d.annotations.contains("ConfigurationProperties")) parameters(s, c, injections);
            else if (marked && c.isVariable()) {
                Anno q = Names.annotation(s, c, "Qualifier"), a = Names.annotation(s, c, "Autowired");
                boolean optional = a != null && a.args().containsKey("required") || c.annotations.contains("Lazy");
                add(s, d.owner, c.detail, c.name, q == null ? null : names.string(s, d.owner, q.args().get("value")), c.span, optional, injections);
            }
        }
        if (!bean || !ctors.isEmpty()) return;
        boolean all = d.annotations.contains("AllArgsConstructor"), required = d.annotations.contains("RequiredArgsConstructor") || d.annotations.contains("Data");
        if (d.kind == Decl.Kind.RECORD || d.annotations.contains("ConfigurationProperties") || !all && !required) return;
        for (Decl f : d.children) {
            if (!f.isVariable() || f.isStatic) continue;
            boolean fin = false;
            List<Anno> as = Names.annotations(s, f);
            for (Token t : Anno.tokens(s.text.s, f.full.start(), f.span.start(), s.groovy)) fin |= t.is("final") && as.stream().noneMatch(a -> a.start() <= t.start() && t.end() <= a.end());
            boolean set = !Names.initializer(s, f).isEmpty();
            if (fin && set || !all && !fin && (set || !f.annotations.contains("NonNull"))) continue;
            Anno q = Names.annotation(s, f, "Qualifier");
            add(s, d.owner, f.detail, f.name, q == null ? null : names.string(s, d.owner, q.args().get("value")), f.span, f.annotations.contains("Value"), injections);
        }
    }

    record Param(String type, String name, Span span, List<Anno> annotations) {
        Anno annotation(String n) { for (Anno a : annotations) if (a.name().equals(n)) return a; return null; }
    }

    static List<Param> params(Source s, Decl m) {
        List<Token> ts = Anno.tokens(s.text.s, m.span.end(), Math.max(m.span.end(), m.full.end()), s.groovy);
        while (!ts.isEmpty() && !ts.get(0).is("(")) ts = ts.subList(1, ts.size());
        List<Param> out = new ArrayList<>();
        if (ts.isEmpty()) return out;
        for (List<Token> p : Anno.split(ts.subList(1, Math.max(1, Anno.close(ts, 0))))) {
            List<Anno> as = Anno.parse(s.text.s, p.get(0).start(), p.get(p.size() - 1).end(), s.groovy);
            List<Token> rest = new ArrayList<>();
            for (Token t : p) {
                if (t.is("=")) break;
                if (!t.is("final") && as.stream().noneMatch(a -> a.start() <= t.start() && t.end() <= a.end())) rest.add(t);
            }
            if (rest.size() < 2) continue;
            Token n = rest.get(rest.size() - 1);
            out.add(new Param(s.text.s.substring(rest.get(0).start(), rest.get(rest.size() - 2).end()), n.text(), new Span(n.start(), n.end()), as));
        }
        return out;
    }

    private void parameters(Source s, Decl m, List<Injection> out) {
        for (Param p : params(s, m)) {
            Anno q = p.annotation("Qualifier");
            boolean skip = p.annotation("Value") != null || p.annotation("Autowired") != null || p.annotations.stream().anyMatch(a -> a.name().matches("Nullable|Lazy|Argument|Param"));
            add(s, m.owner, p.type, p.name, q == null ? null : names.string(s, m.owner, q.args().get("value")), p.span, skip, out);
        }
    }

    private static final Pattern WRAPPER = Pattern.compile("(?:[\\w.]+\\.)?(Optional|ObjectProvider|Provider|ObjectFactory|List|Set|Collection|Iterable|Stream|Map)\\s*<(.*)>");

    private void add(Source s, String owner, String type, String name, String qualifier, Span span, boolean lenient, List<Injection> out) {
        Matcher w = WRAPPER.matcher(type.trim());
        if (w.matches()) {
            lenient = true;
            type = w.group(1).equals("Map") && w.group(2).contains(",") ? w.group(2).substring(w.group(2).indexOf(',') + 1).trim() : w.group(2);
        }
        String t = names.project(s, owner, type);
        // Beans told apart by their type arguments are beyond this check.
        boolean loose = lenient || type.contains("<") || type.contains("[");
        Decl in = Decl.type(engine.decls(s), owner);
        // A constructor, or a field that Lombok passes through one.
        boolean ctor = in != null && in.children.stream().anyMatch(c -> c.full.has(span.start()) && (c.kind == Decl.Kind.CTOR || c.isVariable() && !c.annotations.contains("Autowired") && !c.annotations.contains("Inject")));
        if (t != null) out.add(new Injection(s, t, name, qualifier, span, loose, owner, ctor));
        else if ((t = names.library(s, type)) != null) foreign.add(new Injection(s, t, name, qualifier, span, loose, owner, ctor));
    }

    /** The type and its supertypes, as far as they are project classes. */
    Set<String> supers(String type) {
        Set<String> known = supers.get(type);
        if (known != null) return known;
        Set<String> out = new LinkedHashSet<>(List.of(type));
        supers.put(type, out);
        Source s = engine.sources.type(null, type);
        Decl d = names.decl(type);
        if (d != null) for (String x : d.supers) { String t = names.project(s, type, x); if (t != null) out.addAll(supers(t)); }
        return out;
    }

    List<Bean> candidates(Injection i) {
        List<Bean> out = new ArrayList<>();
        for (Bean b : beans) if (b.type != null && supers(b.type).contains(i.type)) out.add(b);
        return out;
    }

    /** The beans Spring would choose from after qualifiers, @Primary and names. */
    List<Bean> select(Injection i, List<Bean> from) {
        if (i.qualifier != null) return from.stream().filter(b -> b.name.equals(i.qualifier) || qualified(b, i.qualifier)).toList();
        if (from.size() < 2 || i.lenient) return from;
        List<Bean> p = from.stream().filter(Bean::primary).toList();
        if (p.isEmpty()) p = from.stream().filter(b -> b.name.equals(i.name)).toList();
        return p.isEmpty() ? from : p;
    }

    private boolean qualified(Bean b, String q) {
        Anno a = b.source == null ? null : Names.annotation(b.source, b.decl, "Qualifier");
        return a != null && q.equals(names.string(b.source, b.decl.owner, a.args().get("value")));
    }

    // ---- endpoints

    private List<String> paths(Source s, String owner, Anno a) {
        if (a == null) return List.of("");
        for (String k : new String[] {"path", "value", "url"}) if (a.args().containsKey(k)) {
            List<String> l = names.strings(s, owner, a.args().get(k));
            if (!l.isEmpty()) return l;
        }
        return List.of("");
    }

    private void endpoints(Source s, Decl type, Decl m, String mapping) {
        Anno a = Names.annotation(s, m, mapping), c = null;
        for (String n : new String[] {"RequestMapping", "HttpExchange", "FeignClient"}) if (c == null) c = Names.annotation(s, type, n);
        if (a == null) return;
        List<String> bases = c != null && c.name().equals("FeignClient") ? names.strings(s, type.owner, c.args().get("path")) : paths(s, type.owner, c);
        String verb = MAPPINGS.get(mapping);
        if (verb.isEmpty() && a.args().containsKey("method")) {
            StringJoiner j = new StringJoiner("|");
            for (Token t : a.args().get("method")) if (t.type() == T.IDENT && t.text().matches("GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS|TRACE")) j.add(t.text());
            verb = j.toString();
        }
        for (String b : bases.isEmpty() ? List.of("") : bases) for (String p : paths(s, type.owner, a)) {
            String full = ("/" + b + "/" + p).replaceAll("/+", "/");
            endpoints.add(new Endpoint(verb.isEmpty() ? "ANY" : verb, full.length() > 1 && full.endsWith("/") ? full.substring(0, full.length() - 1) : full, s, m, null));
        }
    }

    private static final Pattern URL = Pattern.compile("(?:https?://[^/]*|\\$\\{?[\\w.]+}?)?(/[^\\s]*)");

    /** Endpoints a URL in a string literal leads to, most specific first. */
    private List<Endpoint> called(Source s, int offset) {
        List<Token> ts = Anno.tokens(s.text.s, 0, s.text.s.length(), s.groovy);
        for (int i = 0; i < ts.size(); i++) {
            Token t = ts.get(i);
            if (t.type() != T.STRING || offset <= t.start() || offset >= t.end()) continue;
            Matcher m = URL.matcher(Anno.unquote(t.text()) + (i + 1 < ts.size() && ts.get(i + 1).is("+") ? "…" : ""));
            if (!m.matches()) return List.of();
            index();
            if (endpoints.stream().anyMatch(e -> e.source == s && e.decl.full.has(offset))) return List.of();
            String verb = null;
            for (int k = i - 1; k >= Math.max(0, i - 8) && verb == null; k--) {
                if (ts.get(k).is(";") || ts.get(k).is("{")) break;
                Matcher v = Pattern.compile("(get|post|put|delete|patch)(For\\w+|Exchange)?", Pattern.CASE_INSENSITIVE).matcher(ts.get(k).text());
                if (ts.get(k).type() == T.IDENT && v.matches()) verb = v.group(1).toUpperCase(Locale.ROOT);
            }
            String[] url = m.group(1).replaceAll("[?#].*", "").split("/");
            TreeMap<Integer, List<Endpoint>> by = new TreeMap<>(Comparator.reverseOrder());
            for (Endpoint e : endpoints) {
                int n = match(e.path.split("/"), url);
                if (n >= 0) by.computeIfAbsent(n, x -> new ArrayList<>()).add(e);
            }
            if (by.isEmpty()) return List.of();
            String v = verb;
            for (List<Endpoint> l : by.values()) { List<Endpoint> x = l.stream().filter(e -> v == null || e.method.equals("ANY") || Arrays.asList(e.method.split("\\|")).contains(v)).toList(); if (!x.isEmpty()) return x; }
            return by.firstEntry().getValue();
        }
        return List.of();
    }

    /** Number of segments that agree literally, or -1. */
    private static int match(String[] template, String[] url) {
        int n = 0;
        for (int i = 0; i < Math.max(template.length, url.length); i++) {
            if (i < template.length && (template[i].equals("**") || template[i].startsWith("{*"))) return n;
            if (i >= template.length || i >= url.length) return -1;
            boolean free = template[i].contains("{") || template[i].contains("*") || template[i].contains("…");
            if (template[i].equals(url[i])) n++;
            else if (!free && !url[i].matches(".*[$…{].*")) return -1;
        }
        return n;
    }

    // ---- features in source files

    private static Settings.Placeholder placeholder(Source s, int offset) {
        Settings.Placeholder p = Settings.placeholder(s.text, offset);
        if (p == null) return null;
        for (Token t : Lexer.lex(s.text.s, s.groovy)) if (t.start() < offset && offset <= t.end())
            // In Groovy, double quotes interpolate, unless the dollar is escaped.
            return t.type() == T.STRING && (!s.groovy || t.text().startsWith("'") || s.text.s.charAt(p.span().start() - 3) == '\\') ? p : null;
        return null;
    }

    private static String property(Source s, int offset) {
        int l = s.text.line(offset), b = s.text.lineStart(l);
        Matcher m = Pattern.compile("\\bget(?:Required)?Property\\s*\\(\\s*[\"']([\\w.-]+)[\"']").matcher(s.text.lineText(l));
        while (m.find()) if (b + m.start(1) <= offset && offset <= b + m.end(1)) return m.group(1);
        return null;
    }

    public JsonObject complete(Source s, int offset) {
        Settings.Placeholder p = placeholder(s, offset);
        if (p != null) return J.obj("isIncomplete", true, "items", settings.placeholders(s.scope, s.text, p, offset));
        if (relevant(s)) index();
        Items it = relevant(s) ? spel.complete(s, offset) : null;
        return it == null ? null : J.obj("isIncomplete", false, "items", it.list);
    }

    /** Null when the position has nothing to do with Spring. */
    public List<Loc> definition(Source s, int offset) {
        Settings.Placeholder p = placeholder(s, offset);
        String key = p != null ? p.key() : property(s, offset);
        if (key != null) return settings.definition(s.scope, key);
        if (relevant(s)) {
            index();
            List<Loc> l = spel.definition(s, offset);
            if (l == null) l = repositories.definition(s, offset);
            if (l != null) return l;
        }
        List<Endpoint> es = called(s, offset);
        return es.isEmpty() ? null : es.stream().map(Endpoint::loc).toList();
    }

    public JsonObject hover(Source s, int offset) {
        Settings.Placeholder p = placeholder(s, offset);
        String key = p != null ? p.key() : property(s, offset);
        StringBuilder sb = new StringBuilder(key == null ? "" : settings.describe(s.scope, key));
        if (key == null) for (Endpoint e : called(s, offset)) sb.append("`").append(e.title()).append("` ").append(Sym.simple(e.decl.owner)).append("#").append(e.decl.name).append("  \n");
        return sb.isEmpty() ? null : J.obj("contents", J.obj("kind", "markdown", "value", sb.toString()));
    }

    /** Beans for the injection point under the cursor, or null. */
    public List<Loc> implementation(Source s, int offset) {
        index();
        for (Injection i : injections) if (i.source == s && i.span.has(offset)) {
            List<Bean> l = select(i, candidates(i));
            return l.isEmpty() ? null : l.stream().map(Bean::loc).toList();
        }
        for (Injection i : foreign) if (i.source == s && i.span.has(offset)) {
            List<Loc> l = new ArrayList<>(select(i, providers(i)).stream().map(Bean::loc).toList());
            // Only when the project defines none itself: auto-configuration steps back then.
            if (l.isEmpty()) for (Libraries.LibraryBean b : libraries(s.scope).beans()) if (assignable(s.scope, b.type(), i.type)) { Engine.Found f = engine.find(s.scope, b.sym()); if (f != null) l.add(f.loc()); }
            return l.isEmpty() ? null : l;
        }
        for (Pointcuts.Advice a : advices) if (a.source() == s && (a.method().span.has(offset) || a.anno().start() <= offset && offset <= a.anno().end())) {
            List<Loc> l = targets().stream().filter(t -> pointcuts.matches(a, t, false, new String[1])).map(t -> new Loc(t.source().path, t.source().text, t.method().span)).distinct().toList();
            return l.isEmpty() ? null : l;
        }
        return null;
    }

    public List<Loc> references(Sym y) { return settings.references(y); }

    public Map<Path, List<JsonObject>> rename(Sym y, String to) { return settings.rename(y, to); }

    private static final Pattern REGISTERED = Pattern.compile("@Import\\b|EnableConfigurationProperties|registerBean|BeanDefinition|registerSingleton");

    public JsonArray diagnostics(Source s) {
        JsonArray out = new JsonArray();
        if (!relevant(s) || "off".equals(J.str(engine.settings, "spring"))) return out;
        index();
        spock(s, out);
        for (Endpoint e : endpoints) if (e.source == s && e.at == null) for (Param p : params(s, e.decl)) {
            Anno a = p.annotation("PathVariable");
            if (a == null || a.args().containsKey("required") || p.type.contains("Map") || p.type.contains("Optional")) continue;
            String n = names.string(s, e.decl.owner, a.args().getOrDefault("name", a.args().get("value")));
            if (n == null) n = p.name;
            String v = n;
            if (n.contains("…") || endpoints.stream().anyMatch(x -> x.decl == e.decl && (x.path.contains("…") || x.path.matches(".*\\{\\*?" + Pattern.quote(v) + "(:.*)?}.*")))) continue;
            JsonObject d = warning(s, p.span, "path.variable", "'" + n + "' is not a variable of " + e.path);
            if (!out.contains(d)) out.add(d);
        }
        if (s.scope.test) return out;
        for (Injection i : injections) {
            if (i.source != s || i.lenient) continue;
            List<Bean> all = candidates(i), l = select(i, all);
            String t = Sym.simple(i.type);
            if (all.isEmpty()) {
                boolean elsewhere = beans.stream().anyMatch(b -> b.type != null && supers(i.type).contains(b.type)); // declared as a supertype
                for (Source x : engine.sources.mentioning(null, List.of(t))) elsewhere |= REGISTERED.matcher(x.text.s).find();
                if (!elsewhere) out.add(warning(s, i.span, "no.bean", "No bean of type " + t + " found"));
            } else if (l.isEmpty()) {
                out.add(warning(s, i.span, "no.bean", "No " + t + " bean is named '" + i.qualifier + "'"));
            } else if (l.size() > 1) {
                List<Bean> near = l.stream().filter(b -> b.source == null || s.scope.visible().contains(b.source.scope)).toList();
                // Equal names mean alternatives: one definition replaces the other.
                if (near.stream().map(Bean::name).distinct().count() > 1 && near.stream().noneMatch(Bean::conditional) && !xmlScan) out.add(warning(s, i.span, "many.beans", "More than one " + t + " bean: " + String.join(", ", near.stream().map(Bean::name).toList())));
            }
        }
        return out;
    }

    private static JsonObject warning(Source s, Span at, String code, String message) {
        return J.obj("range", s.text.range(at), "severity", 2, "source", "spring", "code", code, "message", message);
    }

    /** spock-spring before 2.4 looks for a class Spring 6 removed, and then silently injects nothing. */
    private void spock(Source s, JsonArray out) {
        if (!s.groovy || !s.text.s.contains("Specification")) return;
        String spock = null, spring = null;
        for (Path j : s.scope.jars()) {
            Matcher m = Pattern.compile("(spock-spring|spring-test)-(\\d+\\.\\d+).*\\.jar").matcher(j.getFileName().toString());
            if (m.matches()) { if (m.group(1).equals("spock-spring")) spock = m.group(2); else spring = m.group(2); }
        }
        if (spock == null || spring == null || !spock.matches("2\\.[0-3]") || Integer.parseInt(spring.substring(0, spring.indexOf('.'))) < 6) return;
        String version = spock;
        Decl.walk(engine.decls(s), d -> {
            if (!d.isType() || !d.supers.contains("Specification") || d.annotations.contains("ContextConfiguration") || d.annotations.contains("ContextHierarchy")) return;
            if (d.annotations.stream().anyMatch(a -> a.matches("SpringBootTest|SpringJUnit\\w*Config|(WebMvc|WebFlux|DataJpa|DataJdbc|DataMongo|DataRedis|Jdbc|Json|RestClient)Test")))
                out.add(warning(s, d.span, "spock.spring", "spock-spring " + version + " does not recognise this annotation with Spring 6, so nothing is injected. Use spock-spring 2.4 or add @ContextConfiguration."));
        });
    }

    /** Findings with ids and fixes; the checks above predate them. */
    public List<Finding> inspect(Source s) {
        List<Finding> out = new ArrayList<>();
        if (!relevant(s) || "off".equals(J.str(engine.settings, "spring"))) return out;
        index();
        repositories.inspect(s, out);
        spel.inspect(s, out);
        inspections.inspect(s, out);
        return out;
    }

    public void completeMembers(Source s, Items it) { if (relevant(s)) repositories.complete(s, it); }

    /** Derived query methods and the names they need once the property is called differently. */
    public Map<Sym, String> queries(Sym field, String to) { return repositories.renamed(field, to); }

    // ---- shared with the inspections

    List<Bean> all() { index(); return beans; }
    List<Injection> injections() { return injections; }
    List<Injection> foreign() { return foreign; }
    List<Endpoint> routes() { return endpoints; }
    List<Pointcuts.Advice> advices() { return advices; }
    Pointcuts pointcuts() { return pointcuts; }

    Bean bean(String name) { index(); for (Bean b : beans) if (b.name.equals(name)) return b; return null; }

    /** Whether all supertypes of a project class are project classes. */
    boolean closed(String type) {
        for (String t : supers(type)) {
            Source x = engine.sources.type(null, t);
            Decl d = names.decl(t);
            if (d == null || d.annotations.stream().anyMatch(a -> a.matches("Data|Getter|Value|Delegate"))) return false;
            for (String p : d.supers) if (names.project(x, t, p) == null) return false;
        }
        return true;
    }

    boolean registersByHand() { return engine.sources.all().stream().anyMatch(s -> s.scope != null && !s.scope.test && REGISTERED.matcher(s.text.s).find()); }

    private final Map<Scope, Libraries.Index> libraries = new WeakHashMap<>();
    private final Map<Scope, Map<String, Set<String>>> libraryTypes = new WeakHashMap<>();

    Libraries.Index libraries(Scope sc) { return libraries.computeIfAbsent(sc, k -> Libraries.index(k.jars())); }

    /** A library type and everything it extends. */
    private Set<String> librarySupers(Scope sc, String type) {
        Map<String, Set<String>> m = libraryTypes.computeIfAbsent(sc, k -> new HashMap<>());
        Set<String> known = m.get(type);
        if (known != null) return known;
        Set<String> out = new LinkedHashSet<>(List.of(type));
        cafebabe.java.JavaUnit w = engine.java.world(sc);
        var e = w.elements.getTypeElement(type.replace('$', '.'));
        if (e != null) for (var x : w.supers(e)) out.add(w.binary(x));
        m.put(type, out);
        return out;
    }

    /** from may be a project or a library type, to is a library type. */
    boolean assignable(Scope sc, String from, String to) {
        if (from == null) return false;
        if (engine.sources.type(null, from) == null) return librarySupers(sc, from).contains(to);
        for (String t : supers(from)) {
            Source x = engine.sources.type(null, t);
            Decl d = names.decl(t);
            if (d != null) for (String p : d.supers) { String l = names.project(x, t, p) == null ? names.library(x, p) : null; if (l != null && librarySupers(sc, l).contains(to)) return true; }
        }
        return false;
    }

    /** Project beans for an injection point with a library type. */
    List<Bean> providers(Injection i) {
        List<Bean> out = new ArrayList<>();
        for (Bean b : beans) {
            String t = b.type != null ? b.type : b.source != null && b.shown != null ? names.library(b.source, b.shown) : b.shown;
            if (t != null && assignable(i.source.scope, t, i.type)) out.add(b);
        }
        return out;
    }

    /** Methods of beans that advice can apply to. */
    List<Pointcuts.Target> targets() {
        List<Pointcuts.Target> out = new ArrayList<>();
        for (Bean b : beans) {
            if (b.type == null || b.source != null && b.source.scope.test) continue;
            Set<String> seen = new HashSet<>(), sup = supers(b.type);
            for (String t : sup) {
                Source x = engine.sources.type(null, t);
                Decl d = names.decl(t);
                if (d == null || d.annotations.contains("Aspect")) continue;
                for (Decl m : d.children) if (m.kind == Decl.Kind.METHOD && !m.isPrivate && !m.isStatic && (!m.isAbstract || d.kind == Decl.Kind.INTERFACE && t.equals(b.type)) && seen.add(m.name + m.params)) out.add(new Pointcuts.Target(b.name, x, d, m, sup));
            }
        }
        return out;
    }

    // ---- beans in XML

    private List<Path> xmlFiles = List.of();
    private long xmlTime;
    /** XML decides which packages are scanned, possibly by profile. */
    private boolean xmlScan;

    private static final Pattern XML_BEAN = Pattern.compile("<(?:\\w+:)?bean\\b([^>]*)>"), ATTRIBUTE = Pattern.compile("(\\w+)\\s*=\\s*[\"']([^\"']*)[\"']");

    private void xml() {
        long now = System.nanoTime();
        if (xmlTime == 0 || now - xmlTime > 10_000_000_000L) { // a walk of the resources is too slow for every edit
            xmlTime = now;
            List<Path> l = new ArrayList<>();
            for (Project.Module m : engine.project.modules) for (JsonObject r : engine.project.maven ? J.objs(m.json, "resources") : List.of(J.obj("dir", m.dir.resolve("src/main/resources").toString()))) {
                Path d = Path.of(J.str(r, "dir"));
                if (!java.nio.file.Files.isDirectory(d)) continue;
                try (var w = java.nio.file.Files.walk(d, 6)) { w.filter(p -> p.toString().endsWith(".xml")).limit(300).forEach(l::add); } catch (java.io.IOException | java.io.UncheckedIOException ignored) { }
            }
            xmlFiles = l;
        }
        xmlScan = false;
        for (Path p : xmlFiles) {
            String x;
            try { x = java.nio.file.Files.readString(p); } catch (java.io.IOException e) { continue; }
            if (!x.contains("springframework.org/schema/beans")) continue;
            xmlScan |= x.contains(":component-scan") || x.contains(" profile=");
            // Comments keep their length so that offsets stay right.
            x = Pattern.compile("(?s)<!--.*?-->").matcher(x).replaceAll(r -> " ".repeat(r.group().length()));
            Text t = new Text(x);
            for (Matcher m = XML_BEAN.matcher(x); m.find(); ) {
                Map<String, String> a = new HashMap<>();
                for (Matcher q = ATTRIBUTE.matcher(m.group(1)); q.find(); ) a.put(q.group(1), q.group(2));
                String c = a.get("class");
                if (c == null || "true".equals(a.get("abstract"))) continue;
                String id = a.getOrDefault("id", a.getOrDefault("name", decapitalize(Sym.simple(c))));
                boolean own = names.decl(c) != null && !a.containsKey("factory-method");
                beans.add(new Bean(id, own ? c : null, c, null, null, "true".equals(a.get("primary")), a.containsKey("factory-method"), new Loc(p, t, new Span(m.start(), m.start() + 5))));
            }
        }
    }

    // ---- functional routes

    private void routes(Source s) {
        if (!s.text.s.contains("RouterFunction")) return;
        List<Token> ts = Anno.tokens(s.text.s, 0, s.text.s.length(), s.groovy);
        List<Object[]> prefixes = new ArrayList<>(); // {path, from, to} by token index
        for (int i = 0; i + 2 < ts.size(); i++) {
            Token t = ts.get(i);
            if (t.type() != T.IDENT || !ts.get(i + 1).is("(")) continue;
            int close = Anno.close(ts, i + 1);
            List<List<Token>> args = Anno.split(ts.subList(i + 2, Math.min(close, ts.size())));
            if (args.isEmpty()) continue;
            Decl m = null;
            for (List<Decl> ds = engine.decls(s); ; ds = m.children) { Decl in = null; for (Decl d : ds) if (d.full.has(t.start())) in = d; if (in == null) break; m = in; }
            if (m == null || m.isType()) continue;
            String p = args.get(0).get(0).type() == T.STRING || args.get(0).get(0).type() == T.IDENT && args.get(0).stream().noneMatch(x -> x.is("(")) ? names.string(s, m.owner, args.get(0)) : null;
            if (p == null) continue;
            if (t.is("path")) {
                boolean nested = i >= 2 && ts.get(i - 1).is("(") && ts.get(i - 2).is("nest") || i >= 4 && ts.get(i - 1).is(".") && ts.get(i - 3).is("(") && ts.get(i - 4).is("nest");
                if (args.size() > 1) prefixes.add(new Object[] {p, i, close});
                else if (nested) { int n = ts.get(i - 1).is("(") ? i - 1 : i - 3; prefixes.add(new Object[] {p, i, Anno.close(ts, n)}); }
            } else if (t.text().matches("GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS")) {
                StringBuilder sb = new StringBuilder("/");
                for (Object[] x : prefixes) if ((int) x[1] < i && i < (int) x[2]) sb.append(x[0]).append('/');
                String full = sb.append(p).toString().replaceAll("/+", "/");
                endpoints.add(new Endpoint(t.text(), full.length() > 1 && full.endsWith("/") ? full.substring(0, full.length() - 1) : full, s, m, new Span(t.start(), t.end())));
            }
        }
    }

    // ---- lists

    public JsonArray beans() {
        index();
        return J.arr(beans.stream().sorted(Comparator.comparing(Bean::name)).toList(), b -> J.obj("name", b.name, "type", b.shown == null ? "" : Sym.simple(Names.raw(b.shown)), "primary", b.primary, "conditional", b.conditional, "module", b.source == null ? "" : b.source.scope.toString(), "location", b.loc().json()));
    }

    public JsonArray endpoints() {
        index();
        return J.arr(endpoints.stream().sorted(Comparator.comparing(Endpoint::path).thenComparing(Endpoint::method)).toList(), e -> J.obj("method", e.method, "path", e.path, "handler", Sym.simple(e.decl.owner) + "#" + e.decl.name, "location", e.loc().json()));
    }

    /** Endpoints for a workspace symbol search that contains a slash. */
    public JsonArray symbols(String query) {
        JsonArray out = new JsonArray();
        if (!query.contains("/")) return out;
        index();
        for (Endpoint e : endpoints) if (e.title().toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT).trim())) out.add(J.obj("name", e.title(), "kind", 6, "containerName", e.decl.owner, "location", e.loc().json()));
        return out;
    }
}
