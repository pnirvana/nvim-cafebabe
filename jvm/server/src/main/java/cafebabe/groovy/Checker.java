package cafebabe.groovy;

import org.codehaus.groovy.ast.*;
import org.codehaus.groovy.ast.expr.*;
import org.codehaus.groovy.ast.stmt.*;
import org.codehaus.groovy.control.SourceUnit;
import org.codehaus.groovy.syntax.Types;
import org.codehaus.groovy.transform.stc.StaticTypeCheckingVisitor;
import org.codehaus.groovy.transform.stc.StaticTypesMarker;

import java.util.*;

/**
 * Groovy's static type checker run leniently over dynamic code to infer types. Errors are only collected;
 * Spock data variables and untyped fields get inferred types so that specs resolve like static code.
 */
final class Checker extends StaticTypeCheckingVisitor {
    record Problem(String message, ASTNode node, boolean strict) { }

    final List<Problem> problems = new ArrayList<>();
    /** Feature method to its where-block variables. */
    final Map<MethodNode, Map<String, DataVar>> dataVars = new IdentityHashMap<>();

    static final class DataVar {
        final String name;
        final ASTNode header;
        final List<Expression> cells = new ArrayList<>();
        boolean pipe;
        ClassNode type;
        DataVar(String name, ASTNode header) { this.name = name; this.header = header; }
    }

    private MethodNode feature;
    private final Map<FieldNode, ClassNode> fieldTypes = new IdentityHashMap<>();
    private final Set<FieldNode> inferring = Collections.newSetFromMap(new IdentityHashMap<>());

    Checker(SourceUnit su, ClassNode cn) { super(su, cn); }

    private static final Set<String> STATIC = Set.of("groovy.transform.CompileStatic", "groovy.transform.TypeChecked");

    private boolean strict() {
        MethodNode m = typeCheckingContext.getEnclosingMethod();
        for (AnnotatedNode n : new AnnotatedNode[] {m, typeCheckingContext.getEnclosingClassNode()}) {
            for (AnnotatedNode k = n; k != null; k = k instanceof ClassNode c ? c.getOuterClass() : null)
                for (AnnotationNode a : k.getAnnotations()) if (STATIC.contains(a.getClassNode().getName())) {
                    Expression v = a.getMember("value");
                    return v == null || !v.getText().endsWith("SKIP");
                }
        }
        return false;
    }

    @Override public boolean isSkipMode(AnnotatedNode n) { return false; }

    @Override public void addError(String msg, ASTNode node) {
        problems.add(new Problem(msg.replace("[Static type checking] - ", "").trim(), node, strict()));
    }

    @Override protected void addStaticTypeError(String msg, ASTNode node) {
        if (node.getLineNumber() > 0) addError(msg, node);
    }

    @Override protected void visitConstructorOrMethod(MethodNode m, boolean ctor) {
        MethodNode old = feature;
        Map<String, DataVar> vars = dataVars(m);
        if (!vars.isEmpty()) {
            feature = m;
            dataVars.put(m, vars);
        }
        try {
            super.visitConstructorOrMethod(m, ctor);
        } finally {
            feature = old;
        }
    }

    @Override public void visitBlockStatement(BlockStatement b) {
        if (feature != null && feature.getCode() == b) {
            // The where block comes last but types everything before it.
            int n = problems.size();
            for (DataVar v : dataVars.get(feature).values()) {
                for (Expression c : v.cells) {
                    try {
                        c.visit(this);
                        ClassNode t = getType(c);
                        if (v.pipe) t = inferComponentType(t, null);
                        if (t == null || isNull(c)) continue;
                        v.type = v.type == null || v.type.equals(t) ? t : org.codehaus.groovy.ast.tools.WideningCategories.lowestUpperBound(v.type, t);
                    } catch (RuntimeException | LinkageError | AssertionError ignored) { }
                }
            }
            while (problems.size() > n) problems.remove(problems.size() - 1);
        }
        super.visitBlockStatement(b);
    }

