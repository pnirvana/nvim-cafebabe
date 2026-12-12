package cafebabe;

import com.google.gson.JsonObject;

import java.util.*;
import java.util.regex.*;

/** Import section of a Java or Groovy file, handled textually so it works on broken code. */
public final class Imports {
    private static final Pattern LINE = Pattern.compile("(?m)^[ \\t]*import[ \\t]+(static[ \\t]+)?([\\w.$]+(?:\\.\\*)?)(?:[ \\t]+as[ \\t]+(\\w+))?[ \\t]*;?[ \\t]*(?://.*)?$");
    private static final Set<String> GROOVY_DEFAULTS = Set.of("java.lang", "java.util", "java.io", "java.net", "groovy.lang", "groovy.util");

    public record Import(String name, boolean isStatic, String alias, int start, int end) {
        public String simple() { return alias != null ? alias : Sym.simple(name); }
        public boolean star() { return name.endsWith(".*"); }
    }

    public final List<Import> list = new ArrayList<>();
    private final Text text;
    private final boolean groovy;
    private final String pkg;

    public Imports(Text t, boolean groovy, String pkg) {
        text = t;
        this.groovy = groovy;
        this.pkg = pkg;
        Matcher m = LINE.matcher(t.s);
        while (m.find()) list.add(new Import(m.group(2), m.group(1) != null, m.group(3), m.start(), m.end()));
    }

    private static String outer(String canonical) { return canonical.contains(".") ? canonical.substring(0, canonical.lastIndexOf('.')) : ""; }

    /** Whether the canonical type name is already usable by its simple name. */
    public boolean visible(String canonical) {
        String p = outer(canonical), simple = Sym.simple(canonical);
        if (conflict(canonical)) return false;
        if (p.equals(pkg) || p.equals("java.lang") || groovy && (GROOVY_DEFAULTS.contains(p) || canonical.equals("java.math.BigDecimal") || canonical.equals("java.math.BigInteger"))) return true;
        for (Import i : list) if (!i.isStatic && (i.name.equals(canonical) && i.simple().equals(simple) || i.star() && i.name.equals(p + ".*"))) return true;
        return false;
    }

    /** True when the simple name already means another type. */
    public boolean conflict(String canonical) {
        for (Import i : list) if (!i.isStatic && !i.star() && i.simple().equals(Sym.simple(canonical)) && !i.name.equals(canonical)) return true;
        return false;
    }

    /** Edit adding the import, or null when none is needed. */
    public JsonObject add(String canonical) {
        if (visible(canonical) || conflict(canonical) || outer(canonical).isEmpty()) return null;
        return insert("import " + canonical + (groovy ? "" : ";"), false);
    }

    public JsonObject addStatic(String owner, String member) {
        for (Import i : list) if (i.isStatic && (i.name.equals(owner + "." + member) || i.name.equals(owner + ".*"))) return null;
        return insert("import static " + owner + "." + member + (groovy ? "" : ";"), true);
    }

    private JsonObject insert(String line, boolean isStatic) {
        Import after = null;
        for (Import i : list) if (i.isStatic == isStatic && (after == null || line(i).compareTo(line) < 0)) after = i;
        if (after != null && line(after).compareTo(line) > 0) { // sorts before everything of its kind
            int b = text.lineStart(text.line(after.start));
            return text.edit(b, b, line + "\n");
        }
        if (after == null && !list.isEmpty()) {
            if (isStatic) { int b = text.lineStart(text.line(list.get(0).start)); return text.edit(b, b, line + "\n\n"); }
            after = list.get(list.size() - 1);
            return text.edit(after.end, after.end, "\n\n" + line);
        }
        if (after != null) return text.edit(after.end, after.end, "\n" + line);
        Matcher m = Pattern.compile("(?m)^[ \\t]*package[ \\t]+[\\w.]+[ \\t]*;?").matcher(text.s);
        if (m.find()) return text.edit(m.end(), m.end(), "\n\n" + line);
        return text.edit(0, 0, line + "\n\n");
    }

    private String line(Import i) { return "import " + (i.isStatic ? "static " : "") + i.name + (groovy ? "" : ";"); }

    /**
     * Rewrites the import block: drops unused entries, adds the given ones, sorts with java, javax/jakarta,
     * third-party and static groups. Returns null when nothing changes.
     */
    public JsonObject organize(Set<String> usedSimpleNames, Collection<String> extra) {
        if (list.isEmpty() && extra.isEmpty()) return null;
        TreeSet<String> plain = new TreeSet<>(), statics = new TreeSet<>();
        for (Import i : list) {
            if (!i.star() && !usedSimpleNames.contains(i.simple())) continue;
            String s = i.name + (i.alias != null ? " as " + i.alias : "");
            if (!i.isStatic && i.alias == null && !i.star() && outer(i.name).equals(pkg)) continue;
            (i.isStatic ? statics : plain).add(s);
        }
        plain.addAll(extra);
        StringBuilder sb = new StringBuilder();
        List<List<String>> groups = List.of(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        for (String p : plain) groups.get(p.startsWith("java.") ? 0 : p.startsWith("javax.") || p.startsWith("jakarta.") ? 1 : 2).add(p);
        String end = groovy ? "\n" : ";\n";
        for (String s : statics) sb.append("import static ").append(s).append(end);
        for (List<String> g : groups) {
            if (g.isEmpty()) continue;
            if (!sb.isEmpty()) sb.append('\n');
            for (String s : g) sb.append("import ").append(s).append(end);
        }
        if (list.isEmpty()) return insert(sb.toString().stripTrailing(), false);
        int a = list.get(0).start, b = list.get(list.size() - 1).end;
        String now = sb.toString().stripTrailing();
        if (now.isEmpty()) while (b < text.s.length() && text.s.charAt(b) == '\n') b++;
        return now.equals(text.s.substring(a, b)) ? null : text.edit(a, b, now);
    }
}
