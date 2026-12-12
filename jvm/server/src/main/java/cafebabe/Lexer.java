package cafebabe;

import java.util.*;

/** Error-tolerant tokenizer shared by Java and Groovy; used where a parser would give up on broken code. */
public final class Lexer {
    public enum T { IDENT, NUMBER, STRING, COMMENT, OP, NL }

    public record Token(T type, int start, int end, String text) {
        public boolean is(String s) { return type != T.STRING && type != T.COMMENT && text.equals(s); }
    }

    public static List<Token> lex(String s, boolean groovy) {
        List<Token> out = new ArrayList<>(s.length() / 5 + 8);
        int i = 0, n = s.length();
        Token prev = null;
        while (i < n) {
            char c = s.charAt(i);
            int b = i;
            T type;
            if (c == '\n') { i++; type = T.NL; }
            else if (Character.isWhitespace(c)) { i++; continue; }
            else if (c == '/' && i + 1 < n && s.charAt(i + 1) == '/' || c == '#' && i == 0 && s.startsWith("#!")) {
                while (i < n && s.charAt(i) != '\n') i++;
                type = T.COMMENT;
            } else if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
                int e = s.indexOf("*/", i + 2);
                i = e < 0 ? n : e + 2;
                type = T.COMMENT;
            } else if (Character.isJavaIdentifierStart(c) && !(groovy && c == '$' && s.startsWith("$/", i))) {
                while (i < n && Character.isJavaIdentifierPart(s.charAt(i))) i++;
                type = T.IDENT;
            } else if (Character.isDigit(c)) {
                i++;
                while (i < n && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_' || s.charAt(i) == '.' && i + 1 < n && Character.isDigit(s.charAt(i + 1)))) i++;
                type = T.NUMBER;
            } else if (c == '"' || c == '\'') {
                String q = s.substring(i, i + 1), q3 = q.repeat(3);
                boolean triple = s.startsWith(q3, i) && (groovy || c == '"');
                i = quoted(s, i + (triple ? 3 : 1), triple ? q3 : q, triple, groovy && c == '"');
                type = T.STRING;
            } else if (groovy && s.startsWith("$/", i)) {
                int e = s.indexOf("/$", i + 2);
                i = e < 0 ? n : e + 2;
                type = T.STRING;
            } else if (groovy && c == '/' && slashyAllowed(prev) && slashyEnd(s, i + 1) > 0) {
                i = slashyEnd(s, i + 1);
                type = T.STRING;
            } else {
                i++;
                for (String op : OPS) if (s.startsWith(op, b)) { i = b + op.length(); break; }
                type = T.OP;
            }
            Token t = new Token(type, b, i, type == T.NL ? "\n" : s.substring(b, i));
            out.add(t);
            if (type != T.COMMENT) prev = t;
        }
        return out;
    }

    private static final String[] OPS = {"<=>", "?.", "*.", "->", "==", "!=", "<=", ">=", "&&", "||", "::", "?:", "++", "--", "<<", ".&", "..", "+=", "-=", "*=", "/="};

    private static int quoted(String s, int i, String q, boolean multiline, boolean interpolate) {
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\\') i += 2;
            else if (interpolate && c == '$' && i + 1 < n && s.charAt(i + 1) == '{') {
                int depth = 0;
                for (; i < n; i++) {
                    char d = s.charAt(i);
                    if (d == '{') depth++;
                    else if (d == '}' && --depth == 0) break;
                    else if (d == '\n' && !multiline) return i;
                }
                i++;
            } else if (s.startsWith(q, i)) return i + q.length();
            else if (c == '\n' && !multiline) return i;
            else i++;
        }
        return n;
    }

    private static boolean slashyAllowed(Token p) {
        if (p == null || p.type == T.NL) return true;
        if (p.type == T.IDENT) return p.text.equals("return") || p.text.equals("in") || p.text.equals("case") || p.text.equals("assert");
        return p.type == T.OP && !p.text.equals(")") && !p.text.equals("]") && !p.text.equals("}");
    }

    private static int slashyEnd(String s, int i) {
        for (; i < s.length() && s.charAt(i) != '\n'; i++) {
            if (s.charAt(i) == '\\') i++;
            else if (s.charAt(i) == '/') return i + 1;
        }
        return -1;
    }

    public record Type(String name, String kind, int start, int end, int depth) { }

    public record Outline(String pkg, List<Type> types) { }

    /** Package and type declarations; nested names use '$'. */
    public static Outline outline(String s, boolean groovy) {
        List<Token> ts = lex(s, groovy);
        ts.removeIf(t -> t.type == T.COMMENT || t.type == T.NL);
        String pkg = "";
        List<Type> types = new ArrayList<>();
        Deque<String> names = new ArrayDeque<>();
        Deque<Integer> depths = new ArrayDeque<>();
        int depth = 0;
        String pending = null;
        for (int i = 0; i < ts.size(); i++) {
            Token t = ts.get(i);
            if (t.type == T.OP) {
                if (t.text.equals("{")) {
                    depth++;
                    if (pending != null) { names.push(pending); depths.push(depth); pending = null; }
                } else if (t.text.equals("}")) {
                    if (!depths.isEmpty() && depths.peek() == depth) { names.pop(); depths.pop(); }
                    depth--;
                }
            } else if (t.type == T.IDENT && i + 1 < ts.size() && ts.get(i + 1).type == T.IDENT && (i == 0 || !ts.get(i - 1).is("."))) {
                switch (t.text) {
                    case "package" -> {
                        if (depth > 0 || !types.isEmpty()) break;
                        StringBuilder sb = new StringBuilder();
                        for (int k = i + 1; k < ts.size() && (ts.get(k).type == T.IDENT && (k == i + 1 || ts.get(k - 1).is(".")) || ts.get(k).is(".")); k++) sb.append(ts.get(k).text);
                        pkg = sb.toString();
                    }
                    case "class", "interface", "enum", "trait", "record" -> {
                        Token name = ts.get(i + 1);
                        if (t.text.equals("record") && !(i + 2 < ts.size() && (ts.get(i + 2).is("(") || ts.get(i + 2).is("<")))) break;
                        if (t.text.equals("trait") && !groovy) break;
                        // Local classes have no index entry: their enclosing braces are not type bodies.
                        if (depth != (depths.isEmpty() ? 0 : depths.peek())) break;
                        String n = names.isEmpty() ? name.text : names.peek() + "$" + name.text;
                        types.add(new Type(n, t.text, name.start, name.end, names.size()));
                        pending = n;
                        i++;
                    }
                    default -> { }
                }
            }
        }
        return new Outline(pkg, types);
    }
}
