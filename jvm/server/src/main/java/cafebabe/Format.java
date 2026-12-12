package cafebabe;

import com.google.gson.*;

import org.eclipse.jdt.core.*;
import org.eclipse.jdt.core.formatter.*;
import org.eclipse.jface.text.IRegion;
import org.eclipse.jface.text.Region;
import org.eclipse.text.edits.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import javax.xml.parsers.DocumentBuilderFactory;

/** Java formatting through Eclipse's formatter library and a small layout engine for Groovy. */
public final class Format {
    private String loadedFrom;
    private Map<String, String> profile;

    /** LSP edits for the range (whole file when end is negative). settings: {profile, profileName, tabSize, insertSpaces}. */
    public JsonArray java(Text t, int start, int end, JsonObject settings, int level) {
        Map<String, String> o = new HashMap<>(options(J.str(settings, "profile"), J.str(settings, "profileName")));
        if (J.str(settings, "profile") == null) {
            o.put(DefaultCodeFormatterConstants.FORMATTER_TAB_CHAR, J.bool(settings, "insertSpaces", true) ? JavaCore.SPACE : JavaCore.TAB);
            o.put(DefaultCodeFormatterConstants.FORMATTER_TAB_SIZE, "" + J.num(settings, "tabSize", 4));
            o.put(DefaultCodeFormatterConstants.FORMATTER_LINE_SPLIT, "" + J.num(settings, "lineLength", 120));
        }
        String v = level <= 0 ? "21" : level < 9 ? "1." + level : "" + Math.min(level, 25);
        o.put(JavaCore.COMPILER_SOURCE, v);
        o.put(JavaCore.COMPILER_COMPLIANCE, v);
        o.put(JavaCore.COMPILER_CODEGEN_TARGET_PLATFORM, v);
        CodeFormatter f = ToolFactory.createCodeFormatter(o, ToolFactory.M_FORMAT_EXISTING);
        IRegion r = end < 0 ? new Region(0, t.s.length()) : new Region(start, end - start);
        TextEdit e = f.format(CodeFormatter.K_COMPILATION_UNIT | CodeFormatter.F_INCLUDE_COMMENTS, t.s, new IRegion[] {r}, 0, t.s.contains("\r\n") ? "\r\n" : "\n");
        JsonArray out = new JsonArray();
        if (e != null) collect(t, e, out);
        return out;
    }

    private static void collect(Text t, TextEdit e, JsonArray out) {
        if (e instanceof ReplaceEdit r) {
            if (!t.s.startsWith(r.getText(), r.getOffset()) || r.getText().length() != r.getLength()) out.add(t.edit(r.getOffset(), r.getExclusiveEnd(), r.getText()));
        } else if (e instanceof InsertEdit i) out.add(t.edit(i.getOffset(), i.getOffset(), i.getText()));
        else if (e instanceof DeleteEdit d) out.add(t.edit(d.getOffset(), d.getExclusiveEnd(), ""));
        for (TextEdit c : e.getChildren()) collect(t, c, out);
    }

