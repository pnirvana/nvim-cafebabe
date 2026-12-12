package cafebabe.groovy;

import static cafebabe.Finding.*;

import cafebabe.*;
import cafebabe.Finding.*;
import cafebabe.Sources.Source;
import cafebabe.Sym.Ref;
import cafebabe.Text.Span;

import org.codehaus.groovy.ast.*;
import org.codehaus.groovy.ast.expr.*;
import org.codehaus.groovy.ast.stmt.*;
import org.codehaus.groovy.control.SourceUnit;
import org.codehaus.groovy.syntax.Types;

import java.util.*;
import java.util.regex.Pattern;

/** Inspections for Groovy code and Spock specifications. */
public final class GroovyInspections extends ClassCodeVisitorSupport {
    private static final Set<String> BLOCKS = Set.of("given", "setup", "when", "then", "expect", "where", "cleanup", "filter");
    private static final Set<Integer> COMPARISONS = Set.of(Types.COMPARE_EQUAL, Types.COMPARE_NOT_EQUAL, Types.COMPARE_LESS_THAN, Types.COMPARE_LESS_THAN_EQUAL, Types.COMPARE_GREATER_THAN, Types.COMPARE_GREATER_THAN_EQUAL, Types.COMPARE_IDENTICAL, Types.COMPARE_NOT_IDENTICAL, Types.MATCH_REGEX);

    private final GroovyUnit u;
    private final String s;
    private final List<Finding> out = new ArrayList<>();

    public GroovyInspections(GroovyUnit u, Source source) { this.u = u; s = u.text.s; }

    @Override protected SourceUnit getSourceUnit() { return u.sourceUnit; }

    public List<Finding> run() {
        if (u.module == null || !u.syntaxErrors.isEmpty()) return out;
        for (ClassNode c : new ArrayList<>(u.module.getClasses())) {
            if (c.getOuterClass() == null || !(c instanceof InnerClassNode i && i.isAnonymous())) privates(c);
            visitClass(c);
        }
        Map<Sym, Integer> uses = new HashMap<>();
        for (Ref r : u.refs()) if (!r.decl()) uses.merge(r.sym(), 1, Integer::sum);
        for (Ref r : u.refs()) {
            if (!r.decl() || r.sym().kind() != Sym.Kind.LOCAL || !(r.target() instanceof VariableExpression) || uses.containsKey(r.sym())) continue;
            String n = r.sym().name(), line = u.text.lineText(u.text.line(r.span().start()));
            if (n.matches("ignore.*|_+|unused.*") || line.matches("\\s*(def|final)\\s*\\(.*")) continue;
            out.add(new Finding(r.span(), "unused", HINT, "Variable '" + n + "' is never used"));
        }
        return out;
    }

    private String src(ASTNode n) { Span x = u.span(n); return x == null ? "" : s.substring(x.start(), x.end()).strip(); }

    /** End without trailing space, which Groovy counts as part of a node. */
    private int end(ASTNode n) { int e = u.span(n).end(); while (e > 0 && Character.isWhitespace(s.charAt(e - 1))) e--; return e; }

    private void add(ASTNode n, String id, int severity, String message, Fix... fixes) {
        Span x = u.span(n);
        if (x == null || x.start() == x.end()) return;
        int e = x.end();
        while (e > x.start() && Character.isWhitespace(s.charAt(e - 1))) e--;
        out.add(new Finding(new Span(x.start(), e), id, severity, message, fixes));
    }

    private static int words(String text, String w) { int n = 0; for (int i = Text.find(text, w, 0); i >= 0; i = Text.find(text, w, i + 1)) n++; return n; }

    /** Dynamic access makes anything but a complete absence of the name uncertain. */
    private void privates(ClassNode c) {
        for (MethodNode m : c.getMethods()) if (m.isPrivate() && !m.isSynthetic() && m.getAnnotations().isEmpty() && m.getLineNumber() > 0 && GroovyDecls.isIdentifier(m.getName()) && words(s, m.getName()) == 1)
            out.add(new Finding(GroovyDecls.name(u.text, m, m.getName()), "unused", HINT, "Private method '" + m.getName() + "' is never used"));
        for (FieldNode f : c.getFields()) if (f.isPrivate() && !f.isSynthetic() && f.getAnnotations().isEmpty() && f.getLineNumber() > 0 && words(s, f.getName()) == 1 && c.getProperty(f.getName()) == null && c.getAnnotations().isEmpty() && GroovyDecls.name(u.text, f, f.getName()) != null)
            out.add(new Finding(GroovyDecls.name(u.text, f, f.getName()), "unused", HINT, "Private field '" + f.getName() + "' is never used"));
    }

    // ---- Groovy

