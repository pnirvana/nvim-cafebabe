package cafebabe.spring;

import cafebabe.Text;
import cafebabe.Text.Span;

import java.nio.file.Path;
import java.util.*;
import java.util.regex.*;

/** Spring configuration files: a tolerant reader for YAML and properties that keeps positions. */
public final class Config {
    /** A key with its value; in YAML the key span covers only the last segment. */
    public record Entry(String key, String value, Span span, Span valueSpan, int doc, boolean group) { }

    private static final Pattern NAME = Pattern.compile("(application|bootstrap)(-([\\w.-]+))?\\.(properties|ya?ml)");

    public final Path path;
    public final Text text;
    public final boolean yaml;
    public final List<Entry> entries;

    public Config(Path path, Text text) {
        this.path = path;
        this.text = text;
        yaml = !path.toString().endsWith(".properties");
        List<Entry> out = new ArrayList<>();
        if (yaml) yaml(text, text.lineCount(), out); else properties(text, out);
        for (int i = 0; i + 1 < out.size(); i++) {
            Entry e = out.get(i);
            if (e.value.isEmpty() && (out.get(i + 1).key.startsWith(e.key + ".") || out.get(i + 1).key.startsWith(e.key + "["))) out.set(i, new Entry(e.key, "", e.span, e.valueSpan, e.doc, true));
        }
        entries = out;
    }

    public static boolean is(Path p) { return NAME.matcher(p.getFileName().toString()).matches(); }

    /** Profile a key belongs to, or null for the default. */
    public String profile(Entry e) {
        for (Entry x : entries) if (x.doc == e.doc && canon(x.key).equals("spring.config.activate.onprofile")) return x.value;
        Matcher m = NAME.matcher(path.getFileName().toString());
        return m.matches() ? m.group(3) : null;
    }

