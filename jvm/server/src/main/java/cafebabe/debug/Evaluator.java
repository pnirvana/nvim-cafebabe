package cafebabe.debug;

import com.sun.jdi.*;

import org.codehaus.groovy.ast.ModuleNode;
import org.codehaus.groovy.ast.expr.*;
import org.codehaus.groovy.ast.stmt.*;
import org.codehaus.groovy.control.*;
import org.codehaus.groovy.syntax.Types;

import java.util.*;

/**
 * Evaluates Java/Groovy expressions in a suspended frame. The Groovy parser supplies the syntax tree; values
 * live in the debuggee. Expressions beyond this subset fall back to the debuggee's own Groovy, if present.
 */
final class Evaluator {
    static final class Failed extends RuntimeException {
        Failed(String m) { super(m); }
    }

    private final VirtualMachine vm;
    private final ThreadReference thread;
    private final int depth;
    private final List<String> packages;

    Evaluator(ThreadReference thread, int depth, List<String> packages) {
        this.thread = thread;
        this.depth = depth;
        this.packages = packages;
        vm = thread.virtualMachine();
    }

    /** Invocations invalidate frames, so they are always fetched anew. */
    private StackFrame frame() {
        try {
            return thread.frame(depth);
        } catch (IncompatibleThreadStateException e) {
            throw new Failed("Thread is not suspended");
        }
    }

    Value eval(String text) {
        Expression e = parse(text);
        try {
            return eval(e);
        } catch (Unsupported u) {
            return groovyShell(text, u.getMessage());
        }
    }

    private static final class Unsupported extends RuntimeException {
        Unsupported(String m) { super(m); }
    }

    private static Expression parse(String text) {
        try {
            SourceUnit su = SourceUnit.create("expression", text.strip().replaceAll(";$", ""));
            su.parse();
            su.completePhase();
            su.nextPhase();
            su.convert();
            ModuleNode m = su.getAST();
            List<Statement> l = m.getStatementBlock().getStatements();
            if (l.size() == 1 && l.get(0) instanceof ExpressionStatement s) return s.getExpression();
            if (l.size() == 1 && l.get(0) instanceof ReturnStatement s) return s.getExpression();
        } catch (CompilationFailedException e) {
            throw new Failed("Cannot parse expression: " + e.getMessage().lines().skip(1).findFirst().orElse(""));
        }
        throw new Failed("Not a single expression");
    }

