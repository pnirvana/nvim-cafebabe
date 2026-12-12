package cafebabe.spring;

import static cafebabe.Finding.*;

import cafebabe.*;
import cafebabe.Finding.*;
import cafebabe.Sources.Source;
import cafebabe.Text.*;

import java.util.*;
import java.util.regex.*;

/** Query methods of Spring Data repositories, whose names are made of entity properties. */
final class Repositories {
    private static final Pattern SUBJECT = Pattern.compile("^(?:(?:find|read|get|query|search|stream)(?:(?!By)\\w)*?|count(?:(?!By)\\w)*?|exists(?:(?!By)\\w)*?|(?:delete|remove)(?:(?!By)\\w)*?)By(?=\\p{Lu}|$)");
    /** Longest first, so that "IsNotNull" is not taken for "Null". */
    private static final List<String> KEYWORDS = List.of("IsGreaterThanEqual", "GreaterThanEqual", "IsNotContaining", "IsLessThanEqual", "IsStartingWith", "LessThanEqual", "IsGreaterThan", "IsEndingWith", "StartingWith", "NotContaining", "GreaterThan",
            "IsContaining", "MatchesRegex", "NotContains", "IsNotEmpty", "IsLessThan", "StartsWith", "EndingWith", "Containing", "IsNotNull", "IsBetween", "IsNotLike", "IsNotIn", "EndsWith", "NotEmpty", "LessThan", "Contains", "IsBefore", "NotNull",
            "IsWithin", "Between", "NotLike", "IsAfter", "IsEmpty", "Matches", "IsFalse", "Before", "Within", "IsNull", "IsLike", "IsTrue", "IsNear", "Exists", "Equals", "After", "Empty", "NotIn", "IsNot", "Regex", "False", "Like", "True", "Near", "Null", "IsIn", "Not", "In", "Is");
    private static final List<String> OFFERED = List.of("And", "Or", "Not", "In", "Between", "LessThan", "GreaterThan", "IsNull", "IsNotNull", "Containing", "StartingWith", "EndingWith", "IgnoreCase", "True", "False", "Before", "After", "OrderBy");

    record Property(String name, String type, Source source, Decl decl) { }
    /** property == null with known types means that there is none. */
    record Part(int start, int end, String name, String keyword, List<Property> path, boolean unknown) { }

    private final Engine engine;
    private final Names names;

    Repositories(Engine e, Names n) { engine = e; names = n; }

    /** Entity class of a repository interface, or null. */
    String entity(Source s, Decl d) {
        if (d.kind != Decl.Kind.INTERFACE) return null;
        int open = s.text.s.indexOf('{', d.span.end());
        if (open < 0) return null;
        Matcher m = Pattern.compile("\\w*Repository\\s*<\\s*([\\w.]+)\\s*,").matcher(s.text.s.substring(d.span.end(), open));
        return m.find() ? names.project(s, d.owner, m.group(1)) : null;
    }

    /** Properties by name; complete[0] becomes false when a supertype is out of sight. */
    Map<String, Property> properties(String type, boolean[] complete) {
        Map<String, Property> out = new LinkedHashMap<>();
        collect(type, out, complete, new HashSet<>());
        return out;
    }

    private void collect(String type, Map<String, Property> out, boolean[] complete, Set<String> seen) {
        Source s = engine.sources.type(null, type);
        Decl d = names.decl(type);
        if (d == null || !seen.add(type)) return;
        for (Decl c : d.children) if (c.isVariable() && !c.isStatic && c.kind != Decl.Kind.CONSTANT) out.putIfAbsent(c.name, new Property(c.name, c.detail, s, c));
        for (Decl c : d.children) if (c.isMethod() && !c.isStatic && c.sym().property() != null && !c.name.startsWith("set")) out.putIfAbsent(c.sym().property(), new Property(c.sym().property(), Settings.returned(c), s, c));
        for (String x : d.supers) {
            String t = names.project(s, type, x);
            if (t != null) collect(t, out, complete, seen);
            else if (!Names.raw(x).matches("(java\\.io\\.)?Serializable|Comparable|Cloneable|Persistable")) complete[0] = false;
        }
    }

    private static String uncap(String s) { return s.length() > 1 && Character.isUpperCase(s.charAt(1)) ? s : s.isEmpty() ? s : Character.toLowerCase(s.charAt(0)) + s.substring(1); }