    @Override public void visitMethodCallExpression(MethodCallExpression c) {
        super.visitMethodCallExpression(c);
        if ("equals".equals(c.getMethodAsString()) && !c.isImplicitThis() && !c.isSafe() && c.getArguments() instanceof TupleExpression a && a.getExpressions().size() == 1 && !src(c.getObjectExpression()).equals("super") && u.span(c.getObjectExpression()) != null) {
            Expression x = a.getExpression(0);
            if (x instanceof MapExpression || x instanceof SpreadExpression || src(x).isEmpty()) return;
            boolean simple = x instanceof VariableExpression || x instanceof ConstantExpression || x instanceof GStringExpression || x instanceof PropertyExpression || x instanceof MethodCallExpression;
            int before = u.span(c).start();
            boolean negated = before > 0 && s.charAt(before - 1) == '!';
            // Only what lies between the operands is touched: spans may include surrounding parentheses.
            int from = end(c.getObjectExpression()), arg = u.span(x).start(), close = end(x);
            if (simple && !negated && s.substring(from, arg).matches("\\s*\\.\\s*equals\\s*\\(\\s*") && close < s.length() && s.charAt(close) == ')')
                add(c, "ChangeToOperator", HINT, "'equals()' can be written as '=='", new Fix("Replace with '=='", new Edit(from, arg, " == "), new Edit(close, close + 1, "")));
        }
    }

    @Override public void visitTernaryExpression(TernaryExpression t) {
        super.visitTernaryExpression(t);
        if (t instanceof ElvisOperatorExpression) return;
        String c = src(t.getBooleanExpression()), a = src(t.getTrueExpression());
        if (!c.isEmpty() && c.equals(a) && c.matches("[\\w.]+") && !src(t.getFalseExpression()).isEmpty()) add(t, "GroovyConditionalCanBeElvis", HINT, "Can be written with '?:'", new Fix("Replace with '?:'", new Edit(end(t.getBooleanExpression()), u.span(t.getFalseExpression()).start(), " ?: ")));
    }

    // ---- Spock

    @Override public void visitMethod(MethodNode m) {
        super.visitMethod(m);
        boolean spec = Members.hierarchy(m.getDeclaringClass()).stream().anyMatch(c -> c.getName().equals("spock.lang.Specification"));
        if (!spec || !(m.getCode() instanceof BlockStatement body)) return;
        String block = null;
        Statement when = null;
        boolean feature = false;
        for (Statement st : body.getStatements()) {
            String label = null;
            List<String> ls = st.getStatementLabels();
            if (ls != null) for (String l : ls) if (BLOCKS.contains(l)) label = l; // "and" continues the block
            if (label != null) {
                feature = true;
                if ("when".equals(block) && !label.equals("then")) missingThen(when);
                block = label;
                when = st;
            }
            Expression e = st instanceof ExpressionStatement x ? x.getExpression() : st instanceof ReturnStatement r ? r.getExpression() : null;
            if (block == null || e == null) continue;
            if (Set.of("then", "expect").contains(block) && e instanceof BinaryExpression b && !(e instanceof DeclarationExpression) && b.getOperation().getType() == Types.ASSIGN) {
                Span op = b.getOperation().getStartLine() > 0 ? new Span(u.text.offset(b.getOperation().getStartLine() - 1, b.getOperation().getStartColumn() - 1), 0) : null;
                boolean ok = op != null && op.start() < s.length() && s.charAt(op.start()) == '=';
                add(e, "SpockAssignmentInCondition", ERROR, "Assignment in '" + block + ":', where a condition is expected", ok ? new Fix[] {new Fix("Replace '=' with '=='", new Edit(op.start(), op.start() + 1, "=="))} : new Fix[0]);
            }
            if (Set.of("given", "setup", "when", "cleanup").contains(block) && e instanceof BinaryExpression b && COMPARISONS.contains(b.getOperation().getType()))
                add(e, "SpockConditionIgnored", WARNING, "This comparison has no effect: conditions are only checked in 'then:' and 'expect:', or with 'assert'", new Fix("Add 'assert'", new Edit(u.span(e).start(), u.span(e).start(), "assert ")));
        }
        if ("when".equals(block)) missingThen(when);
        if (!feature) return;
        Span full = u.span(m);
        String text = s.substring(full.start(), full.end());
        for (Checker.DataVar v : u.dataVars(m).values()) {
            Span at = u.span(v.header);
            // Once for the header itself; unrolled names refer to it as #name.
            if (at != null && words(text, v.name) == 1) out.add(new Finding(new Span(at.start(), at.start() + v.name.length()), "unused", HINT, "Data variable '" + v.name + "' is never used"));
        }
    }

    private void missingThen(Statement when) {
        Span at = u.span(when);
        int l = at == null ? -1 : u.text.line(at.start());
        for (; l >= 0; l--) {
            int i = u.text.lineText(l).indexOf("when:");
            if (i >= 0) { out.add(new Finding(new Span(u.text.lineStart(l) + i, u.text.lineStart(l) + i + 4), "SpockWhenWithoutThen", ERROR, "'when:' must be followed by 'then:'")); return; }
        }
    }
}