    private static final Set<String> MOCKS = Set.of("Mock", "Stub", "Spy", "GroovyMock", "GroovyStub", "GroovySpy");

    /** Type hints are classes from the project's libraries (Spock has one for mocks), which are not loaded here. */
    @Override protected void inferClosureParameterTypes(ClassNode receiver, Expression arguments, ClosureExpression closure, Parameter param, MethodNode method) {
        try {
            super.inferClosureParameterTypes(receiver, arguments, closure, param, method);
        } catch (org.codehaus.groovy.GroovyBugError | LinkageError e) {
            if (MOCKS.contains(method.getName()) && arguments instanceof TupleExpression t)
                for (Expression x : t.getExpressions()) if (x instanceof ClassExpression c) closure.putNodeMetaData(StaticTypesMarker.CLOSURE_ARGUMENTS, new ClassNode[] {c.getType()});
        }
    }

    private static boolean isNull(Expression e) { return e instanceof ConstantExpression c && c.isNullExpression(); }

    @Override protected ClassNode getType(ASTNode node) {
        if (node instanceof VariableExpression v && !v.isThisExpression() && !v.isSuperExpression()) {
            Variable a = v.getAccessedVariable();
            if (feature != null && (a instanceof DynamicVariable || a instanceof Parameter p && p.isDynamicTyped())) {
                DataVar d = dataVars.get(feature).get(v.getName());
                if (d != null && d.type != null) return d.type;
            }
            FieldNode f = a instanceof FieldNode x ? x : a instanceof PropertyNode p ? p.getField() : null;
            if (f != null && f.isDynamicTyped() && (!(v.getNodeMetaData(StaticTypesMarker.INFERRED_TYPE) instanceof ClassNode seen) || ClassHelper.isObjectType(seen))) {
                ClassNode t = fieldType(f);
                if (t != null) return t;
            }
        }
        ClassNode t = super.getType(node);
        if (node instanceof PropertyExpression p && ClassHelper.isObjectType(t)) {
            FieldNode f = Members.field(getType(p.getObjectExpression()), p.getPropertyAsString());
            ClassNode ft = f != null && f.isDynamicTyped() ? fieldType(f) : null;
            if (ft != null) return ft;
        }
        return t;
    }

    /** Type of an untyped field from its initialiser, or from the first assignment in setup(). */
    ClassNode fieldType(FieldNode f) {
        if (fieldTypes.containsKey(f)) return fieldTypes.get(f);
        if (!inferring.add(f)) return null;
        ClassNode t = null;
        try {
            Expression init = f.getInitialValueExpression();
            if (init != null && !isNull(init)) {
                t = quick(init);
                if (t == null && f.getDeclaringClass() == typeCheckingContext.getEnclosingClassNode()) {
                    int n = problems.size();
                    init.visit(this);
                    t = getType(init);
                    while (problems.size() > n) problems.remove(problems.size() - 1);
                }
            }
            if (t == null && f.getDeclaringClass().isPrimaryClassNode()) t = assigned(f);
        } catch (RuntimeException | LinkageError | AssertionError ignored) {
        } finally {
            inferring.remove(f);
        }
        if (t != null && ClassHelper.isObjectType(t)) t = null;
        fieldTypes.put(f, t);
        return t;
    }

    private ClassNode assigned(FieldNode f) {
        ClassNode[] t = {null};
        CodeVisitorSupport v = new CodeVisitorSupport() {
            @Override public void visitBinaryExpression(BinaryExpression e) {
                if (t[0] == null && e.getOperation().getType() == Types.ASSIGN && e.getLeftExpression() instanceof VariableExpression x && x.getAccessedVariable() instanceof Variable a
                        && (a == f || a instanceof PropertyNode p && p.getField() == f)) t[0] = quick(e.getRightExpression());
                super.visitBinaryExpression(e);
            }
        };
        for (MethodNode m : f.getDeclaringClass().getMethods()) if (m.getCode() != null && t[0] == null && (m.getName().startsWith("setup") || m.getParameters().length == 0)) m.getCode().visit(v);
        return t[0];
    }

