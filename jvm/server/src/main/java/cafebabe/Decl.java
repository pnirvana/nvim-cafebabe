package cafebabe;

import cafebabe.Text.Span;

import java.util.*;

/** A declaration found by parsing alone; drives outlines, definition lookup and test discovery. */
public final class Decl {
    public enum Kind { CLASS, INTERFACE, ENUM, RECORD, ANNOTATION, TRAIT, METHOD, CTOR, FIELD, PROPERTY, CONSTANT, FEATURE }

    public final Kind kind;
    public final String name;
    /** Binary name of the type itself, or of the member's owner. */
    public final String owner;
    public final List<String> params;
    public final Span full, span;
    public String detail = "", doc;
    public Set<String> annotations = Set.of();
    /** Simple or qualified names as written after extends/implements. */
    public List<String> supers = List.of();
    public boolean isStatic, isPrivate, isAbstract;
    public int required;             // parameters without defaults
    public final List<Decl> children = new ArrayList<>();

    public Decl(Kind kind, String name, String owner, List<String> params, Span full, Span span) {
        this.kind = kind;
        this.name = name;
        this.owner = owner;
        this.params = params;
        this.full = full;
        this.span = span == null ? new Span(full.start(), full.start()) : span;
        required = params.size();
    }

    public boolean isType() { return kind.ordinal() <= Kind.TRAIT.ordinal(); }
    public boolean isMethod() { return kind == Kind.METHOD || kind == Kind.CTOR || kind == Kind.FEATURE; }
    public boolean isVariable() { return kind == Kind.FIELD || kind == Kind.PROPERTY || kind == Kind.CONSTANT; }

    public Sym sym() {
        return isType() ? Sym.type(owner) : kind == Kind.CTOR ? Sym.method(owner, "<init>", params) : isMethod() ? Sym.method(owner, name, params) : Sym.field(owner, name);
    }

    public static void walk(List<Decl> ds, java.util.function.Consumer<Decl> f) { for (Decl d : ds) { f.accept(d); walk(d.children, f); } }

    public static Decl type(List<Decl> ds, String fqn) {
        Decl[] r = {null};
        walk(ds, d -> { if (d.isType() && d.owner.equals(fqn) && r[0] == null) r[0] = d; });
        return r[0];
    }

    /** Best declaration for a symbol within one file, or null. */
    public static Decl find(List<Decl> ds, Sym s) {
        Decl t = type(ds, s.owner());
        if (t == null || s.kind() == Sym.Kind.TYPE) return t;
        if (s.kind() == Sym.Kind.FIELD) {
            for (Decl c : t.children) if (c.isVariable() && c.name.equals(s.name())) return c;
            return null;
        }
        Decl best = null;
        int score = -1;
        for (Decl c : t.children) {
            if (!c.isMethod() || (s.kind() == Sym.Kind.CTOR ? c.kind != Kind.CTOR : c.kind == Kind.CTOR || !c.name.equals(s.name()))) continue;
            int n = s.params().size(), sc = 0;
            if (c.params.size() == n) sc = 10;
            else if (n >= c.required && n < c.params.size()) sc = 5;
            for (int i = 0; i < n && i < c.params.size(); i++) if (simple(c.params.get(i)).equals(simple(s.params().get(i)))) sc++;
            if (sc > score) { best = c; score = sc; }
        }
        return best;
    }

    private static String simple(String t) {
        int g = t.indexOf('<');
        if (g > 0) t = t.substring(0, g) + t.substring(t.lastIndexOf('>') + 1);
        return Sym.simple(t.replace("...", "[]").trim());
    }
}
