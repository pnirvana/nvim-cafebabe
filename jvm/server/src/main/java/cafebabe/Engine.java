package cafebabe;

import cafebabe.Project.Scope;
import cafebabe.Rpc.RpcError;
import cafebabe.Sources.Source;
import cafebabe.Sym.Kind;
import cafebabe.Sym.Ref;
import cafebabe.Text.*;
import cafebabe.groovy.*;
import cafebabe.java.*;

import com.google.gson.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.lang.model.element.*;

/** Language-independent features over analysed units. Runs on the analysis thread only. */
public final class Engine implements JavaCompletion.Types {
    public Project project;
    public final Sources sources = new Sources();
    public final Library library;
    private final Outputs outputs;
    public final JavaAnalyzer java;
    public final GroovyAnalyzer groovy;
    private final JavaCompletion javaCompletion;
    private final GroovyCompletion groovyCompletion;
    public JsonObject settings = new JsonObject();
    /** Configuration files open in the editor. */
    public final Map<Path, Text> configs = new HashMap<>();
    public final cafebabe.spring.Spring spring = new cafebabe.spring.Spring(this, configs::get);
    public final Inspections inspections = new Inspections(this);
    /** Throws when the running request was cancelled. */
    public Runnable checkCancelled = () -> { };

    public Engine(Path cache) {
        library = new Library(cache);
        library.outputs = outputs = new Outputs(sources);
        groovy = new GroovyAnalyzer(sources);
        java = new JavaAnalyzer(sources, groovy::stub);
        groovy.java(java);
        javaCompletion = new JavaCompletion(java, this);
        groovyCompletion = new GroovyCompletion(groovy, this);
    }

    public void project(Project p, Path jdk) {
        project = p;
        java.reset();
        groovy.reset();
        library.reset();
        java.jdk = jdk;
        library.jdk = jdk;
        reached.clear();
        sources.project(p);
        outputs.refresh(p);
        for (Source s : sources.all()) if (s.scope == null) s.scope = origin(s.path); // open library files
    }

    /** Picks up changes on the disk, also in the output folders; true if anything changed. */
    public boolean rescan() {
        boolean changed = sources.rescan();
        if (!outputs.refresh(project)) return changed;
        java.reset();
        groovy.reset();
        library.reset();
        return true;
    }

    /** Opened library files are analysed in the scope of the file they were reached from. */
    public Source open(Path p, String text, int version) {
        Source s = sources.open(p, text, version);
        if (s.scope == null) s.scope = origin(p);
        return s;
    }

    /** Scope for a file outside the source folders. */
    public Scope origin(Path p) {
        Scope s = library.origin(project, p);
        return s != null ? s : project.modules.get(0).test;
    }

    /** The place in the library's real source that corresponds to one in a decompiled file, or null. */
    public Loc attached(Source s, int offset) {
        if (!library.decompiled(s.path) || s.topLevel().isEmpty()) return null;
        Path p = library.source(s.scope, s.topLevel().get(0));
        if (p == null || library.decompiled(p)) return null;
        Decl[] at = {null};
        Decl.walk(decls(s), d -> { if (d.full.has(offset)) at[0] = d; });
        List<Decl> ds = library.decls(p);
        Decl d = at[0] == null ? null : pick(ds, at[0].sym());
        if (d == null && !ds.isEmpty()) d = ds.get(0);
        try { return new Loc(p, new Text(Files.readString(p)), d == null ? new Span(0, 0) : d.span); } catch (IOException e) { return null; }
    }

    public Unit unit(Source s) { return s.groovy ? groovy.analyze(s) : java.analyze(s); }

    private final Map<Source, List<Decl>> decls = new WeakHashMap<>();
    private final Map<Source, Long> declStamp = new WeakHashMap<>();

    public List<Decl> decls(Source s) {
        if (!Objects.equals(declStamp.get(s), s.stamp)) {
            List<Decl> d = s.groovy ? groovy.decls(s) : JavaDecls.of(JavaAnalyzer.parse(s.path.getFileName().toString(), s.text.s));
            decls.put(s, d);
            declStamp.put(s, s.stamp);
        }
        return decls.get(s);
    }

    /** Brings the declarations of many files up to date at once. */
    public void parse(List<Source> all) {
        List<Source> stale = all.stream().filter(s -> !s.groovy && !Objects.equals(declStamp.get(s), s.stamp)).toList();
        if (stale.size() < 8) return;
        List<List<Decl>> out = stale.parallelStream().map(s -> JavaDecls.of(JavaAnalyzer.parse(s.path.getFileName().toString(), s.text.s))).toList();
        for (int i = 0; i < stale.size(); i++) { decls.put(stale.get(i), out.get(i)); declStamp.put(stale.get(i), stale.get(i).stamp); }
    }

    // ---- declarations

    public record Found(Path path, Text text, Decl decl, Source source) {
        public Loc loc() { return new Loc(path, text, decl.span); }
    }

    public Found find(Scope scope, Sym s) {
        if (s.kind() == Kind.LOCAL || s.kind() == Kind.PACKAGE) return null;
        Source src = sources.type(scope, s.owner());
        if (src == null && scope != null) src = library.contains(scope.module.dir) ? null : sources.type(null, s.owner());
        if (src != null) {
            Decl d = pick(decls(src), s);
            return d == null ? null : new Found(src.path, src.text, d, src);
        }
        Path p = library.source(scope, s.owner());
        if (p == null) return null;
        Decl d = pick(library.decls(p), s);
        if (d == null) return null;
        try {
            return new Found(p, new Text(Files.readString(p)), d, null);
        } catch (IOException e) {
            return null;
        }
    }

    /** Falls back from generated members (accessors, default constructors, builders) to what they were generated from. */
    private static Decl pick(List<Decl> ds, Sym s) {
        Decl d = Decl.find(ds, s);
        if (d != null) return d;
        if (s.property() != null && (d = Decl.find(ds, Sym.field(s.owner(), s.property()))) != null) return d;
        if (s.kind() == Kind.METHOD && (d = Decl.find(ds, Sym.field(s.owner(), s.name()))) != null) return d; // record components, fluent builders
        int i = s.owner().lastIndexOf('$');
        Decl t = Decl.type(ds, s.owner()), outer = i > 0 ? Decl.type(ds, s.owner().substring(0, i)) : null;
        // A nested class missing from the source is a generated builder or constants holder.
        Decl from = t != null ? t : outer;
        if (from != null && s.kind() != Kind.TYPE && s.kind() != Kind.CTOR && (d = Lombok.field(from, s)) != null) return d;
        return from;
    }