    private Value eval(Expression e) {
        return switch (e) {
            case GStringExpression g -> {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < g.getStrings().size(); i++) {
                    sb.append(g.getStrings().get(i).getText());
                    if (i < g.getValues().size()) sb.append(string(eval(g.getValues().get(i))));
                }
                yield vm.mirrorOf(sb.toString());
            }
            case ConstantExpression c -> constant(c.getValue());
            case VariableExpression v -> variable(v.getName());
            case AttributeExpression p -> property(eval(p.getObjectExpression()), p.getPropertyAsString(), true);
            case PropertyExpression p -> {
                ReferenceType t = type(p.getObjectExpression());
                if (t != null && p.getPropertyAsString().equals("class")) yield t.classObject();
                if (t != null) yield staticField(t, p.getPropertyAsString());
                Value o = eval(p.getObjectExpression());
                if (o == null && p.isSafe()) yield null;
                yield property(o, p.getPropertyAsString(), false);
            }
            case MethodCallExpression m -> {
                List<Value> args = args(m.getArguments());
                String n = m.getMethodAsString();
                if (n == null) throw new Unsupported("dynamic method name");
                if (m.isImplicitThis()) {
                    ObjectReference self = frame().thisObject();
                    for (ObjectReference o = self; o != null; o = outer(o)) if (!o.referenceType().methodsByName(n).isEmpty()) yield call(o, o.referenceType(), n, args);
                    yield call(null, frame().location().declaringType(), n, args);
                }
                ReferenceType t = type(m.getObjectExpression());
                if (t != null) yield call(null, t, n, args);
                Value o = eval(m.getObjectExpression());
                if (o == null && m.isSafe()) yield null;
                if (o == null) throw new Failed("null." + n + "()");
                ObjectReference r = box(o);
                yield call(r, r.referenceType(), n, args);
            }
            case ConstructorCallExpression c -> {
                ReferenceType t = find(c.getType().getName());
                if (!(t instanceof ClassType k)) throw new Failed("Class not loaded: " + c.getType().getName());
                List<Value> args = args(c.getArguments());
                Method m = pick(k.methodsByName("<init>"), args, false);
                if (m == null) throw new Failed("No matching constructor");
                yield invoke(() -> k.newInstance(thread, m, convert(m, args), ObjectReference.INVOKE_SINGLE_THREADED));
            }
            case NotExpression n -> vm.mirrorOf(!truth(eval(n.getExpression())));
            case BooleanExpression b -> eval(b.getExpression());
            case TernaryExpression t -> {
                if (t instanceof ElvisOperatorExpression) { Value v = eval(t.getTrueExpression()); yield truth(v) ? v : eval(t.getFalseExpression()); }
                yield truth(eval(t.getBooleanExpression())) ? eval(t.getTrueExpression()) : eval(t.getFalseExpression());
            }
            case UnaryMinusExpression u -> {
                Number n = number(eval(u.getExpression()));
                yield n instanceof Double || n instanceof Float ? vm.mirrorOf(-n.doubleValue()) : n instanceof Long ? vm.mirrorOf(-n.longValue()) : vm.mirrorOf(-n.intValue());
            }
            case CastExpression c -> eval(c.getExpression());
            case ClassExpression c -> { ReferenceType t = find(c.getType().getName()); if (t == null) throw new Failed("Class not loaded"); yield t.classObject(); }
            case BinaryExpression b -> binary(b);
            default -> throw new Unsupported(e.getClass().getSimpleName().replace("Expression", "").toLowerCase(Locale.ROOT) + " expressions");
        };
    }

    private List<Value> args(Expression a) {
        List<Value> out = new ArrayList<>();
        for (Expression x : a instanceof TupleExpression t ? t.getExpressions() : List.of(a)) {
            if (x instanceof MapExpression || x instanceof SpreadExpression) throw new Unsupported("argument form");
            out.add(eval(x));
        }
        return out;
    }

    private Value constant(Object v) {
        return switch (v) {
            case null -> null;
            case String s -> vm.mirrorOf(s);
            case Integer i -> vm.mirrorOf(i);
            case Long l -> vm.mirrorOf(l);
            case Boolean b -> vm.mirrorOf(b);
            case Double d -> vm.mirrorOf(d);
            case Float f -> vm.mirrorOf(f);
            case Character c -> vm.mirrorOf(c);
            case java.math.BigDecimal d -> vm.mirrorOf(d.doubleValue());
            default -> throw new Unsupported("constant");
        };
    }

    private Value variable(String n) {
        StackFrame f = frame();
        if (n.equals("this")) return userThis(f.thisObject());
        try {
            LocalVariable v = f.visibleVariableByName(n);
            if (v != null) return unwrap(f.getValue(v));
        } catch (AbsentInformationException ignored) { }
        for (ObjectReference o = f.thisObject(); o != null; o = outer(o)) {
            Field x = o.referenceType().fieldByName(n);
            if (x != null) return unwrap(o.getValue(x));
            Method g = getter(o.referenceType(), n);
            if (g != null) return call(o, o.referenceType(), g.name(), List.of());
        }
        Field x = f.location().declaringType().fieldByName(n);
        if (x != null && x.isStatic()) return unwrap(f.location().declaringType().getValue(x));
        // A closure captures only what it uses; the rest is still alive in the frame that called it.
        String top = f.location().declaringType().name().replaceAll("\\$.*", "");
        try {
            if (f.thisObject() != null && isClosure(f.thisObject().referenceType())) for (int i = depth + 1; i < thread.frameCount(); i++) {
                StackFrame g = thread.frame(i);
                if (!g.location().declaringType().name().replaceAll("\\$.*", "").equals(top)) continue;
                LocalVariable v = g.visibleVariableByName(n);
                if (v != null) return unwrap(g.getValue(v));
            }
        } catch (IncompatibleThreadStateException | AbsentInformationException ignored) { }
        throw new Failed("Cannot resolve '" + n + "'");
    }

    /** Groovy closures run in their own class; the interesting "this" is the enclosing object. */
    private static ObjectReference userThis(ObjectReference o) {
        while (o != null && isClosure(o.referenceType())) { ObjectReference x = outer(o); if (x == null) break; o = x; }
        return o;
    }

    static boolean isClosure(ReferenceType t) { return t instanceof ClassType c && c.superclass() != null && c.superclass().name().equals("groovy.lang.Closure"); }

    static ObjectReference outer(ObjectReference o) {
        ReferenceType t = o.referenceType();
        if (isClosure(t)) return o.getValue(t.fieldByName("owner")) instanceof ObjectReference x ? x : null;
        for (Field f : t.fields()) if (f.name().startsWith("this$")) return o.getValue(f) instanceof ObjectReference x ? x : null;
        return null;
    }

    /** Variables captured by Groovy closures are boxed in groovy.lang.Reference. */
    static Value unwrap(Value v) {
        if (v instanceof ObjectReference o && o.referenceType().name().equals("groovy.lang.Reference")) return o.getValue(o.referenceType().fieldByName("value"));
        return v;
    }

    private static Method getter(ReferenceType t, String n) {
        if (n.isEmpty()) return null;
        String cap = Character.toUpperCase(n.charAt(0)) + n.substring(1);
        for (String g : new String[] {"get" + cap, "is" + cap, n}) for (Method m : t.methodsByName(g)) if (m.argumentTypeNames().isEmpty() && !m.isStatic() && !m.returnTypeName().equals("void") && (!g.equals(n) || t instanceof ClassType c && c.superclass() != null && c.superclass().name().equals("java.lang.Record"))) return m;
        return null;
    }

    private Value property(Value o, String n, boolean direct) {
        if (o == null) throw new Failed("null." + n);
        if (o instanceof ArrayReference a && n.equals("length")) return vm.mirrorOf(a.length());
        ObjectReference r = box(o);
        Method g = direct ? null : getter(r.referenceType(), n);
        if (g != null) return call(r, r.referenceType(), g.name(), List.of());
        Field f = r.referenceType().fieldByName(n);
        if (f != null) return unwrap(r.getValue(f));
        if (r.referenceType() instanceof ClassType c && c.allInterfaces().stream().anyMatch(i -> i.name().equals("java.util.Map"))) return call(r, c, "get", List.of(vm.mirrorOf(n)));
        throw new Failed("No property '" + n + "' in " + r.referenceType().name());
    }

    private Value staticField(ReferenceType t, String n) {
        Field f = t.fieldByName(n);
        if (f != null && f.isStatic()) return t.getValue(f);
        Method g = null;
        String cap = Character.toUpperCase(n.charAt(0)) + n.substring(1);
        for (Method m : t.methodsByName("get" + cap)) if (m.isStatic() && m.argumentTypeNames().isEmpty()) g = m;
        if (g != null) return call(null, t, g.name(), List.of());
        throw new Failed("No static field '" + n + "' in " + t.name());
    }

    /** Interprets a dotted name as a loaded class, unless a variable shadows it. */
    private ReferenceType type(Expression e) {
        if (e instanceof ClassExpression c) return find(c.getType().getName());
        if (!(e instanceof VariableExpression) && !(e instanceof PropertyExpression)) return null;
        String n = e.getText();
        if (!n.matches("[\\w.$]+")) return null;
        String last = n.substring(n.lastIndexOf('.') + 1);
        return Character.isUpperCase(last.charAt(0)) ? find(n) : null;
    }

    private ReferenceType find(String n) {
        List<String> names = new ArrayList<>(List.of(n));
        for (String p : packages) names.add(p.endsWith("." + n) ? p : p.endsWith(".*") ? p.substring(0, p.length() - 1) + n : p + "." + n);
        for (String p : new String[] {"java.lang.", "java.util.", "java.io.", "java.math.", "groovy.lang."}) names.add(p + n);
        for (String x : names) { List<ReferenceType> l = vm.classesByName(x); if (!l.isEmpty()) return l.get(0); }
        // Load through the frame's class loader.
        for (String x : names) {
            if (!x.contains(".")) continue;
            try {
                ClassType c = (ClassType) vm.classesByName("java.lang.Class").get(0);
                Method m = c.methodsByName("forName", "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;").get(0);
                Value k = c.invokeMethod(thread, m, Arrays.asList(vm.mirrorOf(x), vm.mirrorOf(true), frame().location().declaringType().classLoader()), ObjectReference.INVOKE_SINGLE_THREADED);
                if (k instanceof ClassObjectReference r) return r.reflectedType();
            } catch (InvocationException e) { /* no such class */
            } catch (Exception e) { throw new Failed("Cannot load " + x + ": " + e.getMessage()); }
        }
        return null;
    }

    Value call(ObjectReference o, ReferenceType t, String name, List<Value> args) {
        Method m = pick(t.methodsByName(name), args, o == null);
        if (m == null) {
            if (t.methodsByName(name).isEmpty()) throw new Unsupported("no method '" + name + "' in " + t.name()); // maybe a Groovy extension method
            throw new Failed("No overload of " + name + " accepts these arguments");
        }
        List<Value> a = convert(m, args);
        return invoke(() -> o != null && !m.isStatic() ? o.invokeMethod(thread, m, a, ObjectReference.INVOKE_SINGLE_THREADED)
                : m.declaringType() instanceof InterfaceType i ? i.invokeMethod(thread, m, a, ObjectReference.INVOKE_SINGLE_THREADED)
                : ((ClassType) m.declaringType()).invokeMethod(thread, m, a, ObjectReference.INVOKE_SINGLE_THREADED));
    }

    private interface Invocation { Value run() throws Exception; }

    private Value invoke(Invocation i) {
        try {
            return i.run();
        } catch (InvocationException e) {
            ObjectReference x = e.exception();
            String m = "";
            try { m = ": " + string(x.invokeMethod(thread, x.referenceType().methodsByName("getMessage").get(0), List.of(), ObjectReference.INVOKE_SINGLE_THREADED)); } catch (Exception ignored) { }
            throw new Failed(x.referenceType().name() + m);
        } catch (Failed | Unsupported e) {
            throw e;
        } catch (Exception e) {
            throw new Failed(String.valueOf(e.getMessage()));
        }
    }

    private Method pick(List<Method> ms, List<Value> args, boolean statics) {
        Method best = null;
        int score = -1;
        for (Method m : ms) {
            if (statics && !m.isStatic() && !m.isConstructor() || m.isAbstract() && best != null) continue;
            List<String> ps = m.argumentTypeNames();
            if (ps.size() != args.size()) continue;
            int s = 0;
            for (int i = 0; i < ps.size() && s >= 0; i++) { int k = fit(ps.get(i), args.get(i)); s = k < 0 ? -1 : s + k; }
            if (s > score) { best = m; score = s; }
        }
        return best;
    }

    private static final Map<String, String> BOXES = Map.of("int", "java.lang.Integer", "long", "java.lang.Long", "boolean", "java.lang.Boolean", "double", "java.lang.Double", "float", "java.lang.Float", "char", "java.lang.Character", "byte", "java.lang.Byte", "short", "java.lang.Short");

    private static int fit(String p, Value v) {
        boolean prim = BOXES.containsKey(p);
        if (v == null) return prim ? -1 : 1;
        String t = v.type().name();
        if (t.equals(p)) return 4;
        if (v instanceof PrimitiveValue) {
            if (prim) return p.equals("boolean") != t.equals("boolean") ? -1 : 2;
            return p.equals(BOXES.get(t)) ? 3 : p.equals("java.lang.Object") || p.equals("java.lang.Number") && !t.equals("boolean") && !t.equals("char") || p.equals("java.lang.Comparable") ? 1 : -1;
        }
        if (prim) return t.equals(BOXES.get(p)) ? 3 : -1;
        if (p.equals("java.lang.Object")) return 1;
        if (v.type() instanceof ClassType c) {
            for (ClassType k = c; k != null; k = k.superclass()) if (k.name().equals(p)) return 3;
            for (InterfaceType i : c.allInterfaces()) if (i.name().equals(p)) return 2;
        }
        return p.endsWith("[]") && v instanceof ArrayReference ? 1 : -1;
    }

    private List<Value> convert(Method m, List<Value> args) {
        List<Value> out = new ArrayList<>();
        List<String> ps = m.argumentTypeNames();
        for (int i = 0; i < args.size(); i++) {
            Value v = args.get(i);
            boolean prim = BOXES.containsKey(ps.get(i));
            out.add(v instanceof PrimitiveValue && !prim ? box(v) : prim && v instanceof ObjectReference o ? o.getValue(o.referenceType().fieldByName("value")) : v);
        }
        return out;
    }

    private ObjectReference box(Value v) {
        if (v instanceof ObjectReference o) return o;
        String b = BOXES.get(v.type().name());
        ClassType c = (ClassType) vm.classesByName(b).get(0);
        for (Method m : c.methodsByName("valueOf")) if (m.argumentTypeNames().equals(List.of(v.type().name()))) return (ObjectReference) invoke(() -> c.invokeMethod(thread, m, List.of(v), ObjectReference.INVOKE_SINGLE_THREADED));
        throw new Failed("Cannot box " + v);
    }

    private static Value unbox(Value v) {
        if (v instanceof ObjectReference o && BOXES.containsValue(o.referenceType().name())) return o.getValue(o.referenceType().fieldByName("value"));
        return v;
    }

    static boolean truth(Value v) {
        v = unbox(v);
        if (v == null) return false;
        if (v instanceof BooleanValue b) return b.value();
        if (v instanceof StringReference s) return !s.value().isEmpty();
        if (v instanceof PrimitiveValue p) return p.doubleValue() != 0;
        return true;
    }

    private static Number number(Value v) {
        v = unbox(v);
        return switch (v) {
            case IntegerValue i -> i.value();
            case LongValue l -> l.value();
            case DoubleValue d -> d.value();
            case FloatValue f -> f.value();
            case CharValue c -> (int) c.value();
            case ShortValue s -> (int) s.value();
            case ByteValue b -> (int) b.value();
            case null, default -> throw new Unsupported("non-numeric operand");
        };
    }

    String string(Value v) {
        if (v == null) return "null";
        if (v instanceof StringReference s) return s.value();
        if (v instanceof ObjectReference o) return call(o, o.referenceType(), "toString", List.of()) instanceof StringReference s ? s.value() : "null";
        return v.toString();
    }

    private Value binary(BinaryExpression b) {
        int op = b.getOperation().getType();
        if (op == Types.LOGICAL_AND) return vm.mirrorOf(truth(eval(b.getLeftExpression())) && truth(eval(b.getRightExpression())));
        if (op == Types.LOGICAL_OR) return vm.mirrorOf(truth(eval(b.getLeftExpression())) || truth(eval(b.getRightExpression())));
        if (op == Types.ASSIGN) return assign(b.getLeftExpression(), eval(b.getRightExpression()));
        if (op == Types.KEYWORD_INSTANCEOF) {
            Value v = eval(b.getLeftExpression());
            if (!(v instanceof ObjectReference o)) return vm.mirrorOf(false);
            String n = b.getRightExpression().getText();
            for (ClassType k = o.referenceType() instanceof ClassType c ? c : null; k != null; k = k.superclass()) if (k.name().equals(n) || k.name().endsWith("." + n)) return vm.mirrorOf(true);
            return vm.mirrorOf(o.referenceType() instanceof ClassType c && c.allInterfaces().stream().anyMatch(i -> i.name().equals(n) || i.name().endsWith("." + n)));
        }
        Value l = eval(b.getLeftExpression()), r = eval(b.getRightExpression());
        if (op == Types.LEFT_SQUARE_BRACKET) {
            if (l instanceof ArrayReference a) return a.getValue(number(r).intValue());
            if (l == null) throw new Failed("null[...]");
            ObjectReference o = (ObjectReference) l;
            return call(o, o.referenceType(), o instanceof StringReference ? "charAt" : "get", List.of(r));
        }
        if (op == Types.COMPARE_EQUAL || op == Types.COMPARE_NOT_EQUAL) {
            boolean eq;
            Value x = unbox(l), y = unbox(r);
            if (x == null || y == null) eq = x == y;
            else if (x instanceof BooleanValue p && y instanceof BooleanValue q) eq = p.value() == q.value();
            else if (x instanceof PrimitiveValue && y instanceof PrimitiveValue) eq = number(x).doubleValue() == number(y).doubleValue();
            else if (x instanceof StringReference p && y instanceof StringReference q) eq = p.value().equals(q.value());
            else eq = x.equals(y) || truth(call(box(x), box(x).referenceType(), "equals", List.of(y)));
            return vm.mirrorOf(eq == (op == Types.COMPARE_EQUAL));
        }
        if (op == Types.PLUS && (l instanceof StringReference || r instanceof StringReference)) return vm.mirrorOf(string(l) + string(r));
        Number x = number(l), y = number(r);
        boolean fp = x instanceof Double || x instanceof Float || y instanceof Double || y instanceof Float, lg = x instanceof Long || y instanceof Long;
        double dx = x.doubleValue(), dy = y.doubleValue();
        long lx = x.longValue(), ly = y.longValue();
        switch (op) {
            case Types.COMPARE_LESS_THAN: return vm.mirrorOf(fp ? dx < dy : lx < ly);
            case Types.COMPARE_LESS_THAN_EQUAL: return vm.mirrorOf(fp ? dx <= dy : lx <= ly);
            case Types.COMPARE_GREATER_THAN: return vm.mirrorOf(fp ? dx > dy : lx > ly);
            case Types.COMPARE_GREATER_THAN_EQUAL: return vm.mirrorOf(fp ? dx >= dy : lx >= ly);
            default:
        }
        if (!fp && ly == 0 && (op == Types.DIVIDE || op == Types.MOD || op == Types.REMAINDER)) throw new Failed("/ by zero");
        double d;
        long n;
        switch (op) {
            case Types.PLUS -> { d = dx + dy; n = lx + ly; }
            case Types.MINUS -> { d = dx - dy; n = lx - ly; }
            case Types.MULTIPLY -> { d = dx * dy; n = lx * ly; }
            case Types.DIVIDE -> { d = dx / dy; n = fp ? 0 : lx / ly; }
            case Types.MOD, Types.REMAINDER -> { d = dx % dy; n = fp ? 0 : lx % ly; }
            case Types.BITWISE_AND -> { d = 0; n = lx & ly; }
            case Types.BITWISE_OR -> { d = 0; n = lx | ly; }
            default -> throw new Unsupported("operator " + b.getOperation().getText());
        }
        return fp ? vm.mirrorOf(d) : lg ? vm.mirrorOf(n) : vm.mirrorOf((int) n);
    }

    private Value assign(Expression target, Value v) {
        try {
            if (target instanceof VariableExpression x) {
                StackFrame f = frame();
                LocalVariable l = f.visibleVariableByName(x.getName());
                if (l != null) {
                    Value old = f.getValue(l);
                    if (old instanceof ObjectReference o && old != unwrap(old)) { Value bv = v instanceof PrimitiveValue ? box(v) : v; o.setValue(o.referenceType().fieldByName("value"), bv); }
                    else { Value c = coerce(l.typeName(), v); frame().setValue(l, c); }
                    return v;
                }
                for (ObjectReference o = f.thisObject(); o != null; o = outer(o)) { Field y = o.referenceType().fieldByName(x.getName()); if (y != null) { o.setValue(y, coerce(y.typeName(), v)); return v; } }
            } else if (target instanceof PropertyExpression p && eval(p.getObjectExpression()) instanceof ObjectReference o) {
                Field y = o.referenceType().fieldByName(p.getPropertyAsString());
                if (y != null) { o.setValue(y, coerce(y.typeName(), v)); return v; }
            }
        } catch (InvalidTypeException | ClassNotLoadedException | AbsentInformationException e) {
            throw new Failed("Cannot assign: " + e.getMessage());
        }
        throw new Failed("Not assignable");
    }

    private Value coerce(String type, Value v) {
        if (v instanceof PrimitiveValue && !BOXES.containsKey(type)) return box(v);
        if (BOXES.containsKey(type) && v instanceof ObjectReference) return unbox(v);
        return v;
    }

    /** Full Groovy semantics (closures, GDK methods, literals) using the debuggee's GroovyShell. */
    private Value groovyShell(String text, String why) {
        ReferenceType st = find("groovy.lang.GroovyShell"), bt = find("groovy.lang.Binding");
        if (!(st instanceof ClassType shell) || !(bt instanceof ClassType binding)) throw new Failed("Not supported here: " + why);
        return invoke(() -> {
            ObjectReference b = binding.newInstance(thread, binding.concreteMethodByName("<init>", "()V"), List.of(), ObjectReference.INVOKE_SINGLE_THREADED);
            Map<String, Value> vars = new LinkedHashMap<>();
            ObjectReference self = userThis(frame().thisObject());
            for (ObjectReference o = frame().thisObject(); o != null; o = outer(o)) for (Field f : o.referenceType().allFields()) if (!f.isStatic() && !f.name().contains("$")) vars.putIfAbsent(f.name(), unwrap(o.getValue(f)));
            try { for (LocalVariable v : frame().visibleVariables()) if (!v.name().contains("$")) vars.put(v.name(), unwrap(frame().getValue(v))); } catch (AbsentInformationException ignored) { }
            vars.put("__this", self);
            for (var e : vars.entrySet()) {
                if (cafebabe.Text.find(text, e.getKey(), 0) < 0 && !e.getKey().equals("__this")) continue;
                call(b, binding, "setVariable", Arrays.asList(vm.mirrorOf(e.getKey()), e.getValue()));
            }
            Value loader = frame().location().declaringType().classLoader();
            ObjectReference sh = shell.newInstance(thread, shell.concreteMethodByName("<init>", "(Ljava/lang/ClassLoader;Lgroovy/lang/Binding;)V"), Arrays.asList(loader, b), ObjectReference.INVOKE_SINGLE_THREADED);
            String src = text.replaceAll("\\bthis\\b", "__this");
            StringBuilder imports = new StringBuilder();
            for (String p : packages) imports.append("import ").append(p).append(p.endsWith(".*") || Character.isUpperCase(p.charAt(p.lastIndexOf('.') + 1)) ? "" : ".*").append("; ");
            return sh.invokeMethod(thread, shell.concreteMethodByName("evaluate", "(Ljava/lang/String;)Ljava/lang/Object;"), List.of(vm.mirrorOf(imports + src)), 0); // Groovy starts threads of its own, so the others must run too
        });
    }
}