    /** Type behind Optional, List&lt;X&gt; and the like. */
    private static String element(String t) {
        Matcher m = Pattern.compile("[\\w.]+\\s*<(?:.*,)?\\s*(?:\\?\\s*extends\\s+)?([\\w.]+)\\s*>").matcher(t == null ? "" : t.trim());
        return m.matches() ? m.group(1) : t == null ? "" : t;
    }

    /** Resolves "addressZipCode" the way Spring Data does: as one property, then split from the right. */
    private boolean resolve(String type, String name, List<Property> path) {
        boolean[] complete = {true};
        Map<String, Property> ps = properties(type, complete);
        Property p = ps.get(uncap(name));
        if (p == null) p = ps.get(Character.toLowerCase(name.charAt(0)) + name.substring(1));
        if (p != null) { path.add(p); return true; }
        for (int i = name.length() - 1; i > 0; i--) {
            boolean under = name.charAt(i) == '_';
            if (!under && !Character.isUpperCase(name.charAt(i))) continue;
            Property h = ps.get(uncap(name.substring(0, i)));
            if (h == null) continue;
            String next = names.project(h.source, h.decl.owner, element(h.type));
            path.add(h);
            if (next == null) return true; // a library type: assume the rest is right
            if (resolve(next, name.substring(under ? i + 1 : i), path)) return true;
            path.clear();
        }
        return !complete[0];
    }

    /** Conditions and sort keys in a method name; null when it is no derived query. Offsets are relative to the name. */
    List<Part> parts(String entity, String name) {
        Matcher m = SUBJECT.matcher(name);
        if (!m.find() || m.end() == name.length()) return null;
        List<Part> out = new ArrayList<>();
        String rest = name.substring(m.end()).replaceFirst("All(IgnoreCase|IgnoringCase)$", "");
        int order = rest.indexOf("OrderBy");
        split(entity, order < 0 ? rest : rest.substring(0, order), m.end(), false, out);
        if (order >= 0) split(entity, rest.substring(order + 7), m.end() + order + 7, true, out);
        return out;
    }

    private void split(String entity, String s, int at, boolean order, List<Part> out) {
        Matcher sep = Pattern.compile(order ? "(?:Asc|Desc)(?=\\p{Lu}|$)" : "(?:And|Or)(?=\\p{Lu})").matcher(s);
        int from = 0;
        while (true) {
            boolean more = sep.find();
            int to = more ? sep.start() : s.length();
            if (to > from) out.add(part(entity, s.substring(from, to), at + from, order));
            if (!more) return;
            from = sep.end();
        }
    }

    private Part part(String entity, String s, int at, boolean order) {
        String p = order ? s : s.replaceFirst("(IgnoreCase|IgnoringCase)$", ""), key = "";
        List<Property> path = new ArrayList<>();
        // A property may end like a keyword ("checkedIn"): the whole name has precedence.
        boolean[] complete = {true};
        if (!order && !properties(entity, complete).containsKey(uncap(p))) for (String k : KEYWORDS) if (p.endsWith(k) && p.length() > k.length()) { key = k; p = p.substring(0, p.length() - k.length()); break; }
        boolean ok = resolve(entity, p, path);
        return new Part(at, at + p.length(), p, key, path, ok && path.isEmpty());
    }

    private static final Pattern DECLARED = Pattern.compile("\\w*Query|Procedure|Aggregation|Modifying|Update|Select|Insert|Delete|SqlQuery");

    boolean derived(Decl d, Decl m) { return m.kind == Decl.Kind.METHOD && m.isAbstract && m.annotations.stream().noneMatch(a -> DECLARED.matcher(a).matches()); }