    /** Maps a symbol to the declaration it stands for, so accessors, overload variants and properties coincide. */
    Sym canon(Scope scope, Sym s) {
        if (s.kind() != Kind.METHOD && s.kind() != Kind.FIELD && s.kind() != Kind.CTOR) return s;
        Source src = sources.type(scope, s.owner());
        if (src == null) return s;
        Decl d = pick(decls(src), s);
        if (d == null || d.isType()) return s;
        return d.sym();
    }

    private Set<Sym> canon(Scope scope, Set<Sym> ss) {
        Set<Sym> out = new LinkedHashSet<>();
        for (Sym s : ss) out.add(canon(scope, s));
        return out;
    }

    /** Occurrence under the cursor; a constructor call counts as the constructor only if one is declared. */
    public Ref at(Source s, int offset) {
        List<Ref> l = unit(s).at(offset);
        if (l.isEmpty()) return null;
        for (Ref r : l) if (r.sym().kind() == Kind.CTOR) {
            Found f = find(s.scope, r.sym());
            if (f != null && f.decl.kind == Decl.Kind.CTOR) return r;
        }
        for (Ref r : l) if (r.sym().kind() != Kind.CTOR) return r;
        return l.get(0);
    }

    public List<Loc> definition(Source s, int offset) {
        List<Loc> sp = spring.definition(s, offset);
        if (sp != null) return sp;
        Ref r = at(s, offset);
        if (r == null) return List.of();
        if (r.sym().kind() == Kind.LOCAL) return List.of(new Loc(s.path, s.text, new Span(r.sym().offset(), r.sym().offset() + r.sym().name().length())));
        Found f = find(s.scope, r.sym());
        return f == null ? List.of() : List.of(f.loc());
    }

    public List<Loc> typeDefinition(Source s, int offset) {
        Ref r = at(s, offset);
        if (r == null) return List.of();
        String t = typeOf(unit(s), r);
        Found f = t == null ? null : find(s.scope, Sym.type(t));
        return f == null ? List.of() : List.of(f.loc());
    }

    private static String typeOf(Unit u, Ref r) {
        if (r.sym().kind() == Kind.TYPE) return r.sym().owner();
        if (u instanceof JavaUnit j && r.target() instanceof Element e) {
            var t = e instanceof ExecutableElement x ? x.getReturnType() : e.asType();
            while (t instanceof javax.lang.model.type.ArrayType a) t = a.getComponentType();
            return t instanceof javax.lang.model.type.DeclaredType d ? j.binary((TypeElement) d.asElement()) : null;
        }
        return u instanceof GroovyUnit g ? g.typeName(r) : null;
    }

    // ---- references

    public record Hit(Source source, Ref ref) {
        Loc loc() { return new Loc(source.path, source.text, ref.span()); }
    }

    public List<Hit> references(Source s, int offset, boolean declaration) {
        Ref r = at(s, offset);
        if (r == null) return List.of();
        return references(s, unit(s), r, declaration);
    }

    private List<Hit> references(Source s, Unit u, Ref r, boolean declaration) {
        List<Hit> out = new ArrayList<>();
        Sym sym = r.sym();
        if (sym.kind() == Kind.LOCAL) {
            for (Ref x : u.refs()) if (x.sym().equals(sym) && (declaration || !x.decl())) out.add(new Hit(s, x));
            return out;
        }
        Set<Sym> targets = canon(s.scope, u.family(r));
        Set<String> words = new LinkedHashSet<>();
        for (Sym t : targets) {
            words.add(t.word());
            if (t.kind() == Kind.FIELD) {
                String c = Sym.capitalize(t.name());
                words.addAll(List.of("get" + c, "is" + c, "set" + c));
                Found g = lombokField(s.scope, t);
                if (g != null) words.addAll(Lombok.names(g.decl));
            }
            if (t.property() != null) words.add(t.property());
        }
        Source home = sources.type(s.scope, sym.owner());
        Found f = home == null ? null : find(s.scope, canon(s.scope, sym));
        // Generated accessors make private fields visible elsewhere.
        boolean local = f != null && f.decl.isPrivate && !(f.decl.isVariable() && Lombok.used(home.text.s));
        for (Source c : local ? List.of(home) : sources.mentioning(home == null ? null : home.scope, words)) {
            checkCancelled.run();
            Unit cu = unit(c);
            for (Ref x : cu.refs()) {
                if (!declaration && x.decl() || !words.contains(x.sym().word())) continue;
                if (matches(c.scope, cu, x, targets)) out.add(new Hit(c, x));
            }
        }
        return out;
    }

    /** The declaration when the symbol is a field in a file that uses Lombok. */
    private Found lombokField(Scope scope, Sym y) {
        Source src = y.kind() == Kind.FIELD ? sources.type(scope, y.owner()) : null;
        Found f = src == null || src.groovy || !Lombok.used(src.text.s) ? null : find(scope, y);
        return f != null && f.decl.isVariable() ? f : null;
    }

    private boolean matches(Scope scope, Unit u, Ref x, Set<Sym> targets) {
        if (targets.contains(canon(scope, x.sym()))) return true;
        if (x.sym().kind() != Kind.METHOD) return false;
        for (Sym y : u.family(x)) if (targets.contains(canon(scope, y))) return true;
        return false;
    }

    public JsonArray highlights(Source s, int offset) {
        Ref r = at(s, offset);
        JsonArray out = new JsonArray();
        if (r == null) return out;
        Sym c = canon(s.scope, r.sym());
        Set<Span> seen = new HashSet<>();
        for (Ref x : unit(s).refs()) if (x.sym().word().equals(r.sym().word()) | x.sym().property() != null && canon(s.scope, x.sym()).equals(c) && seen.add(x.span()))
            out.add(J.obj("range", s.text.range(x.span()), "kind", x.decl() ? 3 : 2));
        return out;
    }

    /** Direct and indirect subtypes declared in the project. */
    public List<Found> subtypes(Scope scope, String fqn) {
        List<Found> out = new ArrayList<>();
        Set<String> done = new HashSet<>();
        Deque<String> q = new ArrayDeque<>(List.of(fqn));
        while (!q.isEmpty()) {
            String t = q.poll();
            if (!done.add(t)) continue;
            for (Source c : sources.mentioning(null, List.of(Sym.simple(t)))) {
                checkCancelled.run();
                List<Decl> ds = decls(c);
                // Cheap syntactic filter before attributing the file.
                boolean[] may = {c.text.s.contains("new " + Sym.simple(t))};
                Decl.walk(ds, d -> { if (d.isType()) for (String x : d.supers) may[0] |= Sym.simple(x.replaceAll("<.*", "")).equals(Sym.simple(t)); });
                if (!may[0]) continue;
                unit(c).supertypes().forEach((k, v) -> {
                    if (!v.contains(t) || done.contains(k) || out.stream().anyMatch(f -> f.decl.owner.equals(k))) return;
                    Decl d = Decl.type(ds, k);
                    if (d != null) { out.add(new Found(c.path, c.text, d, c)); q.add(k); }
                });
            }
        }
        return out;
    }

