package cafebabe;

import cafebabe.Text.Span;

import java.nio.file.Path;
import java.util.List;

/**
 * Language-neutral symbol identity. Types use binary names ('$' for nesting) and methods erased
 * parameter types, so Java and Groovy references to one declaration compare equal.
 */
public record Sym(Kind kind, String owner, String name, List<String> params, Path file, int offset) {
    public enum Kind { PACKAGE, TYPE, CTOR, METHOD, FIELD, LOCAL }

    public static Sym type(String fqn) { return new Sym(Kind.TYPE, fqn, simple(fqn), List.of(), null, 0); }
    public static Sym pkg(String n) { return new Sym(Kind.PACKAGE, n, n.substring(n.lastIndexOf('.') + 1), List.of(), null, 0); }
    public static Sym method(String owner, String name, List<String> params) { return new Sym(name.equals("<init>") ? Kind.CTOR : Kind.METHOD, owner, name, params, null, 0); }
    public static Sym field(String owner, String name) { return new Sym(Kind.FIELD, owner, name, List.of(), null, 0); }
    public static Sym local(Path file, String name, int offset) { return new Sym(Kind.LOCAL, "", name, List.of(), file, offset); }

    public static String simple(String fqn) { return fqn.substring(Math.max(fqn.lastIndexOf('.'), fqn.lastIndexOf('$')) + 1); }

    /** The word that occurs in source code for this symbol. */
    public String word() { return kind == Kind.CTOR ? simple(owner) : name; }

    /** Property name for an accessor-shaped method, or null. */
    public String property() {
        if (kind != Kind.METHOD) return null;
        String p = name.startsWith("is") && params.isEmpty() ? name.substring(2)
                : name.startsWith("get") && params.isEmpty() || name.startsWith("set") && params.size() == 1 ? name.substring(3) : null;
        if (p == null || p.isEmpty() || Character.isLowerCase(p.charAt(0))) return null;
        return p.length() > 1 && Character.isUpperCase(p.charAt(1)) ? p : Character.toLowerCase(p.charAt(0)) + p.substring(1);
    }

    public static String capitalize(String s) { return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1); }

    /** One occurrence of a symbol in a file; target is the compiler's own node for it. */
    public record Ref(Span span, Sym sym, boolean decl, Object target, Object node) { }
}