    void inspect(Source s, List<Finding> out) {
        if (!s.text.s.contains("Repository")) return;
        Decl.walk(engine.decls(s), d -> {
            String e = d.isType() ? entity(s, d) : null;
            if (e != null) for (Decl m : d.children) if (derived(d, m)) {
                List<Part> ps = parts(e, m.name);
                if (ps == null) continue;
                boolean good = true;
                int wanted = 0;
                for (Part p : ps) {
                    wanted += p.keyword.matches("(Is)?(Not)?(Null|True|False|Empty|Exists)") ? 0 : p.keyword.matches("(Is)?Between") ? 2 : p.start >= orderStart(m.name) ? 0 : 1;
                    if (!p.path.isEmpty() || p.unknown) continue;
                    good = false;
                    Span at = new Span(m.span.start() + p.start, m.span.start() + p.end);
                    String near = nearest(uncap(p.name), properties(e, new boolean[1]).keySet());
                    out.add(new Finding(at, "SpringDataMethodInconsistencyInspection", ERROR, "'" + Sym.simple(e) + "' has no property '" + uncap(p.name) + "'", near == null ? new Fix[0] : new Fix[] {new Fix("Change to '" + near + "'", new Edit(at.start(), at.end(), Sym.capitalize(near)))}));
                }
                long have = m.params.stream().filter(t -> !Names.raw(t).matches("(\\w+\\.)*(Pageable|Sort|Limit|ScrollPosition|Class|KeysetScrollPosition|OffsetScrollPosition)") && !t.matches("(?s)Sort\\.TypedSort.*")).count();
                boolean odd = ps.stream().anyMatch(p -> p.keyword.matches("(Is)?(Near|Within)|Exists"));
                if (good && !odd && have != wanted) out.add(new Finding(m.span, "SpringDataMethodInconsistencyInspection", ERROR, "The conditions in this name need " + wanted + " parameter" + (wanted == 1 ? "" : "s") + ", not " + have));
            }
        });
    }

    private static int orderStart(String n) { int i = n.indexOf("OrderBy"); return i < 0 ? Integer.MAX_VALUE : i; }

    static String nearest(String n, Collection<String> from) {
        String best = null;
        int score = Math.max(2, n.length() / 3) + 1;
        for (String x : from) { int d = distance(n.toLowerCase(Locale.ROOT), x.toLowerCase(Locale.ROOT)); if (d < score) { score = d; best = x; } }
        return best;
    }