    private static ClassNode quick(Expression e) {
        if (e instanceof ConstructorCallExpression c) return c.getType();
        if (e instanceof CastExpression c) return c.getType();
        if (e instanceof ConstantExpression c && !c.isNullExpression()) return c.getType();
        if (e instanceof GStringExpression) return ClassHelper.GSTRING_TYPE;
        // Mock(Foo), Stub(Foo), Spy(Foo)
        if (e instanceof MethodCallExpression m && m.isImplicitThis() && m.getArguments() instanceof TupleExpression a && !a.getExpressions().isEmpty()
                && a.getExpression(0) instanceof ClassExpression c && MOCKS.contains(String.valueOf(m.getMethodAsString()))) return c.getType();
        return null;
    }

    /** Public view of inference for completion and hover. */
    ClassNode typeOf(ASTNode n) {
        try {
            return getType(n);
        } catch (RuntimeException | LinkageError | AssertionError e) {
            return null;
        }
    }

    /** Parses data tables, pipes and assignments of a where block. */
    static Map<String, DataVar> dataVars(MethodNode m) {
        Map<String, DataVar> out = new LinkedHashMap<>();
        if (!(m.getCode() instanceof BlockStatement body)) return out;
        boolean where = false;
        List<DataVar> table = null;
        for (Statement s : body.getStatements()) {
            List<String> labels = s.getStatementLabels();
            if (labels != null && !labels.isEmpty()) {
                String l = labels.get(0);
                if (l.equals("where")) where = true;
                else if (!l.equals("and") && !l.equals("combined")) where = false;
                table = null;
            }
            Expression e = s instanceof ExpressionStatement x ? x.getExpression() : s instanceof ReturnStatement r ? r.getExpression() : null;
            if (!where || e == null) continue;
            if (e instanceof BinaryExpression b) {
                int op = b.getOperation().getType();
                if (op == Types.LEFT_SHIFT) {
                    table = null;
                    if (b.getLeftExpression() instanceof VariableExpression v) {
                        DataVar d = out.computeIfAbsent(v.getName(), n -> new DataVar(n, v));
                        d.pipe = true;
                        d.cells.add(b.getRightExpression());
                    } else if (b.getLeftExpression() instanceof ListExpression l) {
                        for (Expression x : l.getExpressions()) if (x instanceof VariableExpression v) out.putIfAbsent(v.getName(), new DataVar(v.getName(), v));
                    }
                    continue;
                }
                if (op == Types.ASSIGN) {
                    table = null;
                    if (b.getLeftExpression() instanceof VariableExpression v) out.computeIfAbsent(v.getName(), n -> new DataVar(n, v)).cells.add(b.getRightExpression());
                    continue;
                }
                List<Expression> row = new ArrayList<>();
                if (!cells(b, row)) continue;
                if (table == null) {
                    table = new ArrayList<>();
                    for (Expression x : row) {
                        DataVar d = x instanceof VariableExpression v ? new DataVar(v.getName(), v) : null;
                        table.add(d);
                        if (d != null && !d.name.equals("_")) out.put(d.name, d);
                    }
                } else {
                    for (int i = 0; i < row.size() && i < table.size(); i++) if (table.get(i) != null) table.get(i).cells.add(row.get(i));
                }
            } else if (e instanceof VariableExpression v && v.getName().matches("__+")) {
                table = null;
            }
        }
        return out;
    }

    static boolean cells(Expression e, List<Expression> out) {
        if (e instanceof BinaryExpression b && (b.getOperation().getType() == Types.BITWISE_OR || b.getOperation().getType() == Types.LOGICAL_OR)) {
            cells(b.getLeftExpression(), out);
            cells(b.getRightExpression(), out);
            return true;
        }
        out.add(e);
        return false;
    }
}