    public List<Loc> implementation(Source s, int offset) {
        List<Loc> sp = spring.implementation(s, offset);
        if (sp != null) return sp;
        Ref r = at(s, offset);
        if (r == null) return List.of();
        List<Loc> out = new ArrayList<>();
        if (r.sym().kind() == Kind.TYPE) {
            for (Found f : subtypes(s.scope, r.sym().owner())) out.add(f.loc());
        } else if (r.sym().kind() == Kind.METHOD) {
            for (Found f : implementations(s.scope, r.sym())) out.add(f.loc());
            Found self = find(s.scope, r.sym());
            if (self != null && !self.decl.isAbstract && !self.decl.isType()) out.add(0, self.loc());
        }
        return out.isEmpty() ? definition(s, offset) : out;
    }

    // ---- rename

    public JsonObject prepareRename(Source s, int offset) {
        Ref r = at(s, offset);
        if (r == null) throw new RpcError(-32803, "Nothing to rename here");
        if (r.sym().kind() == Kind.PACKAGE) throw new RpcError(-32803, "Packages cannot be renamed");
        if (r.sym().kind() != Kind.LOCAL) for (Sym y : unit(s).family(r)) {
            if (sources.type(s.scope, y.owner()) == null) throw new RpcError(-32803, y.equals(r.sym()) ? "'" + y.name() + "' is declared in a library" : "'" + y.name() + "' overrides " + y.owner() + " from a library");
        }
        return J.obj("range", s.text.range(r.span()), "placeholder", s.text.sub(r.span()));
    }

    public JsonObject rename(Source s, int offset, String to) {
        prepareRename(s, offset);
        Ref r = at(s, offset);
        Sym c = canon(s.scope, r.sym());
        boolean feature = !r.sym().word().matches("[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}]*");
        if (!feature && !javax.lang.model.SourceVersion.isName(to)) throw new RpcError(-32803, "'" + to + "' is not a valid name");
        // A class and its constructors are renamed together.
        if (r.sym().kind() == Kind.CTOR) { for (Ref x : unit(s).at(offset)) if (x.sym().kind() == Kind.TYPE) r = x; }
        if (r.sym().kind() == Kind.CTOR) r = new Ref(r.span(), Sym.type(r.sym().owner()), r.decl(), r.target(), r.node());
        String oldWord = r.sym().word();
        // When invoked on an accessor call of a property, the new name is an accessor name too.
        String field = c.kind() == Kind.FIELD ? c.name() : null;
        if (field != null && !oldWord.equals(field)) {
            String p = Sym.method("", to, oldWord.startsWith("set") ? List.of("x") : List.of()).property();
            if (p == null && oldWord.startsWith("with") && to.matches("with\\p{Lu}.*")) p = Character.toLowerCase(to.charAt(4)) + to.substring(5);
            if (p == null) throw new RpcError(-32803, "'" + oldWord + "' is generated from property '" + field + "'; use an accessor name");
            to = p;
        }
        Map<Source, TreeMap<Integer, JsonObject>> edits = new LinkedHashMap<>();
        Found lombok = lombokField(s.scope, c);
        for (Hit h : references(s, unit(s), r, true)) {
            String now = h.source.text.sub(h.ref.span()), next = to;
            if (now.equals("new")) continue;
            if (lombok != null) next = Lombok.renamed(now, lombok.decl, to);
            else if (field != null && !now.equals(field)) next = now.replaceAll("(get|is|set).*", "$1") + Sym.capitalize(to);
            else if (field == null && !now.equals(oldWord) && Sym.method("", to, List.of()).property() != null) next = Sym.method("", to, now.equals(oldWord) ? List.of() : r.sym().params()).property();
            edits.computeIfAbsent(h.source, k -> new TreeMap<>()).put(h.ref.span().start(), h.source.text.edit(h.ref.span().start(), h.ref.span().end(), next));
        }
        if (c.kind() == Kind.FIELD) spring.queries(c, to).forEach((m, n) -> {
            Found f = find(null, m);
            Source src = f == null ? null : sources.get(f.path);
            Ref q = src == null ? null : at(src, f.decl.span.start());
            if (q != null) for (Hit h : references(src, unit(src), q, true)) if (h.source.text.sub(h.ref.span()).equals(m.name()))
                edits.computeIfAbsent(h.source, k -> new TreeMap<>()).put(h.ref.span().start(), h.source.text.edit(h.ref.span().start(), h.ref.span().end(), n));
        });
        JsonArray changes = new JsonArray();
        Source moved = null;
        String target = to;
        if (r.sym().kind() == Kind.TYPE) {
            Source d = sources.type(s.scope, r.sym().owner());
            if (d != null && d.base().equals(oldWord)) moved = d;
            if (d != null) for (Decl x : decls(d)) Decl.walk(List.of(x), k -> { // constructors and simple name in declarations
                if (k.kind == Decl.Kind.CTOR && k.name.equals(oldWord)) edits.computeIfAbsent(d, y -> new TreeMap<>()).put(k.span.start(), d.text.edit(k.span.start(), k.span.end(), target));
            });
        }
        spring.rename(c, to).forEach((p, l) -> {
            Source src = sources.get(p);
            if (src == null) changes.add(J.obj("textDocument", J.obj("uri", Uris.of(p), "version", JsonNull.INSTANCE), "edits", l));
            else for (JsonObject e : l) edits.computeIfAbsent(src, k -> new TreeMap<>()).put(src.text.offset(J.sub(J.sub(e, "range"), "start")), e);
        });
        edits.forEach((src, m) -> changes.add(document(src, m.values())));
        if (moved != null) changes.add(J.obj("kind", "rename", "oldUri", Uris.of(moved.path), "newUri", Uris.of(moved.path.resolveSibling(to + moved.path.toString().substring(moved.path.toString().lastIndexOf('.'))))));
        return J.obj("documentChanges", changes);
    }

    static JsonObject document(Source s, Iterable<JsonObject> edits) {
        return J.obj("textDocument", J.obj("uri", Uris.of(s.path), "version", s.open ? s.version : JsonNull.INSTANCE), "edits", J.arr(edits));
    }

