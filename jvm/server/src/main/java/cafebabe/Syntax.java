package cafebabe;

import cafebabe.Lexer.*;
import cafebabe.Sources.Source;

import com.sun.source.util.JavacTask;

import java.io.*;
import java.net.URI;
import java.util.*;
import java.util.regex.*;

import javax.tools.*;

import org.codehaus.groovy.control.*;
import org.codehaus.groovy.control.messages.SyntaxErrorMessage;

/** Fixes for a missing semicolon, bracket, brace or quote. Each is tried out first. */
final class Syntax {
    private static final Pattern EXPECTED = Pattern.compile("'([;)\\]}({,])'(?:,)?(?: or '([;)\\]}({,])')? expected|^Missing '([)\\]}])'");

    private final Source s;
    private final String t;

    Syntax(Source s) { this.s = s; t = s.text.s; }

    /** The edit for an error at an offset, or null. */
    Finding.Fix fix(String code, String msg, int at) {
        if (s.groovy ? !code.equals("syntax") : !code.startsWith("compiler.err.")) return null;
        List<Finding.Edit> tries = new ArrayList<>();
        int line = s.text.line(at), from = s.text.lineStart(line), to = s.text.lineEnd(line);
        int end = code(from, to);
        Matcher m = EXPECTED.matcher(msg);
        if (m.find()) for (int g = 1; g <= 3; g++) if (m.group(g) != null && !m.group(g).equals(",")) {
            insert(tries, at, m.group(g));
            if (s.groovy) insert(tries, end, m.group(g));
        }
        if (msg.contains("unclosed string") || msg.contains("unclosed character") || s.groovy) {
            int stop = end;
            while (stop > from && ";), \t".indexOf(t.charAt(stop - 1)) >= 0) stop--;
            for (String q : msg.contains("character") ? List.of("'") : s.groovy ? List.of("'", "\"") : List.of("\"")) if (t.substring(from, to).contains(q)) { insert(tries, stop, q); insert(tries, end, q); }
        }
        if (s.groovy) for (int l = line; l >= Math.max(0, line - 3); l--) { // often noticed some lines further down only
            int a = s.text.lineStart(l), b = code(a, s.text.lineEnd(l));
            for (String c : new String[] {")", "]"}) {
                if (t.substring(a, b).endsWith("{")) { int k = b - 1; while (k > a && t.charAt(k - 1) == ' ') k--; insert(tries, k, c); }
                insert(tries, b, c);
            }
        }
        if (msg.contains("end of file") || s.groovy) brace(tries);
        long[] before = errors(t);
        if (before[0] == 0) return null;
        for (Finding.Edit e : tries) {
            long[] after = errors(t.substring(0, e.start()) + e.text() + t.substring(e.end()));
            if (after[0] < before[0] || s.groovy && after[1] > before[1]) return new Finding.Fix("Insert missing '" + e.text().strip() + "'", e);
        }
        return null;
    }

    private static void insert(List<Finding.Edit> out, int at, String x) { out.add(new Finding.Edit(at, at, x)); }

    /** End of a line without trailing space and line comment. */
    private int code(int from, int to) {
        for (Token k : Lexer.lex(t.substring(from, to), s.groovy)) if (k.type() == T.COMMENT && k.text().startsWith("//")) { to = from + k.start(); break; }
        while (to > from && Character.isWhitespace(t.charAt(to - 1))) to--;
        return to;
    }

    /** Where indentation says that a block should have ended, else the end of the file. */
    private void brace(List<Finding.Edit> out) {
        Deque<String> open = new ArrayDeque<>();
        int last = -1;
        for (Token k : Lexer.lex(t, s.groovy)) {
            if (k.type() == T.NL || k.type() == T.COMMENT) continue;
            int l = s.text.line(k.start()), a = s.text.lineStart(l);
            String in = s.text.indentAt(a);
            boolean first = l != last;
            last = l;
            if (first && !open.isEmpty()) {
                int want = open.peek().length();
                if (in.length() < want || in.length() == want && !k.is("}") && !k.is(")")) { out.add(new Finding.Edit(a, a, open.peek() + "}\n")); break; }
            }
            if (k.is("{")) open.push(in);
            else if (k.is("}") && !open.isEmpty()) open.pop();
        }
        out.add(new Finding.Edit(t.length(), t.length(), (t.endsWith("\n") ? "" : "\n") + "}\n"));
    }

    /** Number of syntax errors, and the line of the first. */
    private long[] errors(String text) {
        long[] out = {0, Long.MAX_VALUE};
        if (!s.groovy) {
            JavacTask task = (JavacTask) ToolProvider.getSystemJavaCompiler().getTask(new PrintWriter(Writer.nullWriter()), null,
                    d -> { if (d.getKind() == Diagnostic.Kind.ERROR) { out[0]++; out[1] = Math.min(out[1], d.getLineNumber()); } }, List.of("-proc:none"), null,
                    List.of(new SimpleJavaFileObject(URI.create("mem:///A.java"), JavaFileObject.Kind.SOURCE) { @Override public CharSequence getCharContent(boolean i) { return text; } }));
            try { task.parse(); } catch (IOException | RuntimeException e) { out[0]++; }
            return out;
        }
        CompilationUnit u = new CompilationUnit();
        u.addSource("A.groovy", text);
        try { u.compile(Phases.CONVERSION); } catch (CompilationFailedException e) {
            var l = u.getErrorCollector().getErrors();
            out[0] = l == null ? 1 : l.size();
            if (l != null) for (var x : l) if (x instanceof SyntaxErrorMessage y) out[1] = Math.min(out[1], y.getCause().getLine());
        }
        return out;
    }
}
