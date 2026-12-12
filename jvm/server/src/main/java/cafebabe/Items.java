package cafebabe;

import com.google.gson.*;

import java.util.*;

/** Builds completion items. */
public final class Items {
    public static final int METHOD = 2, CTOR = 4, FIELD = 5, VARIABLE = 6, CLASS = 7, INTERFACE = 8, MODULE = 9, PROPERTY = 10, VALUE = 12, ENUM = 13, KEYWORD = 14, SNIPPET = 15, ENUM_MEMBER = 20, CONSTANT = 21;

    public final Text text;
    public final int start, offset;
    public final String prefix;
    public final List<JsonObject> list = new ArrayList<>();
    public boolean incomplete;
    private final Set<String> seen = new HashSet<>();

    public Items(Text t, int offset) {
        text = t;
        this.offset = offset;
        int s = offset;
        while (s > 0 && Character.isJavaIdentifierPart(t.s.charAt(s - 1))) s--;
        start = s;
        prefix = t.s.substring(s, offset);
    }

    /** Case-insensitive subsequence match anchored at the first character; accepts camel humps. */
    public boolean matches(String name) {
        if (prefix.isEmpty()) return true;
        if (name.isEmpty() || Character.toLowerCase(name.charAt(0)) != Character.toLowerCase(prefix.charAt(0))) return name.toLowerCase(Locale.ROOT).contains(prefix.toLowerCase(Locale.ROOT)) && prefix.length() > 2;
        int i = 0;
        for (int k = 0; k < name.length() && i < prefix.length(); k++) if (Character.toLowerCase(name.charAt(k)) == Character.toLowerCase(prefix.charAt(i))) i++;
        return i == prefix.length();
    }

    private int closeness(String name) {
        if (name.equals(prefix)) return 0;
        if (name.startsWith(prefix)) return 1;
        if (name.toLowerCase(Locale.ROOT).startsWith(prefix.toLowerCase(Locale.ROOT))) return 2;
        return 3;
    }

    /** rank: lower sorts first. */
    public JsonObject add(String label, int kind, String params, String type, String insert, boolean snippet, int rank) {
        if (!matches(label) || !seen.add(label + "\0" + params + "\0" + (kind == CLASS || kind == INTERFACE || kind == ENUM ? type : ""))) return new JsonObject();
        JsonObject o = J.obj("label", label, "kind", kind, "labelDetails", J.obj("detail", params, "description", type),
                "sortText", "%d%02d%s".formatted(closeness(label), rank, label.toLowerCase(Locale.ROOT)),
                "filterText", label, "textEdit", text.edit(start, offset, insert));
        if (snippet) o.addProperty("insertTextFormat", 2);
        list.add(o);
        return o;
    }

    public void doc(JsonObject item, Sym s) {
        if (item.has("label") && s != null) item.add("data", sym(s));
    }

    public static JsonObject sym(Sym s) { return J.obj("k", s.kind().name(), "o", s.owner(), "n", s.name(), "p", s.params()); }

    public static Sym sym(JsonObject d) {
        return new Sym(Sym.Kind.valueOf(J.str(d, "k")), J.str(d, "o"), J.str(d, "n"), J.strs(d, "p"), null, 0);
    }

    public static void edits(JsonObject item, JsonObject... extra) {
        JsonArray a = new JsonArray();
        for (JsonObject e : extra) if (e != null) a.add(e);
        if (!a.isEmpty() && item.has("label")) item.add("additionalTextEdits", a);
    }

    /** Call text with parameter placeholders; just a final stop between parentheses that already exist. */
    public String call(String name, List<String> params) {
        if (hasParens()) return escape(name);
        if (params.isEmpty()) return escape(name) + "()$0";
        StringJoiner j = new StringJoiner(", ", escape(name) + "(", ")$0");
        int i = 1;
        for (String p : params) j.add("${" + i++ + ":" + escape(p) + "}");
        return j.toString();
    }

    public boolean hasParens() { return offset < text.s.length() && text.s.charAt(offset) == '('; }

    public static String escape(String s) { return s.replace("\\", "\\\\").replace("$", "\\$").replace("}", "\\}"); }

    /** IntelliJ-style postfix templates on the expression ending at the dot before the cursor. */
    public void postfix(int exprStart, boolean groovy, String type) {
        int dot = start - 1;
        if (exprStart < 0 || dot <= exprStart || dot >= text.s.length() || text.s.charAt(dot) != '.') return;
        String e = text.s.substring(exprStart, dot), x = escape(e), t = groovy ? "" : ";";
        if (e.contains("\n")) return;
        boolean bool = "boolean".equals(type) || "Boolean".equals(type);
        Map<String, String> m = new LinkedHashMap<>();
        m.put("var", (groovy ? "def" : "var") + " ${1:name} = " + x + t + "$0");
        m.put("return", "return " + x + t);
        m.put("null", "if (" + x + " == null) {\n\t$0\n}");
        m.put("nn", "if (" + x + " != null) {\n\t$0\n}");
        m.put("for", groovy ? "for (${1:item} in " + x + ") {\n\t$0\n}" : "for (var ${1:item} : " + x + ") {\n\t$0\n}");
        m.put("sout", groovy ? "println " + x : "System.out.println(" + x + ");");
        m.put("par", "(" + x + ")$0");
        if (bool) { m.put("if", "if (" + x + ") {\n\t$0\n}"); m.put("not", "!" + x); m.put("while", "while (" + x + ") {\n\t$0\n}"); }
        if (groovy) m.put("assert", "assert " + x + "$0"); else m.put("opt", "Optional.ofNullable(" + x + ")$0");
        m.forEach((k, v) -> {
            JsonObject o = add(k, SNIPPET, "", "postfix", v, true, 80);
            edits(o, text.edit(exprStart, dot + 1, ""));
        });
    }
}