    /** Edits that keep packages, names and imports right when a source file is renamed or moved. */
    public JsonObject willRename(Path from, Path to) {
        Source s = sources.get(from);
        if (s == null || !Sources.isSource(to) || s.scope == null) return null;
        Scope sc = project.scopeOf(to);
        String pkg = s.pkg();
        for (Path root : sc == null ? List.<Path>of() : sc.roots()) if (to.startsWith(root)) {
            Path d = root.relativize(to).getParent();
            pkg = d == null ? "" : d.toString().replace('/', '.').replace('\\', '.');
        }
        String base = to.getFileName().toString().replaceAll("\\.\\w+$", "");
        JsonArray changes = new JsonArray();
        String oldFqn = s.pkg().isEmpty() ? s.base() : s.pkg() + "." + s.base(), newFqn = pkg.isEmpty() ? base : pkg + "." + base;
        if (oldFqn.equals(newFqn) || Decl.type(decls(s), oldFqn) == null) return null;
        for (Source c : sources.mentioning(s.scope, List.of(s.base()))) {
            TreeMap<Integer, JsonObject> m = new TreeMap<>();
            boolean uses = false;
            Imports im = new Imports(c.text, c.groovy, c.pkg());
            for (Ref x : unit(c).refs()) if ((x.sym().kind() == Kind.TYPE || x.sym().kind() == Kind.CTOR) && x.sym().owner().equals(oldFqn) && c.text.sub(x.span()).equals(s.base())) {
                uses = true;
                if (!s.base().equals(base)) m.put(x.span().start(), c.text.edit(x.span().start(), x.span().end(), base));
            }
            for (Imports.Import i : im.list) if (i.name().equals(oldFqn)) {
                int a = c.text.s.indexOf(oldFqn, i.start());
                m.subMap(a, a + oldFqn.length()).clear();
                m.put(a, c.text.edit(a, a + oldFqn.length(), newFqn));
                uses = false;
            }
            if (c == s && !pkg.equals(s.pkg())) {
                Matcher pm = Pattern.compile("(?m)^[ \\t]*package[ \\t]+([\\w.]+)").matcher(s.text.s);
                if (pm.find()) m.put(pm.start(1), s.text.edit(pm.start(1), pm.end(1), pkg));
                else if (!pkg.isEmpty()) m.put(0, s.text.edit(0, 0, "package " + pkg + (s.groovy ? "" : ";") + "\n\n"));
                // Former neighbours now need imports.
                Imports moved = new Imports(s.text, s.groovy, pkg);
                Set<String> near = new TreeSet<>();
                for (Ref x : unit(s).refs()) {
                    String o = x.sym().owner();
                    if (x.sym().kind() != Kind.TYPE && x.sym().kind() != Kind.CTOR || o.indexOf('$') > 0 || o.equals(oldFqn) || !o.startsWith(s.pkg() + ".") || o.lastIndexOf('.') != s.pkg().length()) continue;
                    if (s.text.sub(x.span()).equals(Sym.simple(o)) && im.list.stream().noneMatch(i -> i.start() <= x.span().start() && x.span().end() <= i.end())) near.add(o);
                }
                int k = -2;
                for (String o : near) { JsonObject e = moved.add(o); if (e != null) m.put(k--, e); }
            } else if (uses && !pkg.equals(s.pkg()) && !c.pkg().equals(pkg)) {
                JsonObject e = im.add(newFqn);
                if (e != null) m.put(-1, e);
            }
            if (!m.isEmpty()) changes.add(document(c, m.values()));
        }
        return J.obj("documentChanges", changes);
    }

    // ---- hover, symbols

    public JsonObject hover(Source s, int offset) {
        JsonObject sp = spring.hover(s, offset);
        if (sp != null) return sp;
        Ref r = at(s, offset);
        if (r == null) return null;
        Unit u = unit(s);
        StringBuilder sb = new StringBuilder("```" + (s.groovy ? "groovy" : "java") + "\n").append(u.describe(r)).append("\n```");
        String doc = r.sym().kind() == Kind.LOCAL ? "" : doc(s.scope, u.family(r));
        if (!doc.isEmpty()) sb.append("\n\n---\n").append(doc);
        return J.obj("contents", J.obj("kind", "markdown", "value", sb.toString()), "range", s.text.range(r.span()));
    }

    /** Documentation, inherited from overridden methods when missing. */
    public String doc(Scope scope, Collection<Sym> family) {
        for (Sym y : family) {
            Found f = find(scope, y);
            if (f == null || f.decl.doc == null || f.decl.isType() && y.kind() != Kind.TYPE) continue;
            String d = Docs.markdown(f.decl.doc);
            if (!d.isBlank()) return d;
        }
        return "";
    }

    static int symbolKind(Decl d) {
        return switch (d.kind) {
            case CLASS, RECORD -> 5;
            case INTERFACE, ANNOTATION, TRAIT -> 11;
            case ENUM -> 10;
            case METHOD -> 6;
            case FEATURE -> 12;
            case CTOR -> 9;
            case FIELD -> 8;
            case PROPERTY -> 7;
            case CONSTANT -> 22;
        };
    }

    private static JsonObject symbol(Text t, Decl d, Map<String, List<Decl>> generated) {
        JsonArray children = J.arr(d.children, c -> symbol(t, c, generated));
        if (d.isType()) for (Decl g : generated.getOrDefault(d.owner, List.of())) children.add(symbol(t, g, generated));
        return J.obj("name", d.name, "detail", d.detail, "kind", symbolKind(d), "range", t.range(new Span(Math.min(d.full.start(), d.span.start()), Math.max(d.full.end(), d.span.end()))),
                "selectionRange", t.range(d.span), "children", children);
    }

    /** The file's declarations, with the members Lombok generates in Java files that use it. */
    public JsonArray documentSymbols(Source s) {
        List<Decl> ds = decls(s);
        Map<String, List<Decl>> generated = Map.of();
        if (!s.groovy && s.scope != null && !library.contains(s.path) && Lombok.used(s.text.s)) {
            try {
                generated = cafebabe.java.JavaGenerated.of(java.analyze(s), ds, type -> m -> {
                    Decl f = m.kind == Decl.Kind.CTOR ? null : Lombok.field(type, m.sym());
                    return f == null ? null : f.span;
                });
            } catch (RuntimeException | LinkageError e) {
                Log.warn("generated members of " + s.path, e);
            }
        }
        Map<String, List<Decl>> g = generated;
        return J.arr(ds, d -> symbol(s.text, d, g));
    }

