package cafebabe.spring;

import static cafebabe.Finding.*;

import cafebabe.*;
import cafebabe.Lexer.*;
import cafebabe.Sources.Source;
import cafebabe.Text.*;

import java.util.*;
import java.util.regex.*;

/** Bean references and method parameters in Spring Expression Language strings. */
final class Spel {
    private static final Pattern WHOLE = Pattern.compile("Cacheable|CachePut|CacheEvict|PreAuthorize|PostAuthorize|PreFilter|PostFilter|ConditionalOnExpression|EventListener|TransactionalEventListener");
    private static final Set<String> BUILT_IN = Set.of("root", "this", "result", "authentication", "returnObject", "filterObject", "principal", "event", "env", "context", "vars", "target", "caches", "method", "args", "entityName");

    /** An expression: text lies between two offsets of the file. method: the annotated method, if any. */
    record Expr(int start, int end, Decl type, Decl method, boolean parameters) { }

    private final Engine engine;
    private final Names names;
    private final Spring spring;

    Spel(Engine e, Names n, Spring s) { engine = e; names = n; spring = s; }

    List<Expr> expressions(Source s) {
        List<Expr> out = new ArrayList<>();
        if (!s.text.s.contains("org.springframework")) return out;
        Decl.walk(engine.decls(s), d -> {
            if (d.isType()) {
                find(s, d, null, Names.annotations(s, d), out);
                for (Decl m : d.children) if (!m.isType()) {
                    find(s, d, m.isMethod() ? m : null, Names.annotations(s, m), out);
                    if (m.isMethod()) for (Spring.Param p : Spring.params(s, m)) find(s, d, null, p.annotations(), out);
                }
            }
        });
        return out;
    }

    private void find(Source s, Decl type, Decl m, List<Anno> as, List<Expr> out) {
        for (Anno a : as) a.args().forEach((k, ts) -> {
            boolean whole = WHOLE.matcher(a.name()).matches() && !k.matches("cacheNames|cacheManager|keyGenerator|cacheResolver|sync|classes|phase") && !(k.equals("value") && a.name().matches("Cache.*")) && !(k.equals("value") && a.name().endsWith("EventListener"));
            for (Token t : ts) {
                if (t.type() != T.STRING) continue;
                if (whole) out.add(new Expr(t.start() + 1, t.end() - 1, type, m, !a.name().startsWith("Conditional")));
                else for (Matcher x = Pattern.compile("[#]\\{([^}]*)}?").matcher(s.text.s).region(t.start(), t.end()); x.find(); ) out.add(new Expr(x.start(1), x.end(1), type, m, x.start() > 0 && s.text.s.charAt(x.start() - 1) == ':'));
            }
        });
    }

    private Expr at(Source s, int offset) {
        for (Expr e : expressions(s)) if (e.start <= offset && offset <= e.end) return e;
        return null;
    }

    private static final Pattern BEAN = Pattern.compile("(?<![\\w@'\"])@(?:(\\w+)|'([^']+)')(?:\\s*\\??\\.\\s*(\\w+))?");
    private static final Pattern PARAM = Pattern.compile("(?<![\\w:#])#(\\w+)((?:\\s*\\??\\.\\s*\\w+(?!\\w*\\())*)");

    /** Members by name, through project supertypes. */
    private Map<String, Loc> members(String type, boolean methods) {
        Map<String, Loc> out = new LinkedHashMap<>();
        if (type == null) return out;
        for (String t : spring.supers(type)) {
            Source x = engine.sources.type(null, t);
            Decl d = names.decl(t);
            if (d != null) for (Decl c : d.children) if (!c.isPrivate && c.kind == Decl.Kind.METHOD && methods) out.putIfAbsent(c.name, new Loc(x.path, x.text, c.span));
        }
        if (!methods) new Repositories(engine, names).properties(type, new boolean[1]).forEach((k, p) -> out.putIfAbsent(k, new Loc(p.source().path, p.source().text, p.decl().span)));
        return out;
    }

