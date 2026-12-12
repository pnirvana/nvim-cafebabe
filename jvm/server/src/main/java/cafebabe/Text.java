package cafebabe;

import com.google.gson.JsonObject;

import java.nio.file.Path;
import java.util.Arrays;

/** Immutable text with offset/position conversion (LSP positions are 0-based UTF-16). */
public final class Text {
    public final String s;
    private int[] lines;

    public Text(String s) { this.s = s; }

    private int[] lines() {
        if (lines == null) {
            int[] l = new int[16];
            int n = 1;
            for (int i = 0; i < s.length(); i++) {
                if (s.charAt(i) != '\n') continue;
                if (n == l.length) l = Arrays.copyOf(l, n * 2);
                l[n++] = i + 1;
            }
            lines = Arrays.copyOf(l, n);
        }
        return lines;
    }

    public int lineCount() { return lines().length; }

    public int line(int offset) {
        int i = Arrays.binarySearch(lines(), offset);
        return i >= 0 ? i : -i - 2;
    }

    public int lineStart(int line) {
        if (line < 0) return 0;
        return line >= lines().length ? s.length() : lines()[line];
    }

    public int lineEnd(int line) {
        int e = line + 1 >= lines().length ? s.length() : lines()[line + 1] - 1;
        return e > lineStart(line) && s.charAt(e - 1) == '\r' ? e - 1 : e;
    }

    public String lineText(int line) { return s.substring(lineStart(line), lineEnd(line)); }

    public int offset(int line, int col) {
        if (line < 0) return 0;
        if (line >= lines().length) return s.length();
        return Math.min(lines()[line] + Math.max(0, col), lineEnd(line));
    }

    public int offset(JsonObject pos) { return offset(pos.get("line").getAsInt(), pos.get("character").getAsInt()); }

    public JsonObject pos(int offset) {
        offset = Math.max(0, Math.min(offset, s.length()));
        int l = line(offset);
        return J.obj("line", l, "character", offset - lines()[l]);
    }

    public JsonObject range(int start, int end) { return J.obj("start", pos(start), "end", pos(Math.max(start, end))); }

    public JsonObject range(Span r) { return range(r.start(), r.end()); }

    public JsonObject edit(int start, int end, String text) { return J.obj("range", range(start, end), "newText", text); }

    public String indentAt(int offset) {
        int b = lineStart(line(offset)), e = b;
        while (e < s.length() && (s.charAt(e) == ' ' || s.charAt(e) == '\t')) e++;
        return s.substring(b, e);
    }

    /** Identifier touching the offset, or null. */
    public Span word(int offset) {
        int a = Math.min(offset, s.length()), b = a;
        while (a > 0 && Character.isJavaIdentifierPart(s.charAt(a - 1))) a--;
        while (b < s.length() && Character.isJavaIdentifierPart(s.charAt(b))) b++;
        return a == b || !Character.isJavaIdentifierStart(s.charAt(a)) ? null : new Span(a, b);
    }

    public String sub(Span r) { return s.substring(r.start(), r.end()); }

    /** Next whole-word occurrence of w at or after from, or -1. */
    public static int find(String s, String w, int from) {
        for (int i = s.indexOf(w, from); i >= 0; i = s.indexOf(w, i + 1)) {
            int e = i + w.length();
            if ((i == 0 || !Character.isJavaIdentifierPart(s.charAt(i - 1))) && (e == s.length() || !Character.isJavaIdentifierPart(s.charAt(e)))) return i;
        }
        return -1;
    }

    public record Span(int start, int end) {
        public boolean has(int o) { return start <= o && o <= end; }
    }

    public record Loc(Path path, Text text, Span span) {
        public JsonObject json() { return J.obj("uri", Uris.of(path), "range", text.range(span)); }
    }
}