    private Map<String, String> options(String file, String name) {
        String key = file + "#" + name;
        if (key.equals(loadedFrom)) return profile;
        Map<String, String> o = new HashMap<>(DefaultCodeFormatterConstants.getEclipseDefaultSettings());
        o.put(DefaultCodeFormatterConstants.FORMATTER_JOIN_WRAPPED_LINES, DefaultCodeFormatterConstants.FALSE);
        o.put(DefaultCodeFormatterConstants.FORMATTER_JOIN_LINES_IN_COMMENTS, DefaultCodeFormatterConstants.FALSE);
        o.put(DefaultCodeFormatterConstants.FORMATTER_COMMENT_FORMAT_JAVADOC_COMMENT, DefaultCodeFormatterConstants.FALSE);
        o.put(DefaultCodeFormatterConstants.FORMATTER_COMMENT_FORMAT_LINE_COMMENT, DefaultCodeFormatterConstants.FALSE);
        o.put(DefaultCodeFormatterConstants.FORMATTER_COMMENT_FORMAT_BLOCK_COMMENT, DefaultCodeFormatterConstants.FALSE);
        if (file != null) {
            try (var in = Files.newInputStream(Path.of(file.replaceFirst("^file://", "")))) {
                DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
                f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                var profiles = f.newDocumentBuilder().parse(in).getElementsByTagName("profile");
                org.w3c.dom.Element pick = null;
                for (int i = 0; i < profiles.getLength(); i++) {
                    var p = (org.w3c.dom.Element) profiles.item(i);
                    if (pick == null || p.getAttribute("name").equals(name)) pick = p;
                }
                if (pick != null) {
                    var s = pick.getElementsByTagName("setting");
                    for (int i = 0; i < s.getLength(); i++) { var x = (org.w3c.dom.Element) s.item(i); o.put(x.getAttribute("id"), x.getAttribute("value")); }
                }
            } catch (Exception e) {
                throw new Rpc.RpcError(-32803, "Cannot read formatter profile " + file + ": " + e.getMessage());
            }
        }
        loadedFrom = key;
        profile = o;
        return o;
    }

    // ---- Groovy

    private static final Set<String> SPACED = Set.of("=", "==", "!=", "&&", "||", "->", "<=>", "+=", "-=", "*=", "/=", "<=", ">=", "?:");
    private static final Set<String> KEYWORDS = Set.of("if", "for", "while", "switch", "catch", "synchronized");

    private static final Set<String> LABELS = Set.of("given", "setup", "when", "then", "expect", "where", "cleanup", "and", "combined", "filter");

    private static boolean label(List<Lexer.Token> ts) { return ts.size() > 1 && ts.get(0).type() == Lexer.T.IDENT && LABELS.contains(ts.get(0).text()) && ts.get(1).is(":"); }

    /** Applies the label setting to generated Spock code whose labels and statements share one level. */
    static String labelled(String code, String unit, JsonObject settings) {
        if (!J.bool(J.sub(J.sub(settings, "format"), "groovy"), "indentLabels", false)) return code;
        StringBuilder sb = new StringBuilder();
        boolean below = false;
        for (String l : code.split("\n", -1)) {
            String x = l.strip();
            boolean label = x.matches("(" + String.join("|", LABELS) + ")\\s*:.*");
            if (x.equals("}")) below = false;
            sb.append(sb.isEmpty() ? "" : "\n").append(below && !label && !x.isEmpty() ? unit : "").append(l);
            below |= label;
        }
        return sb.toString();
    }

    /** Comments directly above a label belong to it. */
    private static boolean aboveLabel(List<List<Lexer.Token>> lines, int i) {
        while (i < lines.size() && !lines.get(i).isEmpty() && lines.get(i).stream().allMatch(k -> k.type() == Lexer.T.COMMENT)) i++;
        return i < lines.size() && label(lines.get(i));
    }

