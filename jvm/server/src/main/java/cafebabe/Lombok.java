package cafebabe;

import java.util.*;

/** Maps members Lombok generates back to the field they come from. */
final class Lombok {
    private static final String[] PREFIXES = {"get", "is", "set", "with", "clear"};

    static boolean used(String text) { return text.contains("lombok."); }

    /** Lombok drops the "is" of boolean fields named isXyz. */
    private static String base(Decl f) {
        return f.name.length() > 2 && f.name.startsWith("is") && Character.isUpperCase(f.name.charAt(2)) && f.detail.equals("boolean")
                ? Character.toLowerCase(f.name.charAt(2)) + f.name.substring(3) : f.name;
    }

    /** Name of the builder method adding one element, or null. */
    static String singular(String n) {
        if (n.endsWith("ies") && n.length() > 4) return n.substring(0, n.length() - 3) + "y";
        if (n.matches(".*(s|x|ch|sh)es")) return n.substring(0, n.length() - 2);
        return n.endsWith("s") && n.length() > 1 && !n.endsWith("ss") ? n.substring(0, n.length() - 1) : null;
    }

    /** Every name under which the field may be generated. */
    static Set<String> names(Decl f) {
        Set<String> out = new LinkedHashSet<>(List.of(f.name));
        for (String p : PREFIXES) { out.add(p + Sym.capitalize(f.name)); out.add(p + Sym.capitalize(base(f))); }
        if (f.annotations.contains("Singular") && singular(f.name) != null) out.add(singular(f.name));
        return out;
    }

    /** Field behind a generated member of the type itself or of its builder. */
    static Decl field(Decl type, Sym s) {
        for (Decl f : type.children) if (f.isVariable() && names(f).contains(s.name())) return f;
        return null;
    }

    /** What an occurrence becomes when its field gets a new name. */
    static String renamed(String now, Decl f, String to) {
        if (now.equals(f.name)) return to;
        String b = base(f), n = !b.equals(f.name) && to.matches("is\\p{Lu}.*") ? Character.toLowerCase(to.charAt(2)) + to.substring(3) : to;
        for (String p : PREFIXES) if (now.equals(p + Sym.capitalize(f.name)) || now.equals(p + Sym.capitalize(b))) return p + Sym.capitalize(n);
        return singular(to) == null ? to : singular(to);
    }
}