    List<Loc> definition(Source s, int offset) {
        Expr e = at(s, offset);
        if (e == null) return null;
        for (Matcher m = BEAN.matcher(s.text.s).region(e.start, e.end); m.find(); ) {
            if (offset < m.start() || offset > m.end()) continue;
            Spring.Bean b = spring.bean(m.group(1) != null ? m.group(1) : m.group(2));
            if (b == null) return null;
            if (m.group(3) == null || offset < m.start(3)) return List.of(b.at());
            Loc l = members(b.type(), true).get(m.group(3));
            return l == null ? null : List.of(l);
        }
        if (e.method != null) for (Matcher m = PARAM.matcher(s.text.s).region(e.start, e.end); m.find(); ) {
            if (offset < m.start() || offset > m.end()) continue;
            for (Spring.Param p : Spring.params(s, e.method)) if (p.name().equals(m.group(1))) {
                if (offset <= m.end(1)) return List.of(new Loc(s.path, s.text, p.span()));
                String type = names.project(s, e.type.owner, p.type());
                for (Matcher q = Pattern.compile("\\w+").matcher(s.text.s).region(m.start(2), m.end(2)); q.find(); ) {
                    Loc l = type == null ? null : members(type, false).get(q.group());
                    if (l == null) return null;
                    if (offset <= q.end()) return List.of(l);
                    var ps = new Repositories(engine, names).properties(type, new boolean[1]).get(q.group());
                    type = names.project(ps.source(), ps.decl().owner, ps.type());
                }
            }
        }
        return null;
    }

    /** Null when the cursor is in no expression or nothing fits. */
    Items complete(Source s, int offset) {
        Expr e = at(s, offset);
        if (e == null) return null;
        Items it = new Items(s.text, offset);
        String before = s.text.s.substring(e.start, it.start);
        Matcher b = Pattern.compile("(?s).*@(\\w+)\\??\\.$").matcher(before), p = Pattern.compile("(?s).*#(\\w+)\\??\\.$").matcher(before);
        if (before.endsWith("@")) for (Spring.Bean x : spring.all()) it.add(x.name(), Items.VARIABLE, "", x.shown() == null ? "bean" : Sym.simple(Names.raw(x.shown())), Items.escape(x.name()), false, 1);
        else if (before.endsWith("#") && e.parameters) {
            if (e.method != null) for (Spring.Param x : Spring.params(s, e.method)) it.add(x.name(), Items.VARIABLE, "", x.type(), x.name(), false, 1);
            for (String x : new String[] {"root", "result", "authentication", "returnObject"}) it.add(x, Items.VARIABLE, "", "built in", x, false, 5);
        } else if (b.matches() && spring.bean(b.group(1)) != null) members(spring.bean(b.group(1)).type(), true).keySet().forEach(n -> it.add(n, Items.METHOD, "()", "", n + (it.hasParens() ? "" : "($0)"), true, 1));
        else if (p.matches() && e.method != null) {
            for (Spring.Param x : Spring.params(s, e.method)) if (x.name().equals(p.group(1))) members(names.project(s, e.type.owner, x.type()), false).keySet().forEach(n -> it.add(n, Items.PROPERTY, "", "", n, false, 1));
        } else return null;
        return it.list.isEmpty() ? null : it;
    }

    void inspect(Source s, List<Finding> out) {
        for (Expr e : expressions(s)) {
            String t = s.text.s.substring(e.start, e.end);
            for (Matcher m = BEAN.matcher(s.text.s).region(e.start, e.end); m.find(); ) {
                String n = m.group(1) != null ? m.group(1) : m.group(2);
                Spring.Bean b = spring.bean(n);
                Span at = new Span(m.start(), m.end(m.group(1) != null ? 1 : 2));
                if (b == null) { if (!spring.libraries(s.scope).names().contains(n) && !spring.registersByHand()) out.add(new Finding(at, "SpringElInspection", WARNING, "No bean is named '" + n + "'")); }
                else if (m.group(3) != null && b.type() != null && spring.closed(b.type()) && !members(b.type(), true).containsKey(m.group(3)) && !members(b.type(), false).containsKey(m.group(3)))
                    out.add(new Finding(new Span(m.start(3), m.end(3)), "SpringElInspection", WARNING, "'" + Sym.simple(b.type()) + "' has no member '" + m.group(3) + "'"));
            }
            // Inside selections and projections, variables may come from anywhere.
            if (e.parameters && e.method != null && !t.contains(".?[") && !t.contains(".![")) {
                List<String> ps = Spring.params(s, e.method).stream().map(Spring.Param::name).toList();
                for (Matcher m = PARAM.matcher(s.text.s).region(e.start, e.end); m.find(); ) {
                    String n = m.group(1);
                    if (ps.contains(n) || BUILT_IN.contains(n) || n.matches("[pa]\\d+") || s.text.s.startsWith("(", m.end(1)) || Spring.params(s, e.method).stream().anyMatch(p -> p.annotations().stream().anyMatch(a -> a.name().matches("P|Param")))) continue;
                    out.add(new Finding(new Span(m.start(), m.end(1)), "SpringElInspection", WARNING, "'" + e.method.name + "()' has no parameter '" + n + "'"));
                }
            }
        }
    }
}
