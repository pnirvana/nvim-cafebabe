package cafebabe.spring;

import static cafebabe.Finding.*;

import cafebabe.*;
import cafebabe.Sources.Source;
import cafebabe.Text.*;

import java.util.*;
import java.util.regex.*;

/** Evaluates AspectJ pointcut expressions against the project's beans. */
final class Pointcuts {
    static final Pattern ADVICE = Pattern.compile("Before|After|Around|AfterReturning|AfterThrowing|Pointcut");

    record Advice(Source source, Decl aspect, Decl method, Anno anno, String expression) { }
    record Target(String bean, Source source, Decl type, Decl method, Set<String> supers) { }
    private enum Is { YES, NO, MAYBE }

    private final Engine engine;
    private final Names names;

    Pointcuts(Engine e, Names n) { engine = e; names = n; }

    List<Advice> advices(Source s) {
        List<Advice> out = new ArrayList<>();
        if (!s.text.s.contains("aspectj")) return out;
        Decl.walk(engine.decls(s), d -> {
            if (d.isType()) for (Decl m : d.children) for (String a : m.annotations) if (ADVICE.matcher(a).matches()) {
                Anno x = Names.annotation(s, m, a);
                String e = x == null ? null : names.string(s, d.owner, x.args().containsKey("pointcut") ? x.args().get("pointcut") : x.args().get("value"));
                if (e != null) out.add(new Advice(s, d, m, x, e));
            }
        });
        return out;
    }

    /** null in bad[0] means the expression was understood completely. */
    boolean matches(Advice a, Target t, boolean sure, String[] bad) {
        Is r = new Parser(a, t, bad, 0).all();
        return r == Is.YES || !sure && r == Is.MAYBE;
    }

    private static Is of(boolean b) { return b ? Is.YES : Is.NO; }

    private final class Parser {
        final Advice a;
        final Target t;
        final String[] bad;
        final int depth;
        final String e;
        int i;

        Parser(Advice a, Target t, String[] bad, int depth) { this.a = a; this.t = t; this.bad = bad; this.depth = depth; e = a.expression.replaceAll("\\s+", " ").trim(); }

        Is all() { Is r = or(); if (i < e.length()) fail("Unexpected '" + e.substring(i).trim() + "'"); return r; }

        void fail(String m) { if (bad[0] == null) bad[0] = m; i = e.length(); }
        boolean eat(String s) { while (i < e.length() && e.charAt(i) == ' ') i++; if (!e.startsWith(s, i)) return false; i += s.length(); return true; }

        Is or() { Is r = and(); while (eat("||") || eat("or ")) { Is x = and(); r = r == Is.YES || x == Is.YES ? Is.YES : r == Is.MAYBE || x == Is.MAYBE ? Is.MAYBE : Is.NO; } return r; }
        Is and() { Is r = not(); while (eat("&&") || eat("and ")) { Is x = not(); r = r == Is.NO || x == Is.NO ? Is.NO : r == Is.MAYBE || x == Is.MAYBE ? Is.MAYBE : Is.YES; } return r; }
        Is not() { if (eat("!") || eat("not ")) { Is r = not(); return r == Is.YES ? Is.NO : r == Is.NO ? Is.YES : r; } return atom(); }

        Is atom() {
            if (eat("(")) { Is r = or(); if (!eat(")")) fail("Missing ')'"); return r; }
            Matcher m = Pattern.compile("\\s*(@?[\\w.]+)\\s*\\(").matcher(e).region(i, e.length());
            if (!m.lookingAt()) { fail("Expected a pointcut at '" + e.substring(Math.min(i, e.length())).trim() + "'"); return Is.MAYBE; }
            int from = m.end(), d = 1, k = from;
            for (; k < e.length() && d > 0; k++) d += e.charAt(k) == '(' ? 1 : e.charAt(k) == ')' ? -1 : 0;
            if (d > 0) { fail("Missing ')'"); return Is.MAYBE; }
            i = k;
            String arg = e.substring(from, k - 1).trim();
            return switch (m.group(1)) {
                case "execution" -> execution(arg);
                case "within" -> within(arg);
                case "@annotation" -> of(t.method.annotations.contains(annotation(arg)) );
                case "@within", "@target" -> of(t.type.annotations.contains(annotation(arg)));
                case "bean" -> of(t.bean.matches(arg.replace("*", ".*")));
                case "this", "target", "args", "@args" -> Is.MAYBE;
                default -> named(m.group(1));
            };
        }

        /** Either a type name or a parameter of the advice that has the type. */
        String annotation(String arg) {
            if (!arg.contains(".") && !arg.isEmpty() && Character.isLowerCase(arg.charAt(0))) for (Spring.Param p : Spring.params(a.source, a.method)) if (p.name().equals(arg)) return Sym.simple(Names.raw(p.type()));
            return Sym.simple(arg);
        }