    /** References including configuration files that set the property. */
    public JsonArray allReferences(Source s, int offset, boolean declaration) {
        JsonArray out = J.arr(references(s, offset, declaration), h -> h.loc().json());
        Ref r = at(s, offset);
        if (r != null && r.sym().kind() != Kind.LOCAL) out.addAll(J.arr(spring.references(canon(s.scope, r.sym())), Loc::json));
        return out;
    }

    public JsonArray workspaceSymbols(String query) {
        if (query.contains("/")) return spring.symbols(query);
        List<JsonObject> out = new ArrayList<>();
        Items m = new Items(new Text(query), query.length());
        for (Source s : sources.all()) {
            if (s.scope == null || library.contains(s.path)) continue;
            checkCancelled.run();
            Decl.walk(decls(s), d -> {
                if (out.size() < 500 && m.matches(d.name)) out.add(J.obj("name", d.name, "kind", symbolKind(d), "containerName", d.isType() ? s.pkg() : d.owner.replace('$', '.'), "location", new Loc(s.path, s.text, d.span).json()));
            });
        }
        String q = query.toLowerCase(Locale.ROOT);
        out.sort(Comparator.comparingInt(o -> { String n = J.str(o, "name").toLowerCase(Locale.ROOT); return n.equals(q) ? 0 : n.startsWith(q) ? 1 : n.contains(q) ? 2 : 3; }));
        return J.arr(out);
    }

    // ---- diagnostics

    private static final Pattern WORDS = Pattern.compile("[\\p{L}_$][\\p{L}\\p{N}_$]*");

    /** Identifiers used outside import statements, including in comments and interpolated strings. */
    static Set<String> used(Source s) {
        Imports im = new Imports(s.text, s.groovy, s.pkg());
        Set<String> out = new HashSet<>();
        int from = 0;
        for (Imports.Import i : im.list) { words(s.text.s, from, i.start(), out); from = i.end(); }
        words(s.text.s, from, s.text.s.length(), out);
        return out;
    }

    private static void words(String s, int a, int b, Set<String> out) {
        Matcher m = WORDS.matcher(s).region(a, b);
        while (m.find()) out.add(m.group());
    }

    public JsonArray diagnostics(Source s) {
        JsonArray out = new JsonArray();
        if (library.contains(s.path)) return out;
        String level = J.str(settings, "groovyUnresolved", "info");
        for (JsonObject d : unit(s).diagnostics()) {
            if ("unresolved".equals(J.str(d, "code"))) {
                if (J.str(d, "message").contains("#call(")) continue; // "expect x, matcher" and similar DSLs
                if (level.equals("off")) continue;
                d.addProperty("severity", level.equals("error") ? 1 : level.startsWith("warn") ? 2 : level.equals("hint") ? 4 : 3);
            }
            out.add(d);
        }
        Loggers.diagnostics(this, s, out);
        out.addAll(spring.diagnostics(s));
        out.addAll(inspections.diagnostics(s));
        Set<String> used = used(s);
        for (Imports.Import i : new Imports(s.text, s.groovy, s.pkg()).list)
            if (!i.star() && !used.contains(i.simple())) out.add(J.obj("range", s.text.range(i.start(), i.end()), "severity", 4, "source", s.groovy ? "groovy" : "java", "code", "unused.import", "message", "Unused import", "tags", List.of(1)));
        return out;
    }

    // ---- hierarchies

    private JsonObject item(Found f) {
        Decl d = f.decl;
        String pkg = d.owner.substring(0, Math.max(0, d.owner.lastIndexOf('.'))), type = d.owner.substring(pkg.isEmpty() ? 0 : pkg.length() + 1).replace('$', '.');
        String name = d.kind == Decl.Kind.METHOD || d.kind == Decl.Kind.CTOR ? d.name + "(" + String.join(", ", d.params.stream().map(Engine::simpleType).toList()) + ")" : d.name;
        JsonObject data = Items.sym(d.sym());
        data.addProperty("in", d.isType() ? "" : type);
        data.addProperty("pkg", pkg);
        data.addProperty("test", f.source != null && f.source.scope != null && f.source.scope.test);
        data.addProperty("library", library.contains(f.path));
        return J.obj("name", name, "kind", symbolKind(d), "detail", d.isType() ? pkg : d.owner.replace('$', '.'), "uri", Uris.of(f.path), "range", f.text.range(d.full), "selectionRange", f.text.range(d.span), "data", data);
    }

    /** "java.util.Map.Entry<K, V>[]" as "Entry[]". */
    private static String simpleType(String t) {
        int g = t.indexOf('<');
        if (g > 0) t = t.substring(0, g) + t.substring(t.lastIndexOf('>') + 1);
        return Sym.simple(t.trim());
    }