    /** Re-indents, normalises spacing and aligns Spock data tables; never touches strings or comments. options: {indentLabels, alignTables}. */
    public static JsonArray groovy(Text t, int from, int to, int size, boolean spaces, JsonObject options) {
        boolean indentLabels = J.bool(options, "indentLabels", false);
        String unit = spaces ? " ".repeat(size) : "\t";
        List<List<Lexer.Token>> lines = new ArrayList<>();
        int n = t.lineCount();
        for (int i = 0; i < n; i++) lines.add(new ArrayList<>());
        boolean[] frozen = new boolean[n]; // starts inside a multi-line token
        for (Lexer.Token k : Lexer.lex(t.s, true)) {
            if (k.type() == Lexer.T.NL) continue;
            int a = t.line(k.start()), b = t.line(Math.max(k.start(), k.end() - 1));
            lines.get(a).add(k);
            for (int i = a + 1; i <= b; i++) frozen[i] = true;
        }
        String[] out = new String[n];
        Deque<Object[]> open = new ArrayDeque<>(); // {bracket, line, isSwitch, inCase, belowLabel}
        Lexer.Token prev = null;
        for (int i = 0; i < n; i++) {
            List<Lexer.Token> ts = lines.get(i);
            String raw = t.lineText(i);
            if (frozen[i]) {
                out[i] = commentLine(t, i, raw, out);
            } else if (ts.isEmpty()) {
                out[i] = "";
            } else {
                int closers = 0;
                while (closers < ts.size() && closer(ts.get(closers))) closers++;
                List<Object[]> stack = new ArrayList<>(open); // innermost first
                int level = 0, last = -1;
                for (int k = stack.size() - 1; k >= Math.min(closers, stack.size()); k--) {
                    Object[] f = stack.get(k);
                    // Brackets opened on one line indent their content once.
                    if ((int) f[1] != last) level++;
                    last = (int) f[1];
                    if ((boolean) f[2]) {
                        boolean label = ts.get(0).is("case") || ts.get(0).is("default");
                        if ((boolean) f[3] && !(label && k == 0)) level++;
                        if (label && k == 0) f[3] = true;
                    }
                    if ((boolean) f[4] && !(k == 0 && aboveLabel(lines, i))) level++;
                    if (indentLabels && k == 0 && f[0].equals("{") && label(ts) && (prev == null || !prev.is(","))) f[4] = true;
                }
                Lexer.Token first = ts.get(0);
                boolean inBlock = open.isEmpty() || "{".equals(open.peek()[0]);
                boolean continued = closers == 0 && inBlock && (first.is(".") || first.is("?.") || first.is("*.") || first.is("&&") || first.is("||") && !table(ts) || first.is("?") || first.is(":") || first.is("?:")
                        || prev != null && (prev.is("=") || prev.is("&&") || prev.is("||") || prev.is("+") || prev.is(",") || prev.is("?") || prev.is("return") && false));
                out[i] = unit.repeat(Math.max(0, level + (continued ? 1 : 0))) + line(t, ts);
            }
            boolean sw = false;
            for (Lexer.Token k : ts) {
                if (k.is("switch")) sw = true;
                if (k.is("{") || k.is("(") || k.is("[")) { open.push(new Object[] {k.text(), i, k.is("{") && sw, false, false}); if (k.is("{")) sw = false; }
                else if (closer(k) && !open.isEmpty()) open.pop();
                if (k.type() != Lexer.T.COMMENT) prev = k;
            }
        }
        if (J.bool(options, "alignTables", true)) tables(lines, out, frozen);
        JsonArray edits = new JsonArray();
        for (int i = 0; i < n; i++) {
            int s = t.lineStart(i), e = t.lineEnd(i);
            if (to >= 0 && (e < from || s > to)) continue;
            boolean multi = !lines.get(i).isEmpty() && t.line(lines.get(i).get(lines.get(i).size() - 1).end()) > i;
            if (multi) e = lines.get(i).get(lines.get(i).size() - 1).start(); // leave the literal alone
            String now = out[i];
            if (!t.s.substring(s, e).equals(now)) edits.add(t.edit(s, e, now));
        }
        return edits;
    }

    private static String commentLine(Text t, int i, String raw, String[] out) {
        if (!raw.strip().startsWith("*")) return raw;
        int k = i - 1;
        while (k > 0 && out[k] != null && out[k].strip().startsWith("*")) k--;
        if (out[k] == null || !out[k].strip().startsWith("/*")) return raw;
        return out[k].substring(0, out[k].indexOf('/')) + " " + raw.strip();
    }

    private static boolean closer(Lexer.Token k) { return k.is("}") || k.is(")") || k.is("]"); }