        Is named(String n) {
            String owner = n.contains(".") ? names.project(a.source, a.aspect.owner, n.substring(0, n.lastIndexOf('.'))) : a.aspect.owner, name = n.substring(n.lastIndexOf('.') + 1);
            // Written out in full, the last type segment may be found by its binary name only.
            Source s = owner == null ? null : engine.sources.type(null, owner);
            Decl d = owner == null ? null : names.decl(owner);
            if (d == null) { if (n.contains(".")) return Is.MAYBE; fail("No pointcut named '" + n + "'"); return Is.MAYBE; }
            for (Decl m : d.children) if (m.isMethod() && m.name.equals(name) && m.annotations.contains("Pointcut")) {
                Anno x = Names.annotation(s, m, "Pointcut");
                String ex = x == null ? null : names.string(s, owner, x.args().get("value"));
                return ex == null || ex.isBlank() || depth > 8 ? Is.MAYBE : new Parser(new Advice(s, d, m, x, ex), t, bad, depth + 1).all();
            }
            if (d.supers.isEmpty()) fail("No pointcut named '" + n + "'");
            return Is.MAYBE;
        }

        /** A type pattern, or one with annotations: {@code @Service *}. */
        Is within(String p) {
            Matcher m = Pattern.compile("\\(?\\s*@([\\w.]+)\\s+([\\w.*+]+)\\s*\\)?").matcher(p);
            if (m.matches()) return of(t.type.annotations.contains(Sym.simple(m.group(1))) && (m.group(2).equals("*") || type(m.group(2), false)));
            return p.matches("[\\w.*+$]+") ? of(type(p, false)) : Is.MAYBE;
        }

        boolean type(String p, boolean supers) {
            boolean sub = p.endsWith("+");
            Pattern q = pattern(sub ? p.substring(0, p.length() - 1) : p);
            if (q.matcher(t.type.owner.replace('$', '.')).matches()) return true;
            if (sub || supers) for (String x : t.supers) if (q.matcher(x.replace('$', '.')).matches()) return true;
            return false;
        }

        Is execution(String x) {
            if (x.matches(".*[(!]\\s*@.*|.*\\(.*\\(.*")) return Is.MAYBE; // annotated types and nested patterns
            Matcher m = Pattern.compile("(?:(.*\\S)\\s+)?(\\S+?)\\s*\\((.*)\\)(\\s*throws .*)?").matcher(x);
            if (!m.matches() || m.group(1) == null) { fail("Not a method pattern: '" + x + "'"); return Is.MAYBE; }
            String full = m.group(2), name = full.substring(full.lastIndexOf('.') + 1), in = full.contains(".") ? full.substring(0, full.length() - name.length() - 1) : null;
            if (in != null && in.endsWith(".")) in += ".*"; // "a..*(..)" means methods of any type below a
            String[] left = m.group(1).split("\\s+");
            String ret = left[left.length - 1];
            for (int k = 0; k < left.length - 1; k++) if (left[k].equals("private") || left[k].equals("protected")) return Is.NO;
                else if (left[k].startsWith("@") && !t.method.annotations.contains(Sym.simple(left[k].substring(1)))) return Is.NO;
            if (!t.method.name.matches(name.replace("*", "\\w*"))) return Is.NO;
            if (in != null && !type(in, true)) return Is.NO;
            String is = Settings.returned(t.method);
            boolean neg = ret.startsWith("!"), all = ret.equals("*") || ret.equals("*..*");
            if (!all && pattern(Sym.simple(Names.raw(neg ? ret.substring(1) : ret))).matcher(Sym.simple(Names.raw(is))).matches() == neg) return Is.NO;
            String ps = m.group(3).trim();
            if (ps.equals("..")) return Is.YES;
            List<String> want = ps.isEmpty() ? List.of() : Arrays.asList(ps.split("\\s*,\\s*")), have = t.method.params;
            int k = 0;
            for (String w : want) {
                if (w.equals("..")) return Is.YES;
                if (k >= have.size()) return Is.NO;
                if (!w.equals("*") && !pattern(Sym.simple(Names.raw(w.replace("+", "")))).matcher(Sym.simple(Names.raw(have.get(k)))).matches() && !w.endsWith("+")) return Is.NO;
                k++;
            }
            return of(k == have.size());
        }
    }

    static Pattern pattern(String p) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < p.length(); i++) {
            if (p.startsWith("..", i)) { sb.append("\\.(?:.*\\.)?"); i++; }
            else if (p.charAt(i) == '*') sb.append("[^.]*");
            else sb.append(Pattern.quote(p.substring(i, i + 1)));
        }
        return Pattern.compile(sb.toString());
    }

    /** Package prefixes an expression spells out. */
    static List<String> packages(String e) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("(?<![\\w.@])([a-z_]\\w*(?:\\.[a-z_]\\w*)+)(?=\\.)").matcher(e);
        while (m.find()) out.add(m.group(1));
        return out;
    }
}