    static int distance(String a, String b) {
        int[] p = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) p[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int d = p[0];
            p[0] = i;
            for (int j = 1; j <= b.length(); j++) { int t = p[j]; p[j] = Math.min(Math.min(p[j], p[j - 1]) + 1, d + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1)); d = t; }
        }
        return p[b.length()];
    }

    /** Property meant by the part of a query method's name under the cursor. */
    List<Loc> definition(Source s, int offset) {
        List<Loc> out = new ArrayList<>();
        if (s.text.s.contains("Repository")) Decl.walk(engine.decls(s), d -> {
            String e = d.isType() && d.full.has(offset) ? entity(s, d) : null;
            if (e != null) for (Decl m : d.children) if (m.span.has(offset) && derived(d, m)) {
                List<Part> ps = parts(e, m.name);
                if (ps != null) for (Part p : ps) if (m.span.start() + p.start <= offset && offset < m.span.start() + p.end && !p.path.isEmpty()) {
                    Property x = p.path.get(p.path.size() - 1);
                    out.add(new Loc(x.source.path, x.source.text, x.decl.span));
                }
            }
        });
        return out.isEmpty() ? null : out;
    }

    /** Query methods whose name contains the property, with what they have to be called after a rename. */
    Map<Sym, String> renamed(Sym field, String to) {
        Map<Sym, String> out = new LinkedHashMap<>();
        for (Source s : engine.sources.mentioning(null, List.of(Sym.simple(field.owner()), "CrudRepository", "JpaRepository", "MongoRepository"))) {
            if (s.scope == null || !s.text.s.contains("Repository")) continue;
            Decl.walk(engine.decls(s), d -> {
                String e = d.isType() ? entity(s, d) : null;
                if (e != null) for (Decl m : d.children) if (derived(d, m)) {
                    List<Part> ps = parts(e, m.name);
                    if (ps == null) continue;
                    StringBuilder sb = new StringBuilder(m.name);
                    boolean hit = false;
                    for (int i = ps.size() - 1; i >= 0; i--) {
                        int at = ps.get(i).start;
                        List<int[]> cuts = new ArrayList<>();
                        for (Property p : ps.get(i).path) {
                            if (at < m.name.length() && m.name.charAt(at) == '_') at++;
                            if (p.decl.owner.equals(field.owner()) && p.name.equals(field.name())) cuts.add(0, new int[] {at, at + p.name.length()});
                            at += p.name.length();
                        }
                        for (int[] c : cuts) { sb.replace(c[0], c[1], Sym.capitalize(to)); hit = true; }
                    }
                    if (hit) out.put(m.sym(), sb.toString());
                }
            });
        }
        return out;
    }

    /** Adds names of query methods that fit what has been typed in a repository. */
    void complete(Source s, Items it) {
        if (!s.text.s.contains("Repository")) return;
        Decl[] in = {null};
        Decl.walk(engine.decls(s), d -> { if (d.isType() && d.full.has(it.offset)) in[0] = d; });
        String e = in[0] == null ? null : entity(s, in[0]);
        if (e == null || in[0].children.stream().anyMatch(m -> m.isMethod() && m.full.has(it.start) && it.start > m.span.end())) return;
        String before = s.text.s.substring(s.text.lineStart(s.text.line(it.start)), it.start);
        if (before.contains("(") || before.contains("@") || before.strip().startsWith("//") || before.strip().startsWith("*")) return;
        String entity = Sym.simple(e), p = it.prefix;
        Map<String, Property> ps = properties(e, new boolean[1]);
        Matcher m = SUBJECT.matcher(p);
        if (!m.find()) {
            for (String k : new String[] {"findBy", "existsBy", "countBy", "deleteBy", "findAllBy", "findFirstBy"}) if (p.isEmpty() || k.startsWith(p))
                for (Property x : ps.values()) offer(it, k + Sym.capitalize(x.name), List.of(x), entity, before, 5);
            return;
        }
        // Everything up to the last separator stays; the rest is what is being typed.
        int from = m.end();
        Matcher sep = Pattern.compile("(And|Or|OrderBy)(?=\\p{Lu}|$)").matcher(p);
        while (sep.find()) if (sep.start() > m.end()) from = sep.end();
        String head = p.substring(0, from), tail = p.substring(from);
        List<Property> fixed = new ArrayList<>();
        List<Part> done = head.length() > m.end() ? parts(e, head.replaceAll("(And|Or|OrderBy)$", "")) : List.of();
        if (done != null) for (Part x : done) if (!x.path.isEmpty() && x.start < orderStart(p) && !x.keyword.matches("(Is)?(Not)?(Null|True|False|Empty)")) fixed.add(x.path.get(x.path.size() - 1));
        boolean order = p.contains("OrderBy");
        for (Property x : ps.values()) if (Sym.capitalize(x.name).toLowerCase(Locale.ROOT).startsWith(tail.toLowerCase(Locale.ROOT))) {
            List<Property> all = new ArrayList<>(fixed);
            if (!order) all.add(x);
            offer(it, head + Sym.capitalize(x.name) + (order ? "Asc" : ""), all, entity, before, 0);
        }
        for (Property x : ps.values()) if (!order && tail.startsWith(Sym.capitalize(x.name))) for (String k : OFFERED) {
            if (k.matches("True|False") && !x.type.matches("(?i)boolean") || k.matches("Containing|StartingWith|EndingWith|IgnoreCase") && !x.type.equals("String") || k.matches("Before|After") && !x.type.matches(".*(Date|Time|Instant).*") || !k.startsWith(tail.substring(x.name.length()))) continue;
            it.add(head + Sym.capitalize(x.name) + k, Items.METHOD, "", "query keyword", head + Sym.capitalize(x.name) + k, false, 1);
        }
    }

    private void offer(Items it, String name, List<Property> params, String entity, String before, int rank) {
        StringJoiner j = new StringJoiner(", ", "(", ")");
        Set<String> used = new HashSet<>();
        for (Property x : params) { String n = x.name; for (int i = 2; !used.add(n); i++) n = x.name + i; j.add(x.type + " " + n); }
        // With nothing in front of it, the return type is still missing.
        String type = !before.isBlank() ? "" : name.startsWith("exists") ? "boolean " : name.startsWith("count") ? "long " : name.startsWith("delete") ? "void " : name.startsWith("findFirst") ? "Optional<" + entity + "> " : "List<" + entity + "> ";
        it.add(name, Items.METHOD, j.toString(), "query on " + entity, Items.escape(type + name) + (it.hasParens() ? "" : Items.escape(j.toString()) + ";$0"), true, rank);
    }
}
