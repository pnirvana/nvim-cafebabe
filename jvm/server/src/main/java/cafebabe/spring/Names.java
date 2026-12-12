package cafebabe.spring;

import cafebabe.*;
import cafebabe.Lexer.*;
import cafebabe.Sources.Source;

import java.util.*;

/** Resolves type names and string constants from source text alone. */
final class Names {
    private final Engine engine;

    Names(Engine e) { engine = e; }

    static String raw(String type) {
        int g = type.indexOf('<');
        return (g < 0 ? type : type.substring(0, g)).replace("...", "").replace("[]", "").trim();
    }

    /** Binary name of a project type as written in a file, or null when it is not from the project. */
    String project(Source s, String owner, String type) {
        String t = raw(type), head = t.contains(".") ? t.substring(0, t.indexOf('.')) : t, rest = t.substring(head.length()).replace('.', '$');
        List<Decl> ds = engine.decls(s);
        for (String o = owner; o != null && !o.isEmpty(); o = o.contains("$") ? o.substring(0, o.lastIndexOf('$')) : null)
            if (Decl.type(ds, o + "$" + head) != null) return o + "$" + head + rest;
        List<String> guess = new ArrayList<>();
        List<Imports.Import> im = new Imports(s.text, s.groovy, s.pkg()).list;
        for (Imports.Import i : im) if (!i.isStatic() && !i.star() && i.simple().equals(head)) guess.add(i.name() + rest);
        guess.add((s.pkg().isEmpty() ? "" : s.pkg() + ".") + head + rest);
        for (Imports.Import i : im) if (!i.isStatic() && i.star()) guess.add(i.name().substring(0, i.name().length() - 1) + head + rest);
        guess.add(t);
        for (String g : guess) {
            // "a.b.Outer.Inner" needs its nested part found.
            for (String n = g; ; ) {
                Source x = engine.sources.type(s.scope, n);
                if (x == null) x = engine.sources.type(null, n);
                if (x != null && Decl.type(engine.decls(x), n) != null) return n;
                int i = n.lastIndexOf('.');
                if (i < 0) break;
                n = n.substring(0, i) + "$" + n.substring(i + 1);
                if (!n.contains(".")) break;
            }
        }
        return null;
    }

    /** Binary name of a library type as written in a file, or null. */
    String library(Source s, String type) {
        String t = raw(type), head = t.contains(".") ? t.substring(0, t.indexOf('.')) : t, rest = t.substring(head.length()).replace('.', '$');
        if (t.isEmpty() || t.matches("[a-z]+")) return null;
        if (Character.isLowerCase(head.charAt(0))) return known(s, t) ? t : null;
        List<Imports.Import> im = new Imports(s.text, s.groovy, s.pkg()).list;
        for (Imports.Import i : im) if (!i.isStatic() && !i.star() && i.simple().equals(head)) {
            String n = i.name() + rest;
            for (; !known(s, n); n = n.substring(0, n.lastIndexOf('.')) + "$" + n.substring(n.lastIndexOf('.') + 1)) if (!n.contains(".") || n.substring(0, n.lastIndexOf('.')).isEmpty()) return null;
            return n;
        }
        for (Imports.Import i : im) if (!i.isStatic() && i.star() && known(s, i.name().substring(0, i.name().length() - 1) + head + rest)) return i.name().substring(0, i.name().length() - 1) + head + rest;
        return null;
    }

    private boolean known(Source s, String n) { return engine.library.names(s.scope).getOrDefault(Sym.simple(n), List.of()).contains(n); }

    Decl decl(String binary) {
        Source x = engine.sources.type(null, binary);
        return x == null ? null : Decl.type(engine.decls(x), binary);
    }

    /** Values of an annotation argument: one string, or each element of an array. Unknown parts become "…". */
    List<String> strings(Source s, String owner, List<Token> ts) {
        if (ts == null || ts.isEmpty()) return List.of();
        if (ts.get(0).is("{") || ts.get(0).is("[")) {
            List<String> out = new ArrayList<>();
            for (List<Token> e : Anno.split(ts.subList(1, Math.max(1, Anno.close(ts, 0))))) out.add(string(s, owner, e, 0));
            return out;
        }
        return List.of(string(s, owner, ts, 0));
    }

    String string(Source s, String owner, List<Token> ts) {
        List<String> l = strings(s, owner, ts);
        return l.isEmpty() ? null : l.get(0);
    }

    private String string(Source s, String owner, List<Token> ts, int depth) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ts.size(); i++) {
            Token t = ts.get(i);
            if (t.type() == T.STRING) sb.append(Anno.unquote(t.text()));
            else if (t.type() == T.IDENT) {
                StringBuilder q = new StringBuilder(t.text());
                while (i + 2 < ts.size() && ts.get(i + 1).is(".") && ts.get(i + 2).type() == T.IDENT) { q.append('.').append(ts.get(i + 2).text()); i += 2; }
                String v = depth > 5 ? null : constant(s, owner, q.toString(), depth);
                sb.append(v == null ? "…" : v);
            } else if (!t.is("+") && !t.is("(") && !t.is(")") && !t.is(",")) sb.append("…");
        }
        return sb.toString();
    }

    private String constant(Source s, String owner, String name, int depth) {
        int d = name.lastIndexOf('.');
        List<String> types = new ArrayList<>();
        String field = name.substring(d + 1);
        if (d > 0) { String t = project(s, owner, name.substring(0, d)); if (t != null) types.add(t); }
        else {
            for (String o = owner; o != null; o = o.contains("$") ? o.substring(0, o.lastIndexOf('$')) : null) types.add(o);
            for (Imports.Import i : new Imports(s.text, s.groovy, s.pkg()).list) if (i.isStatic() && (i.star() || i.simple().equals(field))) {
                String t = project(s, owner, i.name().substring(0, i.name().lastIndexOf('.')));
                if (t != null) types.add(t);
            }
        }
        for (String t : types) {
            Source x = engine.sources.type(null, t);
            Decl c = x == null ? null : Decl.type(engine.decls(x), t);
            if (c == null) continue;
            for (Decl f : c.children) if (f.isVariable() && f.name.equals(field)) {
                List<Token> init = initializer(x, f);
                return init.isEmpty() ? null : string(x, t, init, depth + 1);
            }
        }
        return null;
    }

    static List<Token> initializer(Source s, Decl f) {
        List<Token> ts = Anno.tokens(s.text.s, f.span.end(), Math.max(f.span.end(), f.full.end()), s.groovy);
        if (ts.isEmpty() || !ts.get(0).is("=")) return List.of();
        ts.removeIf(t -> t.is(";"));
        return ts.subList(1, ts.size());
    }

    static List<Anno> annotations(Source s, Decl d) { return Anno.parse(s.text.s, d.full.start(), d.span.start(), s.groovy); }

    static Anno annotation(Source s, Decl d, String name) {
        if (!d.annotations.contains(name)) return null;
        for (Anno a : annotations(s, d)) if (a.name().equals(name)) return a;
        return null;
    }
}