    /** Library files reached from a hierarchy, kept so that going on from them is quick. */
    private final Map<Path, Source> reached = new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Path, Source> e) { return size() > 12; }
    };

    private Source sourceOf(JsonObject item) {
        Path p = Uris.path(J.str(item, "uri"));
        Source s = sources.get(p);
        if (s != null) { if (s.scope == null) s.scope = origin(p); return s; }
        if (!library.contains(p)) return null;
        return reached.computeIfAbsent(p, k -> {
            try { return sources.detached(k, Files.readString(k), origin(k)); } catch (IOException e) { return null; }
        });
    }

    /** The declaration at the cursor, or else the one around it. */
    public JsonArray prepareHierarchy(Source s, int offset, boolean types) {
        Ref r = at(s, offset);
        Found f = null;
        if (r != null && r.sym().kind() != Kind.PACKAGE) {
            String type = types ? typeOf(unit(s), r) : null;
            if (types && type == null && r.sym().kind() != Kind.LOCAL) type = r.sym().owner();
            f = !types ? find(s.scope, r.sym()) : type == null ? null : find(s.scope, Sym.type(type));
        }
        if (f == null) {
            Decl d = enclosing(decls(s), offset);
            if (types && d != null && !d.isType()) d = Decl.type(decls(s), d.owner);
            if (d != null) f = new Found(s.path, s.text, d, s);
        }
        return f == null ? new JsonArray() : J.arr(List.of(item(f)));
    }

    /** The item as it is now, after edits; null if its declaration is gone. */
    public JsonObject hierarchyItem(JsonObject item) {
        Source s = sourceOf(item);
        Sym y = Items.sym(J.sub(item, "data"));
        Found f = find(s == null ? null : s.scope, y);
        // Anything else is a stand-in for a declaration that does not exist any more.
        return f == null || f.decl.isType() != (y.kind() == Kind.TYPE) ? null : item(f);
    }

    private static boolean extendsDirectly(Decl d, String type) {
        return d.supers.stream().anyMatch(x -> Sym.simple(x.replaceAll("<.*", "")).equals(Sym.simple(type)));
    }

    public JsonArray supertypes(JsonObject item) {
        Source s = sourceOf(item);
        JsonArray out = new JsonArray();
        if (s == null) return out;
        String type = Items.sym(J.sub(item, "data")).owner();
        Decl self = Decl.type(decls(s), type);
        if (self == null) return out;
        for (String t : unit(s).supertypes().getOrDefault(type, Set.of())) if (extendsDirectly(self, t)) {
            Found f = find(s.scope, Sym.type(t));
            if (f != null) out.add(item(f));
        }
        return out;
    }

    public JsonArray subtypes(JsonObject item) {
        String type = Items.sym(J.sub(item, "data")).owner();
        return J.arr(subtypes(null, type).stream().filter(f -> extendsDirectly(f.decl, type)).toList(), this::item);
    }

    /** Callers of a method or constructor; for a field or a class, who uses or creates it. */
    public JsonArray incomingCalls(JsonObject item) {
        Source s = sourceOf(item);
        JsonArray out = new JsonArray();
        if (s == null) return out;
        boolean type = Items.sym(J.sub(item, "data")).kind() == Kind.TYPE;
        Map<Decl, List<JsonObject>> by = new LinkedHashMap<>();
        Map<Decl, Found> founds = new HashMap<>();
        for (Hit h : references(s, s.text.offset(J.sub(J.sub(item, "selectionRange"), "start")), false)) {
            if (type && unit(h.source).at(h.ref.span().start()).stream().noneMatch(r -> r.sym().kind() == Kind.CTOR)) continue;
            if (h.source.scope == null || library.contains(h.source.path)) continue;
            Decl d = enclosing(decls(h.source), h.ref.span().start());
            if (d == null) continue;
            founds.put(d, new Found(h.source.path, h.source.text, d, h.source));
            JsonObject at = h.source.text.range(h.ref.span());
            List<JsonObject> l = by.computeIfAbsent(d, k -> new ArrayList<>());
            if (!l.contains(at)) l.add(at);
        }
        by.forEach((d, l) -> out.add(J.obj("from", item(founds.get(d)), "fromRanges", l)));
        return out;
    }

    /** What a method calls; with implementations also the methods that may run in place of an abstract one. */
    public JsonArray outgoingCalls(JsonObject item, boolean implementations) {
        Source s = sourceOf(item);
        JsonArray out = new JsonArray();
        if (s == null) return out;
        Sym y = Items.sym(J.sub(item, "data"));
        int a = s.text.offset(J.sub(J.sub(item, "range"), "start")), b = s.text.offset(J.sub(J.sub(item, "range"), "end"));
        Map<Decl, List<JsonObject>> by = new LinkedHashMap<>();
        Map<Decl, Found> founds = new HashMap<>();
        for (Ref r : unit(s).refs()) {
            if (r.decl() || r.span().start() < a || r.span().end() > b || r.sym().kind() != Kind.METHOD && r.sym().kind() != Kind.CTOR) continue;
            // Creating an object without a constructor of its own runs the initialisers, not all methods.
            if (y.kind() == Kind.TYPE) { Decl in = enclosing(decls(s), r.span().start()); if (in == null || in.isMethod() || !in.owner.equals(y.owner())) continue; }
            checkCancelled.run();
            Found f = find(s.scope, r.sym());
            if (f == null) continue;
            founds.put(f.decl, f);
            JsonObject at = s.text.range(r.span());
            List<JsonObject> l = by.computeIfAbsent(f.decl, k -> new ArrayList<>());
            if (!l.contains(at)) l.add(at);
        }
        by.forEach((d, l) -> out.add(J.obj("to", item(founds.get(d)), "fromRanges", l)));
        if (implementations && y.kind() == Kind.METHOD) {
            Decl self = Decl.find(decls(s), y);
            if (self != null && self.isAbstract) for (Found f : implementations(null, y)) out.add(J.obj("to", item(f), "fromRanges", List.of(), "implementation", true));
        }
        return out;
    }

    /** The methods of project classes that implement or override one. */
    private List<Found> implementations(Scope scope, Sym y) {
        List<Found> out = new ArrayList<>();
        for (Found f : subtypes(scope, y.owner())) {
            Decl m = Decl.find(List.of(f.decl), Sym.method(f.decl.owner, y.name(), y.params()));
            if (m != null && !m.isType() && !m.isAbstract && m.params.size() == y.params().size()) out.add(new Found(f.path, f.text, m, f.source));
        }
        return out;
    }

    /** Innermost member (or type) around an offset. */
    static Decl enclosing(List<Decl> ds, int offset) {
        for (Decl d : ds) if (d.full.has(offset)) { Decl in = enclosing(d.children, offset); return in != null ? in : d; }
        return null;
    }

    // ---- presentation extras

    public static final List<String> TOKEN_TYPES = List.of("class", "interface", "enum", "typeParameter", "parameter", "variable", "property", "enumMember", "method", "annotation", "keyword");
    public static final List<String> TOKEN_MODIFIERS = List.of("declaration", "static", "readonly");

    public JsonObject semanticTokens(Source s) {
        List<int[]> ts = new ArrayList<>();
        Unit u = unit(s);
        int last = -1;
        for (Ref r : u.refs()) {
            if (r.span().start() < last || s.text.sub(r.span()).equals("new")) continue;
            int[] k = kind(r);
            if (k == null) continue;
            ts.add(new int[] {r.span().start(), r.span().end() - r.span().start(), k[0], k[1] | (r.decl() ? 1 : 0)});
            last = r.span().end();
        }
        if (s.groovy) for (Span l : labels(s.text.s)) ts.add(new int[] {l.start(), l.end() - l.start(), 10, 0});
        ts.sort(Comparator.comparingInt(x -> x[0]));
        JsonArray data = new JsonArray();
        int pl = 0, pc = 0;
        for (int[] t : ts) {
            int line = s.text.line(t[0]), col = t[0] - s.text.lineStart(line);
            data.add(line - pl);
            data.add(line == pl ? col - pc : col);
            data.add(t[1]);
            data.add(t[2]);
            data.add(t[3]);
            pl = line;
            pc = col;
        }
        return J.obj("data", data);
    }

    private static final Pattern LABEL = Pattern.compile("(?m)^[ \\t]*(given|setup|when|then|expect|where|cleanup|and|combined|filter)[ \\t]*:(?!:)");

    static List<Span> labels(String s) {
        List<Span> out = new ArrayList<>();
        var m = LABEL.matcher(s);
        while (m.find()) out.add(new Span(m.start(1), m.end(1)));
        return out;
    }

    private static int[] kind(Ref r) {
        boolean st = false, ro = false;
        if (r.target() instanceof Element e) {
            st = e.getModifiers().contains(Modifier.STATIC);
            ro = e.getModifiers().contains(Modifier.FINAL);
            int k = switch (e.getKind()) {
                case CLASS, RECORD, CONSTRUCTOR -> 0;
                case INTERFACE -> 1;
                case ENUM -> 2;
                case ANNOTATION_TYPE -> 9;
                case TYPE_PARAMETER -> 3;
                case PARAMETER -> 4;
                case FIELD, RECORD_COMPONENT -> 6;
                case ENUM_CONSTANT -> 7;
                case METHOD -> 8;
                case PACKAGE, MODULE -> -1;
                default -> 5;
            };
            return k < 0 ? null : new int[] {k, (st ? 2 : 0) | (ro && k >= 5 ? 4 : 0)};
        }
        return GroovyUnit.tokenKind(r);
    }

    public JsonArray inlayHints(Source s, int from, int to) {
        JsonArray out = new JsonArray();
        Unit u = unit(s);
        if (u instanceof GroovyUnit g) g.inlays(from, to, (o, l) -> out.add(hint(s.text, o, l, o > 0 && s.text.word(o) != null)));
        else ((JavaUnit) u).inlays(from, to, (o, l) -> out.add(hint(s.text, o, l, l.startsWith(":"))));
        return out;
    }

    private static JsonObject hint(Text t, int o, String l, boolean type) {
        return J.obj("position", t.pos(o), "label", l, "kind", l.startsWith(":") ? 1 : 2, "paddingRight", !l.startsWith(":"));
    }

    // ---- completion and signatures

    public JsonObject complete(Source s, int offset) {
        JsonObject sp = spring.complete(s, offset);
        if (sp != null) return sp;
        Items it = s.groovy ? groovyCompletion.complete(s, offset) : javaCompletion.complete(s, offset);
        if (s.groovy) for (JsonObject o : it.list) if (J.num(o, "kind", 0) == Items.SNIPPET && o.has("textEdit")) {
            JsonObject e = o.getAsJsonObject("textEdit");
            e.addProperty("newText", Format.labelled(J.str(e, "newText", ""), "\t", settings));
        }
        spring.completeMembers(s, it);
        it.list.sort(Comparator.comparing(o -> J.str(o, "sortText")));
        boolean more = it.list.size() > 300;
        for (JsonObject o : it.list) if (o.has("data")) o.getAsJsonObject("data").addProperty("f", Uris.of(s.path));
        return J.obj("isIncomplete", more || it.incomplete, "items", J.arr(more ? it.list.subList(0, 300) : it.list));
    }

    private static final Set<Integer> IN_EXPRESSIONS = Set.of(Items.METHOD, Items.FIELD, Items.VARIABLE, Items.CLASS, Items.INTERFACE, Items.PROPERTY, Items.ENUM, Items.ENUM_MEMBER, Items.CONSTANT);
    private static final Set<String> LITERALS = Set.of("this", "true", "false", "null", "new", "instanceof", "class", "super");

    /** Completion in an expression that is not part of the file, as if it stood before a line of it: [{word, label, kind, type}]. */
    public JsonArray completeExpression(Source s, int line, String expr, int col) {
        Text old = s.text;
        int at = old.lineStart(statement(old, Math.clamp(line, 0, old.lineCount() - 1), s.groovy));
        boolean parens = col < expr.length() && expr.charAt(col) == '(';
        JsonArray out = new JsonArray();
        try {
            // The rest of the expression does not matter, and half-typed it would only confuse the parser.
            s.text = new Text(old.s.substring(0, at) + expr.substring(0, col) + "\n" + old.s.substring(at));
            Items it = s.groovy ? groovyCompletion.complete(s, at + col) : javaCompletion.complete(s, at + col);
            it.list.sort(Comparator.comparing(o -> J.str(o, "sortText")));
            for (JsonObject o : it.list) {
                int kind = J.num(o, "kind", 0);
                String name = J.str(o, "label"), params = J.str(J.sub(o, "labelDetails"), "detail", "");
                // A class without import could not be evaluated.
                if (o.has("additionalTextEdits") || !IN_EXPRESSIONS.contains(kind) && !LITERALS.contains(name) || out.size() >= 200) continue;
                boolean call = kind == Items.METHOD;
                out.add(J.obj("word", call && !parens ? name + (params.matches("\\(\\s*\\)|") ? "()" : "(") : name, "label", call ? name + params : name, "kind", kind, "type", J.str(J.sub(o, "labelDetails"), "description")));
            }
        } finally {
            s.text = old;
        }
        return out;
    }

    /** The line where the statement around a line starts. */
    private static int statement(Text t, int line, boolean groovy) {
        List<Lexer.Token> ts = Lexer.lex(t.s, groovy).stream().filter(x -> x.type() != Lexer.T.NL && x.type() != Lexer.T.COMMENT).toList();
        for (; line > 0; line--) {
            Lexer.Token before = null, first = null;
            int depth = 0;
            Deque<Integer> open = new ArrayDeque<>();
            for (Lexer.Token x : ts) {
                if (x.start() >= t.lineStart(line)) { first = x; break; }
                before = x;
                if (x.is("{")) { open.push(depth); depth = 0; }
                else if (x.is("}")) depth = open.isEmpty() ? 0 : open.pop();
                else if (x.is("(") || x.is("[")) depth++;
                else if (x.is(")") || x.is("]")) depth--;
            }
            if (before == null || before.is("{") || before.is("}") || before.is(";") || before.is(":")) return line;
            if (!groovy || depth > 0) continue;
            boolean goesOn = first != null && (first.is(".") || first.is("?.") || first.is("?") || first.is(")")) || before.type() == Lexer.T.OP && !before.is(")") && !before.is("]") && !before.is("->") && !before.is("++") && !before.is("--");
            if (!goesOn) return line;
        }
        return line;
    }

    public JsonObject resolveItem(JsonObject item) {
        JsonObject d = J.sub(item, "data");
        if (!d.has("k")) return item;
        Source s = sources.get(Uris.path(J.str(d, "f")));
        Sym y = Items.sym(d);
        Found f = s == null ? null : find(s.scope, y);
        String doc = f == null || f.decl.doc == null || f.decl.isType() && y.kind() != Kind.TYPE ? "" : Docs.markdown(f.decl.doc);
        item.add("documentation", J.obj("kind", "markdown", "value", "*" + y.owner().replace('$', '.') + "*" + (doc.isEmpty() ? "" : "\n\n" + doc)));
        return item;
    }

    public JsonObject signatureHelp(Source s, int offset) {
        List<Lexer.Token> ts = Lexer.lex(s.text.s.substring(0, offset), s.groovy);
        int depth = 0, arg = 0, i = ts.size() - 1;
        for (; i > 0; i--) {
            Lexer.Token t = ts.get(i);
            if (t.is(")") || t.is("]") || t.is("}")) depth++;
            else if (t.is("(") && depth == 0) break;
            else if (t.is("(") || t.is("[") || t.is("{")) { if (--depth < 0) { if (t.is("{")) return null; depth = 0; arg = 0; } }
            else if (t.is(",") && depth == 0) arg++;
            else if (t.is(";") && depth == 0) return null;
        }
        if (i <= 0) return null;
        Lexer.Token open = ts.get(i), name = ts.get(i - 1);
        if (name.is(">")) { int d = 0, k = i - 1; for (; k > 0; k--) { if (ts.get(k).is(">")) d++; else if (ts.get(k).is("<") && --d == 0) break; } name = ts.get(Math.max(0, k - 1)); }
        if (name.type() != Lexer.T.IDENT || Set.of("if", "for", "while", "switch", "catch", "return").contains(name.text())) return null;
        // Neutralise the half-typed arguments so that the call itself parses.
        int line = s.text.line(offset), end = s.text.lineEnd(line), close = -1, d2 = 0;
        for (Lexer.Token t : Lexer.lex(s.text.s.substring(open.start(), end), s.groovy)) { if (t.is("(")) d2++; else if (t.is(")") && --d2 == 0) { close = open.start() + t.end(); break; } }
        String src = s.text.s, patched = src.substring(0, open.end()) + ")" + (close < 0 ? s.groovy ? "" : ";" : "") + src.substring(close < 0 ? end : close);
        List<JsonObject> sigs = new ArrayList<>();
        int at = name.start();
        if (s.groovy) groovy.analyze(s, GroovyAnalyzer.tolerant(s, patched)).overloads(at, (l, ps, y) -> sigs.add(signature(s.scope, l, ps, y)));
        else java.analyze(s, patched, false).overloads(at, (l, ps, y) -> sigs.add(signature(s.scope, l, ps, y)));
        if (sigs.isEmpty()) return null;
        int a = arg;
        sigs.sort(Comparator.comparingInt(o -> o.getAsJsonArray("parameters").size()));
        int active = 0;
        for (int k = sigs.size() - 1; k >= 0; k--) if (sigs.get(k).getAsJsonArray("parameters").size() > a) active = k;
        return J.obj("signatures", sigs, "activeSignature", active, "activeParameter", arg);
    }

    public interface Overload { void accept(String label, List<String> params, Sym sym); }

    private JsonObject signature(Scope scope, String label, List<String> params, Sym y) {
        JsonObject o = J.obj("label", label, "parameters", J.arr(params, p -> J.obj("label", p)));
        String doc = y == null ? "" : doc(scope, List.of(y));
        if (!doc.isEmpty()) o.add("documentation", J.obj("kind", "markdown", "value", doc));
        return o;
    }

    /** Packages rarely wanted in application code. */
    private static final Pattern REMOTE = Pattern.compile("^(jdk|sun|com\\.sun|java\\.awt|javax\\.swing|org\\.codehaus\\.groovy|org\\.apache\\.groovy|org\\.spockframework)\\.|\\.(internal|shaded|impl|shadow)\\.");

    // ---- JavaCompletion.Types

    @Override public void each(Source s, Items items, BiConsumer<String, Integer> f) {
        if (items.prefix.isEmpty() && !items.text.lineText(items.text.line(items.offset)).contains(".")) { items.incomplete = true; return; }
        for (Source x : sources.visible(s.scope)) for (Lexer.Type t : x.outline.types()) if (items.matches(Sym.simple(t.name()))) f.accept(x.fqn(t), 0);
        int[] n = {0};
        boolean path = items.start > 0 && items.text.s.charAt(items.start - 1) == '.';
        library.names(s.scope).forEach((simple, fqns) -> {
            if (!items.matches(simple) || !path && n[0] > 600) return;
            // Short prefixes match thousands of classes: demand a real prefix until three characters are typed.
            if (!path && items.prefix.length() < 3 && !simple.toLowerCase(Locale.ROOT).startsWith(items.prefix.toLowerCase(Locale.ROOT))) { items.incomplete = true; return; }
            for (String q : fqns) if (!q.startsWith("groovyjarjar")) { n[0]++; f.accept(q, REMOTE.matcher(q).find() ? 7 : q.startsWith("java.util.") || q.startsWith("java.lang.") ? 1 : q.startsWith("java.") ? 2 : 4); }
        });
        if (n[0] > 600) items.incomplete = true;
    }

    @Override public Set<String> packages(Source s) {
        Set<String> out = new TreeSet<>(sources.packageNames(s.scope));
        for (List<String> l : library.names(s.scope).values()) for (String c : l) if (c.lastIndexOf('.') > 0) out.add(c.substring(0, c.lastIndexOf('.')));
        return out;
    }

    @Override public int kind(Source s, String binary) {
        Source x = sources.type(s.scope, binary);
        if (x != null) {
            for (Lexer.Type t : x.outline.types()) if (x.fqn(t).equals(binary)) return switch (t.kind()) { case "interface", "trait" -> Items.INTERFACE; case "enum" -> Items.ENUM; default -> Items.CLASS; };
            return Items.CLASS;
        }
        TypeElement e = java.world(s.scope).elements.getTypeElement(binary.replace('$', '.'));
        if (e == null || !e.getModifiers().contains(Modifier.PUBLIC)) return -1;
        return e.getKind() == ElementKind.INTERFACE || e.getKind() == ElementKind.ANNOTATION_TYPE ? Items.INTERFACE : e.getKind() == ElementKind.ENUM ? Items.ENUM : Items.CLASS;
    }

    /** Importable types with the given simple name. */
    public List<String> candidates(Source s, String simple) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (Source x : sources.visible(s.scope)) for (Lexer.Type t : x.outline.types()) if (Sym.simple(t.name()).equals(simple)) out.add(x.fqn(t));
        List<String> lib = new ArrayList<>(library.names(s.scope).getOrDefault(simple, List.of()));
        lib.removeIf(c -> kind(s, c) < 0);
        lib.sort(Comparator.comparingInt((String c) -> c.startsWith("java.util.") ? 0 : c.startsWith("java.") ? 1 : c.contains("internal") || c.contains("shaded") ? 9 : 2).thenComparing(c -> c));
        out.addAll(lib);
        return new ArrayList<>(out);
    }
}