    /** Relaxed form of a property name: case, dashes, underscores and list indexes do not matter. */
    public static String canon(String key) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c == '[') {
                int e = key.indexOf(']', i);
                if (e < 0) break;
                if (!key.substring(i + 1, e).matches("\\d*")) sb.append('.').append(key, i + 1, e);
                i = e;
            } else if (c != '-' && c != '_') sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    public static String kebab(String camel) {
        StringBuilder sb = new StringBuilder();
        for (char c : camel.toCharArray()) {
            if (Character.isUpperCase(c) && !sb.isEmpty() && sb.charAt(sb.length() - 1) != '-') sb.append('-');
            sb.append(c == '_' ? '-' : Character.toLowerCase(c));
        }
        return sb.toString();
    }

    public Entry at(int offset) {
        for (Entry e : entries) if (e.span.has(offset) || e.valueSpan.has(offset) && e.valueSpan.end() > e.valueSpan.start()) return e;
        return null;
    }

    // ---- properties

    private static void properties(Text t, List<Entry> out) {
        int doc = 0;
        for (int l = 0; l < t.lineCount(); l++) {
            String s = t.lineText(l);
            int b = t.lineStart(l), i = 0;
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
            if (i == s.length()) continue;
            if (s.charAt(i) == '#' || s.charAt(i) == '!') { if (s.trim().matches("[#!]---.*")) doc++; continue; }
            int k = i;
            while (i < s.length() && "=: \t".indexOf(s.charAt(i)) < 0) i += s.charAt(i) == '\\' ? 2 : 1;
            i = Math.min(i, s.length());
            int ke = i;
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
            if (i < s.length() && "=:".indexOf(s.charAt(i)) >= 0) i++;
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
            StringBuilder v = new StringBuilder(s.substring(i));
            int end = b + s.length();
            while (v.length() > 0 && v.charAt(v.length() - 1) == '\\' && l + 1 < t.lineCount()) {
                v.setLength(v.length() - 1);
                v.append(t.lineText(++l).stripLeading());
                end = t.lineEnd(l);
            }
            out.add(new Entry(s.substring(k, ke).replace("\\", ""), v.toString(), new Span(b + k, b + ke), new Span(b + i, end), doc, false));
        }
    }

    // ---- YAML

    private static final class Level {
        final int indent;
        final String prefix;
        final boolean item;
        int count;
        Level(int indent, String prefix, boolean item) { this.indent = indent; this.prefix = prefix; this.item = item; }
    }

    private static final Pattern KEY = Pattern.compile("(\"(?:[^\"\\\\]|\\\\.)*\"|'[^']*'|[^\\s#:'\"{\\[&*!|>%@`][^:#]*?|\\[[^\\]]*\\])[ \\t]*:(?=[ \\t]|$)[ \\t]*");

    private static Deque<Level> yaml(Text t, int lines, List<Entry> out) {
        Deque<Level> st = new ArrayDeque<>();
        st.push(new Level(-1, "", false));
        int doc = 0, block = -1;
        for (int l = 0; l < lines; l++) {
            String s = t.lineText(l);
            int b = t.lineStart(l), i = 0;
            while (i < s.length() && s.charAt(i) == ' ') i++;
            if (i == s.length()) continue;
            if (block >= 0) { if (i > block) continue; block = -1; }
            if (s.charAt(i) == '#') continue;
            if (s.startsWith("---") || s.startsWith("...")) {
                doc++;
                while (st.size() > 1) st.pop();
                continue;
            }
            while (i < s.length() && s.charAt(i) == '-' && (i + 1 == s.length() || s.charAt(i + 1) == ' ')) {
                // Items may sit at the same column as the key that holds them.
                while (st.peek().indent > i || st.peek().indent == i && st.peek().item) st.pop();
                Level c = st.peek();
                st.push(new Level(i, c.prefix + "[" + c.count++ + "]", true));
                i++;
                while (i < s.length() && s.charAt(i) == ' ') i++;
            }
            if (i == s.length()) continue;
            Matcher m = KEY.matcher(s).region(i, s.length());
            if (!m.lookingAt()) {
                if (st.peek().item) { Span v = value(s, b, i); out.add(new Entry(st.peek().prefix, scalar(t.sub(v)), new Span(v.start(), v.start()), v, doc, false)); }
                continue;
            }
            while (st.peek().indent >= i) st.pop();
            String raw = m.group(1), k = raw.startsWith("\"") || raw.startsWith("'") ? raw.substring(1, raw.length() - 1) : raw, parent = st.peek().prefix;
            String key = parent.isEmpty() || k.startsWith("[") ? parent + k : parent + "." + k;
            Span v = value(s, b, m.end());
            String text = scalar(t.sub(v));
            if (text.matches("[|>][+-]?\\d?[+-]?")) { block = i; text = "…"; }
            out.add(new Entry(key, text, new Span(b + m.start(1), b + m.end(1)), v, doc, false));
            st.push(new Level(i, key, false));
        }
        return st;
    }

    private static Span value(String s, int base, int from) {
        int e = s.length();
        char q = from < e ? s.charAt(from) : 0;
        if (q == '"' || q == '\'') {
            int c = s.indexOf(q, from + 1);
            if (c > 0) e = c + 1;
        } else for (int i = from; i < s.length(); i++) if (s.charAt(i) == '#' && (i == from || s.charAt(i - 1) == ' ')) { e = i; break; }
        while (e > from && Character.isWhitespace(s.charAt(e - 1))) e--;
        return new Span(base + from, base + Math.max(from, e));
    }

    private static String scalar(String s) {
        return s.length() > 1 && (s.charAt(0) == '"' || s.charAt(0) == '\'') && s.charAt(s.length() - 1) == s.charAt(0) ? s.substring(1, s.length() - 1) : s;
    }

    /** Key under which a new YAML line with this indentation would be nested ("" at the top). */
    public String parent(int line, int indent) {
        Deque<Level> st = yaml(text, line, new ArrayList<>());
        while (st.peek().indent >= indent) st.pop();
        return st.peek().prefix;
    }

    /** Number of the YAML or properties document a line belongs to. */
    public int doc(int line) {
        int d = 0;
        for (int l = 0; l < line; l++) if (text.lineText(l).matches(yaml ? "(---|\\.\\.\\.).*" : "\\s*[#!]---.*")) d++;
        return d;
    }
}