    private static String line(Text t, List<Lexer.Token> ts) {
        StringBuilder sb = new StringBuilder();
        Lexer.Token p = null;
        for (Lexer.Token k : ts) {
            if (t.line(k.start()) != t.line(Math.max(k.start(), k.end() - 1))) { // multi-line literal: only what precedes it
                if (p != null) sb.append(t.s, p.end(), k.start());
                return sb.toString();
            }
            if (p != null) {
                String gap = t.s.substring(p.end(), k.start());
                boolean space = !gap.isEmpty();
                if (p.is(",") || p.is(";")) space = true;
                else if (k.is(",") || k.is(";")) space = false;
                else if (SPACED.contains(p.text()) && p.type() == Lexer.T.OP || SPACED.contains(k.text()) && k.type() == Lexer.T.OP) space = true;
                else if (k.is("{") && (p.is(")") || p.type() == Lexer.T.IDENT)) space = true;
                else if (k.is("(") && KEYWORDS.contains(p.text()) && p.type() == Lexer.T.IDENT) space = true;
                else if (p.is("(") || p.is("[") || k.is(")") || k.is("]")) space = false;
                else if (p.is("{") && !k.is("}") || k.is("}") && !p.is("{")) space = true;
                // Keep deliberate alignment only in front of trailing comments.
                sb.append(space ? k.type() == Lexer.T.COMMENT && !gap.isEmpty() ? gap : " " : "");
            }
            sb.append(k.text());
            p = k;
        }
        return sb.toString();
    }

    private static boolean table(List<Lexer.Token> ts) {
        int depth = 0;
        for (Lexer.Token k : ts) {
            if (k.is("(") || k.is("[") || k.is("{")) depth++;
            else if (closer(k)) depth--;
            else if (depth == 0 && k.is("|")) return true;
        }
        return false;
    }

    private static boolean row(List<Lexer.Token> ts) {
        int depth = 0;
        for (Lexer.Token k : ts) {
            if (k.is("(") || k.is("[") || k.is("{")) depth++;
            else if (closer(k)) depth--;
            else if (depth == 0 && (k.is("|") || k.is("||"))) return true;
            if (depth < 0) return false;
        }
        return false;
    }

    /** Aligns columns of consecutive rows inside where: blocks. */
    private static void tables(List<List<Lexer.Token>> lines, String[] out, boolean[] frozen) {
        boolean where = false;
        for (int i = 0; i < out.length; i++) {
            List<Lexer.Token> ts = lines.get(i);
            if (ts.size() >= 2 && ts.get(1).is(":") && ts.get(0).type() == Lexer.T.IDENT) where = ts.get(0).is("where") || where && ts.get(0).is("and");
            else if (ts.size() == 1 && ts.get(0).is("}")) where = false;
            if (!where || frozen[i] || !row(ts)) continue;
            int e = i;
            List<List<String>> rows = new ArrayList<>();
            while (e < out.length && !frozen[e] && row(lines.get(e))) rows.add(split(out[e++]));
            int cols = rows.get(0).size();
            if (rows.stream().allMatch(r -> r.size() == cols)) {
                int[] w = new int[cols];
                for (List<String> r : rows) for (int c = 0; c < cols; c += 2) w[c] = Math.max(w[c], r.get(c).length());
                String indent = out[i].substring(0, out[i].length() - out[i].stripLeading().length());
                for (int r = 0; r < rows.size(); r++) {
                    StringBuilder sb = new StringBuilder(indent);
                    for (int c = 0; c < cols; c++) {
                        String x = rows.get(r).get(c);
                        sb.append(c > 0 ? " " : "").append(x);
                        if (c % 2 == 0 && c < cols - 1) sb.append(" ".repeat(w[c] - x.length()));
                    }
                    out[i + r] = sb.toString().stripTrailing();
                }
            }
            i = e - 1;
        }
    }

    /** Cells and separators alternating. */
    private static List<String> split(String line) {
        List<String> out = new ArrayList<>();
        int depth = 0, from = 0;
        for (Lexer.Token k : Lexer.lex(line, true)) {
            if (k.is("(") || k.is("[") || k.is("{")) depth++;
            else if (closer(k)) depth--;
            else if (depth == 0 && (k.is("|") || k.is("||"))) {
                out.add(line.substring(from, k.start()).strip());
                out.add(k.text());
                from = k.end();
            }
        }
        out.add(line.substring(from).strip());
        return out;
    }
}
