package cafebabe;

import cafebabe.Lexer.*;

import java.util.*;

/** An annotation as written in the source; works on tokens, so it covers Java and Groovy and unfinished code. */
public record Anno(String name, Map<String, List<Token>> args, int start, int end) {
    /** Annotations between two offsets, outside any brackets. */
    public static List<Anno> parse(String s, int from, int to, boolean groovy) {
        List<Anno> out = new ArrayList<>();
        if (from < 0 || to <= from) return out;
        List<Token> ts = tokens(s, from, to, groovy);
        int depth = 0;
        for (int i = 0; i < ts.size(); i++) {
            Token t = ts.get(i);
            if (opens(t)) depth++;
            else if (closes(t)) depth--;
            if (depth != 0 || !t.is("@") || i + 1 >= ts.size() || ts.get(i + 1).type() != T.IDENT || ts.get(i + 1).is("interface")) continue;
            int k = i + 1;
            while (k + 2 < ts.size() && ts.get(k + 1).is(".") && ts.get(k + 2).type() == T.IDENT) k += 2;
            String name = ts.get(k).text();
            Map<String, List<Token>> args = new LinkedHashMap<>();
            int end = ts.get(k).end();
            if (k + 1 < ts.size() && ts.get(k + 1).is("(")) {
                int c = close(ts, k + 1);
                for (List<Token> a : split(ts.subList(k + 2, c))) {
                    if (a.size() > 2 && a.get(0).type() == T.IDENT && a.get(1).is("=")) args.put(a.get(0).text(), a.subList(2, a.size()));
                    else if (!a.isEmpty()) args.put("value", a);
                }
                k = c;
                end = c < ts.size() ? ts.get(c).end() : to;
            }
            out.add(new Anno(name, args, t.start(), end));
            i = k;
        }
        return out;
    }

    /** Significant tokens of a region, with offsets into the whole text. */
    public static List<Token> tokens(String s, int from, int to, boolean groovy) {
        List<Token> out = new ArrayList<>();
        for (Token t : Lexer.lex(s.substring(from, Math.min(to, s.length())), groovy))
            if (t.type() != T.COMMENT && t.type() != T.NL) out.add(new Token(t.type(), t.start() + from, t.end() + from, t.text()));
        return out;
    }

    private static boolean opens(Token t) { return t.is("(") || t.is("{") || t.is("["); }
    private static boolean closes(Token t) { return t.is(")") || t.is("}") || t.is("]"); }

    /** Index of the bracket closing the one at i, or the size of the list. */
    public static int close(List<Token> ts, int i) {
        int d = 0;
        for (; i < ts.size(); i++) if (opens(ts.get(i))) d++; else if (closes(ts.get(i)) && --d == 0) return i;
        return ts.size();
    }

    /** Splits at commas outside brackets and type arguments. */
    public static List<List<Token>> split(List<Token> ts) {
        List<List<Token>> out = new ArrayList<>();
        int d = 0, a = 0;
        for (int i = 0; i < ts.size(); i++) {
            Token t = ts.get(i);
            if (opens(t) || t.is("<")) d++;
            else if (closes(t) || t.is(">")) d--;
            else if (t.is(",") && d == 0) { out.add(ts.subList(a, i)); a = i + 1; }
        }
        if (a < ts.size()) out.add(ts.subList(a, ts.size()));
        return out;
    }

    /** Content of a string literal token without quotes and simple escapes. */
    public static String unquote(String t) {
        int q = t.length() >= 6 && (t.startsWith("\"\"\"") || t.startsWith("'''")) ? 3 : 1;
        if (t.length() < 2 * q) return "";
        return t.substring(q, t.length() - q).replaceAll("\\\\([\"'$\\\\])", "$1");
    }
}
