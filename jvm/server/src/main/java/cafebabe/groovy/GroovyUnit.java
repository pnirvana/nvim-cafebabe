package cafebabe.groovy;

import cafebabe.*;
import cafebabe.Sources.Source;
import cafebabe.Sym.Ref;
import cafebabe.Text.Span;

import com.google.gson.JsonObject;
import groovy.lang.GroovyClassLoader;
import org.codehaus.groovy.ast.*;
import org.codehaus.groovy.ast.expr.*;
import org.codehaus.groovy.ast.stmt.*;
import org.codehaus.groovy.control.*;
import org.codehaus.groovy.syntax.SyntaxException;
import org.codehaus.groovy.transform.stc.ExtensionMethodNode;
import org.codehaus.groovy.transform.stc.StaticTypesMarker;

import java.util.*;

/** One analysed Groovy file. */
public final class GroovyUnit implements Unit {
    final Source source;
    final Text text;
    ModuleNode module;
    SourceUnit sourceUnit;
    CompilationUnit unit;
    ClassNodeResolver resolver;
    GroovyClassLoader loader;
    final List<Checker> checkers = new ArrayList<>();
    List<SyntaxException> syntaxErrors = List.of();
    final List<SyntaxException> errors = new ArrayList<>();
    private List<Ref> refs;

    GroovyUnit(Source s, Text t) { source = s; text = t; }

    @Override public Source source() { return source; }
    @Override public Text text() { return text; }

    Span span(ASTNode n) { return GroovyDecls.span(text, n); }

    ClassNode typeOf(ASTNode n) {
        ClassNode best = null;
        for (Checker c : checkers) {
            ClassNode t = c.typeOf(n);
            if (t != null && (best == null || ClassHelper.isObjectType(best))) best = t;
        }
        return best;
    }

    Map<String, Checker.DataVar> dataVars(MethodNode m) {
        for (Checker c : checkers) if (c.dataVars.containsKey(m)) return c.dataVars.get(m);
        return Checker.dataVars(m);
    }

    @Override public List<Ref> refs() {
        if (refs == null) {
            Collector c = new Collector();
            if (module != null) c.run();
            refs = new ArrayList<>(c.out.values());
            refs.sort(Comparator.comparingInt(r -> r.span().start()));
        }
        return refs;
    }

    static Sym sym(MethodNode m) {
        if (m instanceof ExtensionMethodNode x) m = x.getExtensionMethodNode();
        return Sym.method(m.getDeclaringClass().redirect().getName(), m instanceof ConstructorNode ? "<init>" : m.getName(), Members.params(m));
    }

    private final class Collector extends ClassCodeVisitorSupport {
        final Map<Object, Ref> out = new LinkedHashMap<>();
        private final Deque<ClassNode> classes = new ArrayDeque<>();
        private MethodNode method;

        @Override protected SourceUnit getSourceUnit() { return sourceUnit; }

        void run() {
            for (ImportNode i : imports(module)) importRef(i);
            for (ClassNode c : new ArrayList<>(module.getClasses())) if (c.getOuterClass() == null) visitClass(c);
        }

        void add(Span s, Sym sym, boolean decl, Object target, Object node) {
            if (s == null || s.start() == s.end() || sym == null) return;
            out.putIfAbsent(List.of(s, sym.kind(), sym.name()), new Ref(s, sym, decl, target, node));
        }

        private void importRef(ImportNode i) {
            Span full = span(i);
            if (full == null) return;
            String cls = i.getType() == null ? null : i.getType().getName();
            if (cls == null) return;
            int at = full.start();
            String simple = Sym.simple(cls);
            for (int k = Text.find(text.s, simple, at); k >= 0 && k < full.end(); k = Text.find(text.s, simple, k + 1)) at = k;
            if (text.s.startsWith(simple, at)) add(new Span(at, at + simple.length()), Sym.type(cls), false, i.getType(), i);
            if (i.isStatic() && i.getFieldName() != null) {
                int m = Text.find(text.s, i.getFieldName(), at + simple.length());
                if (m < 0 || m > full.end()) return;
                List<MethodNode> ms = i.getType().getMethods(i.getFieldName());
                FieldNode f = i.getType().getField(i.getFieldName());
                if (f != null) add(new Span(m, m + f.getName().length()), Sym.field(cls, f.getName()), false, f, i);
                else if (!ms.isEmpty()) add(new Span(m, m + i.getFieldName().length()), sym(ms.get(0)), false, ms.get(0), i);
            }
        }

        private void typeRef(ClassNode t) {
            if (t == null) return;
            if (t.isArray() && t.getLineNumber() <= 0) { typeRef(t.getComponentType()); return; }
            if (t.getLineNumber() > 0 && !ClassHelper.isPrimitiveType(t) && !t.isGenericsPlaceHolder()) {
                ClassNode base = t;
                while (base.isArray()) base = base.getComponentType();
                Span s = span(t);
                int i = s.start();
                // Last segment of a possibly qualified name.
                Span name = null;
                while (i < text.s.length()) {
                    Span w = text.word(i);
                    if (w == null || w.start() != i) break;
                    name = w;
                    if (w.end() < text.s.length() && text.s.charAt(w.end()) == '.' && w.end() + 1 < s.end()) i = w.end() + 1; else break;
                }
                ClassNode r = base.redirect();
                if (name != null && (r.isResolved() || r.isPrimaryClassNode()) && !text.sub(name).equals("def") && text.sub(name).equals(Sym.simple(r.getName())))
                    add(name, Sym.type(r.getName()), false, r, t);
            }
            GenericsType[] g = t.getGenericsTypes();
            if (g != null) for (GenericsType x : g) {
                if (x.getUpperBounds() != null) for (ClassNode u : x.getUpperBounds()) typeRef(u);
                if (x.getLowerBound() != null) typeRef(x.getLowerBound());
                if (!x.isPlaceholder() && !x.isWildcard() && x.getType() != t) typeRef(x.getType());
            }
        }

        @Override public void visitClass(ClassNode c) {
            classes.push(c);
            if (c.getLineNumber() > 0 && !c.isScript() && !(c instanceof InnerClassNode i && i.isAnonymous()))
                add(GroovyDecls.name(text, c, Sym.simple(c.getName())), Sym.type(c.getName()), true, c, c);
            typeRef(c.getUnresolvedSuperClass(false));
            for (ClassNode i : c.getUnresolvedInterfaces(false)) typeRef(i);
            super.visitClass(c);
            for (var it = c.getInnerClasses(); it.hasNext(); ) {
                InnerClassNode in = it.next();
                if (!in.isAnonymous()) visitClass(in);
            }
            classes.pop();
        }

        @Override public void visitAnnotations(AnnotatedNode n) {
            super.visitAnnotations(n);
            for (AnnotationNode a : n.getAnnotations()) typeRef(a.getClassNode());
        }

        @Override public void visitField(FieldNode f) {
            if (f.getLineNumber() > 0) {
                add(GroovyDecls.name(text, f, f.getName()), Sym.field(f.getDeclaringClass().getName(), f.getName()), true, f, f);
                typeRef(f.getOriginType());
            }
            super.visitField(f);
        }

        @Override public void visitProperty(PropertyNode p) {
            if (p.getLineNumber() > 0) add(GroovyDecls.name(text, p, p.getName()), Sym.field(p.getDeclaringClass().getName(), p.getName()), true, p.getField(), p);
            typeRef(p.getOriginType());
            super.visitProperty(p);
        }

        @Override protected void visitConstructorOrMethod(MethodNode m, boolean ctor) {
            MethodNode old = method;
            method = m;
            if (m.getLineNumber() > 0 && !m.isSynthetic()) {
                String n = ctor ? Sym.simple(m.getDeclaringClass().getName()) : m.getName();
                if (!m.getDeclaringClass().isScript() || !n.equals("run")) add(GroovyDecls.name(text, m, n), sym(m), true, m, m);
                typeRef(m.getReturnType());
                if (m.getExceptions() != null) for (ClassNode x : m.getExceptions()) typeRef(x);
            }
            parameters(m.getParameters());
            super.visitConstructorOrMethod(m, ctor);
            method = old;
        }

        private void parameters(Parameter[] ps) {
            if (ps == null) return;
            for (Parameter p : ps) {
                if (p.getLineNumber() <= 0) continue;
                typeRef(p.getOriginType());
                visitAnnotations(p);
                Span s = parameterName(p);
                if (s != null) add(s, Sym.local(source.path, p.getName(), s.start()), true, p, p);
                if (p.hasInitialExpression()) p.getInitialExpression().visit(this);
            }
        }

        @Override public void visitClosureExpression(ClosureExpression c) {
            parameters(c.getParameters());
            super.visitClosureExpression(c);
        }

        @Override public void visitLambdaExpression(LambdaExpression c) { visitClosureExpression(c); }

        @Override public void visitForLoop(ForStatement f) {
            if (f.getVariable() != ForStatement.FOR_LOOP_DUMMY) parameters(new Parameter[] {f.getVariable()});
            super.visitForLoop(f);
        }

        @Override public void visitCatchStatement(CatchStatement c) {
            parameters(new Parameter[] {c.getVariable()});
            super.visitCatchStatement(c);
        }

        @Override public void visitVariableExpression(VariableExpression v) {
            if (v.isThisExpression() || v.isSuperExpression()) return;
            Span s = exact(v, v.getName());
            if (s == null) return;
            Variable a = v.getAccessedVariable();
            if (v.getOriginType() != null && a == v) typeRef(v.getOriginType());
            if (method != null && (a instanceof DynamicVariable || a instanceof Parameter p && p.isDynamicTyped() && isMethodParam(p))) {
                Checker.DataVar d = dataVars(method).get(v.getName());
                if (d != null) {
                    Span h = a instanceof Parameter p ? parameterName(p) : exact(d.header, d.name);
                    if (h != null) add(s, Sym.local(source.path, d.name, h.start()), s.equals(h), d, v);
                    return;
                }
            }
            if (a instanceof FieldNode f) add(s, Sym.field(f.getDeclaringClass().redirect().getName(), f.getName()), false, f, v);
            else if (a instanceof PropertyNode p) add(s, Sym.field(p.getDeclaringClass().redirect().getName(), p.getName()), false, p.getField() == null ? p : p.getField(), v);
            else if (a instanceof Parameter p) {
                Span d = parameterName(p);
                if (d != null) add(s, Sym.local(source.path, p.getName(), d.start()), s.equals(d), p, v);
            } else if (a instanceof VariableExpression x) {
                Span d = exact(x, x.getName());
                if (d != null) add(s, Sym.local(source.path, x.getName(), d.start()), x == v, x, v);
            } else {
                for (ClassNode c : receivers(v)) if (member(s, c, v.getName(), false, v)) return;
            }
        }

        private boolean isMethodParam(Parameter p) { return method != null && Arrays.asList(method.getParameters()).contains(p); }

        private List<ClassNode> receivers(ASTNode n) {
            List<ClassNode> out = new ArrayList<>();
            for (ClassNode c : classes) out.add(c);
            return out;
        }

        private boolean member(Span s, ClassNode type, String name, boolean write, ASTNode node) {
            Object m = Members.property(type, name, write);
            if (m instanceof FieldNode f) add(s, Sym.field(f.getDeclaringClass().redirect().getName(), name), false, f, node);
            else if (m instanceof MethodNode x) add(s, sym(x), false, x, node);
            else return false;
            return true;
        }

        @Override public void visitPropertyExpression(PropertyExpression p) {
            super.visitPropertyExpression(p);
            String n = p.getPropertyAsString();
            Span s = n == null ? null : exact(p.getProperty(), n);
            if (s == null) return;
            ClassNode t = receiver(p.getObjectExpression(), p.isSpreadSafe());
            if (t == null) return;
            if (p.getObjectExpression() instanceof ClassExpression ce && "class".equals(n)) return;
            if (!member(s, t, n, false, p)) {
                // list.name is an implicit spread
                ClassNode item = component(t);
                if (item != null) member(s, item, n, false, p);
            }
        }

        @Override public void visitAttributeExpression(AttributeExpression a) { visitPropertyExpression(a); }

        @Override public void visitClassExpression(ClassExpression c) {
            Span s = span(c);
            if (s == null) return;
            String n = Sym.simple(c.getType().getName());
            for (int i = Text.find(text.s, n, s.start()); i >= 0 && i < s.end(); i = Text.find(text.s, n, i + 1)) {
                add(new Span(i, i + n.length()), Sym.type(c.getType().redirect().getName()), false, c.getType().redirect(), c);
                break;
            }
        }

        @Override public void visitMethodCallExpression(MethodCallExpression c) {
            super.visitMethodCallExpression(c);
            String n = c.getMethodAsString();
            Span s = n == null ? null : exact(c.getMethod(), n);
            if (s == null) return;
            MethodNode t = target(c);
            if (t != null) add(s, sym(t), false, t, c);
            else if (c.isImplicitThis()) { // closure stored in a variable or property
                for (ClassNode k : receivers(c)) if (member(s, k, n, false, c)) return;
            }
        }

        @Override public void visitStaticMethodCallExpression(StaticMethodCallExpression c) {
            super.visitStaticMethodCallExpression(c);
            MethodNode t = c.getNodeMetaData(StaticTypesMarker.DIRECT_METHOD_CALL_TARGET);
            if (t == null) t = pick(c.getOwnerType().getMethods(c.getMethod()), c.getArguments());
            Span full = span(c);
            if (t == null || full == null) return;
            int i = Text.find(text.s, c.getMethod(), full.start());
            if (i >= 0 && i < full.end()) add(new Span(i, i + c.getMethod().length()), sym(t), false, t, c);
        }

        @Override public void visitConstructorCallExpression(ConstructorCallExpression c) {
            if (!c.isSpecialCall()) {
                ClassNode t = c.getType();
                typeRef(t);
                MethodNode k = c.getNodeMetaData(StaticTypesMarker.DIRECT_METHOD_CALL_TARGET);
                Span s = span(t);
                if (s == null && span(c) != null) {
                    int i = Text.find(text.s, Sym.simple(t.getName()), span(c).start());
                    if (i >= 0 && i < span(c).end()) s = new Span(i, i + Sym.simple(t.getName()).length());
                }
                if (s != null && t.redirect().isResolved() | t.redirect().isPrimaryClassNode()) {
                    int i = Text.find(text.s, Sym.simple(t.getName()), s.start());
                    if (i >= 0 && i < s.end() + 1) {
                        Span w = new Span(i, i + Sym.simple(t.getName()).length());
                        add(w, Sym.type(t.redirect().getName()), false, t.redirect(), c);
                        if (k != null && k.getDeclaringClass() != null) add(w, sym(k), false, k, c);
                    }
                }
            }
            super.visitConstructorCallExpression(c);
        }

        @Override public void visitCastExpression(CastExpression c) { typeRef(c.getType()); super.visitCastExpression(c); }

        @Override public void visitDeclarationExpression(DeclarationExpression d) {
            visitAnnotations(d);
            super.visitDeclarationExpression(d);
        }

        @Override public void visitBinaryExpression(BinaryExpression e) {
            super.visitBinaryExpression(e);
        }

        @Override public void visitArrayExpression(ArrayExpression a) { typeRef(a.getElementType()); super.visitArrayExpression(a); }

        @Override public void visitMethodPointerExpression(MethodPointerExpression p) {
            super.visitMethodPointerExpression(p);
            String n = p.getMethodName() instanceof ConstantExpression k ? k.getText() : null;
            Span s = n == null ? null : exact(p.getMethodName(), n);
            ClassNode t = receiver(p.getExpression(), false);
            if (s == null || t == null) return;
            for (ClassNode h : Members.hierarchy(t)) for (MethodNode m : h.getDeclaredMethods(n)) { add(s, sym(m), false, m, p); return; }
        }

        @Override public void visitMapEntryExpression(MapEntryExpression e) {
            super.visitMapEntryExpression(e);
        }
    }

    Span parameterName(Parameter p) {
        Span s = span(p);
        if (s == null) return null;
        Span t = span(p.getOriginType());
        int from = t != null && t.end() <= s.end() ? t.end() : s.start();
        int i = Text.find(text.s, p.getName(), from);
        return i < 0 || i >= Math.max(s.end(), from + 1) ? null : new Span(i, i + p.getName().length());
    }

    /** Span of a node whose source text is (or contains, for quotes and "$x") exactly the name. */
    Span exact(ASTNode n, String name) {
        Span s = span(n);
        if (s == null) return null;
        for (int i = s.start(); i <= s.start() + 3 && i + name.length() <= text.s.length(); i++)
            if (text.s.startsWith(name, i)) return new Span(i, i + name.length());
        return null;
    }

    /** Receiver type of obj.x; a class expression means the class itself. */
    ClassNode receiver(Expression obj, boolean spread) {
        if (obj instanceof ClassExpression c) return c.getType();
        ClassNode t = typeOf(obj);
        return spread && t != null ? component(t) : t;
    }

    static ClassNode component(ClassNode t) {
        if (t == null) return null;
        if (t.isArray()) return t.getComponentType();
        try {
            ClassNode it = ClassHelper.make(Iterable.class);
            if (!t.equals(it) && !t.implementsInterface(it)) return null;
            ClassNode p = org.codehaus.groovy.ast.tools.GenericsUtils.parameterizeType(t, it);
            GenericsType[] g = p.getGenericsTypes();
            if (g == null || g.length != 1) return null;
            return g[0].isWildcard() && g[0].getUpperBounds() != null ? g[0].getUpperBounds()[0] : g[0].getType();
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
    }

    MethodNode target(MethodCallExpression c) {
        MethodNode t = c.getNodeMetaData(StaticTypesMarker.DIRECT_METHOD_CALL_TARGET);
        if (t != null) return t;
        if (c.getMethodTarget() != null) return c.getMethodTarget();
        String n = c.getMethodAsString();
        ClassNode r = c.isImplicitThis() ? enclosing(c) : receiver(c.getObjectExpression(), c.isSpreadSafe());
        if (r == null || n == null) return null;
        List<MethodNode> found = new ArrayList<>();
        for (ClassNode o = r; o != null && found.isEmpty(); o = c.isImplicitThis() ? o.getOuterClass() : null)
            for (ClassNode h : Members.hierarchy(o)) found.addAll(h.getDeclaredMethods(n));
        return pick(found, c.getArguments());
    }

    private static MethodNode pick(List<MethodNode> ms, Expression args) {
        int n = args instanceof TupleExpression t ? t.getExpressions().size() : 1;
        for (MethodNode m : ms) if (m.getParameters().length == n) return m;
        return ms.isEmpty() ? null : ms.get(0);
    }

    /** Innermost class around a node. */
    ClassNode enclosing(ASTNode n) {
        ClassNode best = null;
        Span at = span(n), bs = null;
        if (module != null && at != null) for (ClassNode c : module.getClasses()) {
            Span s = span(c);
            if (c.isScript() && best == null) best = c;
            if (s != null && s.start() <= at.start() && at.end() <= s.end() && (bs == null || s.start() >= bs.start())) { best = c; bs = s; }
        }
        return best;
    }

    static List<ImportNode> imports(ModuleNode m) {
        List<ImportNode> l = new ArrayList<>(m.getImports());
        l.addAll(m.getStaticImports().values());
        l.addAll(m.getStarImports());
        l.addAll(m.getStaticStarImports().values());
        return l;
    }

    @Override public Set<Sym> family(Ref r) {
        Set<Sym> out = new LinkedHashSet<>();
        out.add(r.sym());
        if (r.target() instanceof MethodNode m && !(m instanceof ConstructorNode) && !(m instanceof ExtensionMethodNode) && !m.isStatic())
            for (ClassNode c : Members.hierarchy(m.getDeclaringClass()))
                for (MethodNode x : c.getDeclaredMethods(m.getName())) if (x.getParameters().length == m.getParameters().length && !x.isPrivate()) out.add(sym(x));
        return out;
    }

    @Override public Map<String, Set<String>> supertypes() {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        if (module != null) for (ClassNode c : module.getClasses()) {
            Set<String> s = new LinkedHashSet<>();
            for (ClassNode h : Members.hierarchy(c)) if (h != c) s.add(h.redirect().getName());
            out.put(c.getName(), s);
        }
        return out;
    }

    @Override public String describe(Ref r) {
        Object t = r.target();
        if (t instanceof ClassNode c) {
            String k = c.isAnnotationDefinition() ? "@interface" : c.isInterface() ? "interface" : c.isEnum() ? "enum" : "class";
            return k + " " + c.getName().replace('$', '.');
        }
        if (t instanceof ExtensionMethodNode x) return Members.show(x.getReturnType()) + " " + x.getName() + Members.signature(x) + "\n// extension on " + Members.show(x.getDeclaringClass());
        if (t instanceof MethodNode m) {
            String ret = m instanceof ConstructorNode ? Sym.simple(m.getDeclaringClass().getName()) : (m.isDynamicReturnType() ? "def" : Members.show(m.getReturnType())) + " " + (GroovyDecls.isIdentifier(m.getName()) ? m.getName() : "\"" + m.getName() + "\"");
            return (m.isStatic() ? "static " : "") + ret + Members.signature(m) + "\n// " + m.getDeclaringClass().getName();
        }
        if (t instanceof FieldNode f) {
            ClassNode x = null;
            if (f.isDynamicTyped()) for (Checker c : checkers) if (x == null) x = c.fieldType(f);
            return (f.isStatic() ? "static " : "") + Members.show(x == null ? f.getType() : x) + " " + f.getName() + "\n// " + f.getDeclaringClass().getName();
        }
        if (t instanceof Checker.DataVar d) return Members.show(d.type) + " " + d.name + "\n// data variable";
        ClassNode x = r.node() instanceof Expression e ? typeOf(e) : null;
        if (t instanceof Parameter p) return Members.show(x != null ? x : p.getType()) + " " + p.getName() + "\n// parameter";
        if (t instanceof VariableExpression v) return Members.show(x != null ? x : typeOf(v)) + " " + v.getName() + "\n// local variable";
        return r.sym().name();
    }

    private JsonObject diagnostic(SyntaxException x, String code) {
        int s = text.offset(x.getStartLine() - 1, x.getStartColumn() - 1), e = text.offset(x.getEndLine() - 1, x.getEndColumn() - 1);
        if (e <= s) { Span w = text.word(s); e = w != null ? w.end() : Math.min(s + 1, text.s.length()); }
        String m = x.getOriginalMessage().replaceAll("\\s*@ line \\d+, column \\d+\\.?\\s*$", "").trim();
        return J.obj("range", text.range(s, e), "severity", 1, "source", "groovy", "code", code, "message", m);
    }

    @Override public List<JsonObject> diagnostics() {
        List<JsonObject> out = new ArrayList<>();
        for (SyntaxException x : syntaxErrors) out.add(diagnostic(x, "syntax"));
        // After a repair, semantic findings refer to lines the user hasn't finished typing.
        if (!syntaxErrors.isEmpty()) return out;
        for (SyntaxException x : errors) out.add(diagnostic(x, "semantic"));
        Set<Object> seen = new HashSet<>();
        for (Checker c : checkers) for (Checker.Problem p : c.problems) {
            Span s = span(p.node());
            if (s == null || !p.strict() && !worthMentioning(p)) continue;
            ASTNode at = p.node() instanceof MethodCallExpression m ? m.getMethod() : p.node() instanceof PropertyExpression q ? q.getProperty() : p.node();
            Span a = span(at) == null ? s : span(at);
            if (!seen.add(a)) continue;
            String msg = p.message().replace(" Please check if the declared type is correct and if the method exists.", "");
            out.add(J.obj("range", text.range(a), "severity", p.strict() ? 1 : 3, "source", "groovy", "code", p.strict() ? "static" : "unresolved", "message", msg));
        }
        return out;
    }

    /** In dynamic code only unresolved members on known receivers are reported. */
    private boolean worthMentioning(Checker.Problem p) {
        String m = p.message();
        if (m.startsWith("Cannot find matching method ")) {
            if (m.startsWith("Cannot find matching method java.lang.Object#")) return false;
            if (!(p.node() instanceof MethodCallExpression c)) return false;
            if (target(c) != null && !sameArity(c)) return true;
            if (target(c) != null || c.isImplicitThis()) return false;
            return concrete(receiver(c.getObjectExpression(), false));
        }
        if (m.startsWith("No such property: ") && p.node() instanceof PropertyExpression e) {
            ClassNode t = receiver(e.getObjectExpression(), e.isSpreadSafe());
            return concrete(t) && component(t) == null && Members.property(t, e.getPropertyAsString(), true) == null;
        }
        return false;
    }

    private boolean sameArity(MethodCallExpression c) {
        MethodNode t = target(c);
        int n = c.getArguments() instanceof TupleExpression a ? a.getExpressions().size() : 1;
        int k = t.getParameters().length;
        return k == n || k > 0 && t.getParameters()[k - 1].getType().isArray() || n > 0 && c.getArguments() instanceof TupleExpression a && a.getExpression(0) instanceof MapExpression || n == 0 && k == 1
                || Arrays.stream(t.getParameters()).anyMatch(Parameter::hasInitialExpression);
    }

    /** A type whose members are fully known statically. */
    private static boolean concrete(ClassNode t) {
        if (t == null || ClassHelper.isObjectType(t) || t.isGenericsPlaceHolder()) return false;
        for (ClassNode h : Members.hierarchy(t)) {
            if (Set.of("java.util.Map", "groovy.util.Expando", "groovy.util.GroovyObjectSupport", "groovy.lang.Script", "java.lang.Class", "groovy.lang.Closure").contains(h.getName())) return false;
            for (String n : new String[] {"propertyMissing", "methodMissing", "invokeMethod", "getProperty"})
                for (MethodNode m : h.getDeclaredMethods(n)) if (!h.getName().equals("groovy.lang.GroovyObject") && m.getLineNumber() > 0) return false;
        }
        return true;
    }

    public String typeName(Ref r) {
        ClassNode t = r.target() instanceof MethodNode m ? m.getReturnType() : r.target() instanceof Checker.DataVar d ? d.type
                : r.node() instanceof Expression e ? typeOf(e) : r.target() instanceof Variable v ? v.getType() : null;
        if (t != null && ClassHelper.isObjectType(t) && r.target() instanceof FieldNode f) for (Checker c : checkers) if (c.fieldType(f) != null) t = c.fieldType(f);
        while (t != null && t.isArray()) t = t.getComponentType();
        return t == null ? null : t.redirect().getName();
    }

    /** {type index, modifier bits} in Engine.TOKEN_TYPES order. */
    public static int[] tokenKind(Ref r) {
        Object t = r.target();
        if (t instanceof ClassNode c) return new int[] {c.isAnnotationDefinition() ? 9 : c.isInterface() ? 1 : c.isEnum() ? 2 : 0, 0};
        if (t instanceof ConstructorNode) return new int[] {0, 0};
        if (t instanceof MethodNode m) {
            if (!GroovyDecls.isIdentifier(m.getName())) return null; // feature names stay strings
            return new int[] {r.node() instanceof PropertyExpression || r.node() instanceof VariableExpression ? 6 : 8, m.isStatic() ? 2 : 0};
        }
        if (t instanceof FieldNode f) return new int[] {f.isEnum() ? 7 : 6, (f.isStatic() ? 2 : 0) | (f.isFinal() ? 4 : 0)};
        if (t instanceof PropertyNode) return new int[] {6, 0};
        if (t instanceof Parameter || t instanceof Checker.DataVar) return new int[] {4, 0};
        return new int[] {5, 0};
    }

    public void inlays(int from, int to, java.util.function.BiConsumer<Integer, String> out) {
        for (Ref r : refs()) {
            if (r.span().start() < from || r.span().end() > to) continue;
            if (r.decl() && r.target() instanceof VariableExpression v && v.isDynamicTyped()) type(r, typeOf(v), out);
            else if (r.decl() && r.target() instanceof FieldNode f && f.isDynamicTyped()) { for (Checker c : checkers) if (c.fieldType(f) != null) { type(r, c.fieldType(f), out); break; } }
            else if (!r.decl() && r.target() instanceof MethodNode m && r.node() instanceof MethodCall c && c.getArguments() instanceof TupleExpression a) {
                Parameter[] ps = m.getParameters();
                for (int i = 0; i < a.getExpressions().size() && i < ps.length; i++) {
                    Expression e = a.getExpression(i);
                    if (!(e instanceof ConstantExpression) || ps.length < 2 && !(((ConstantExpression) e).isNullExpression() || ((ConstantExpression) e).getValue() instanceof Boolean) || span(e) == null || ps[i].getName().matches("(arg|param|p)\\d+")) continue;
                    out.accept(span(e).start(), ps[i].getName() + ":");
                }
            }
        }
    }

    private void type(Ref r, ClassNode t, java.util.function.BiConsumer<Integer, String> out) {
        if (t == null || ClassHelper.isObjectType(t)) return;
        // "new Foo()" already says it.
        String rest = text.s.substring(r.span().end(), text.lineEnd(text.line(r.span().end())));
        if (rest.matches("\\s*=\\s*new\\s.*")) return;
        out.accept(r.span().end(), ": " + Members.show(t));
    }

    /** Reports every method or constructor the call at the offset could mean. */
    public void overloads(int at, Engine.Overload out) {
        for (Ref r : at(at)) {
            List<MethodNode> ms = new ArrayList<>();
            if (r.target() instanceof ClassNode c && r.node() instanceof ConstructorCallExpression) ms.addAll(c.getDeclaredConstructors());
            else if (r.target() instanceof MethodNode m && !(m instanceof ConstructorNode)) {
                ClassNode recv = r.node() instanceof MethodCallExpression c && !c.isImplicitThis() ? receiver(c.getObjectExpression(), c.isSpreadSafe()) : m.getDeclaringClass();
                for (ClassNode h : Members.hierarchy(recv)) for (MethodNode x : h.getDeclaredMethods(m.getName())) if (ms.stream().noneMatch(y -> Members.params(y).equals(Members.params(x)))) ms.add(x);
                if (ms.isEmpty()) ms.add(m);
            } else continue;
            for (MethodNode m : ms) {
                String sig = Members.signature(m);
                String n = m instanceof ConstructorNode ? Sym.simple(m.getDeclaringClass().getName()) : m.getName();
                out.accept(n + sig + (m instanceof ConstructorNode ? "" : ": " + Members.show(m.getReturnType())), split(sig), sym(m));
            }
            return;
        }
        // No unique target with the arguments removed: look the name up on the receiver.
        for (ClassNode c : module == null ? List.<ClassNode>of() : module.getClasses()) {
            CodeVisitorSupport v = new CodeVisitorSupport() {
                @Override public void visitMethodCallExpression(MethodCallExpression e) {
                    Span s = span(e.getMethod());
                    if (s != null && s.start() == at) {
                        ClassNode recv = e.isImplicitThis() ? enclosing(e) : receiver(e.getObjectExpression(), e.isSpreadSafe());
                        Set<Object> seen = new HashSet<>();
                        if (recv != null) for (ClassNode h : Members.hierarchy(recv)) for (MethodNode x : h.getDeclaredMethods(e.getMethodAsString())) if (seen.add(Members.params(x))) out.accept(x.getName() + Members.signature(x) + ": " + Members.show(x.getReturnType()), split(Members.signature(x)), sym(x));
                    }
                    super.visitMethodCallExpression(e);
                }
                @Override public void visitConstructorCallExpression(ConstructorCallExpression e) {
                    Span s = span(e);
                    String n = Sym.simple(e.getType().getName());
                    if (s != null && s.has(at) && text.s.startsWith(n, at)) for (ConstructorNode x : e.getType().redirect().getDeclaredConstructors()) out.accept(n + Members.signature(x), split(Members.signature(x)), sym(x));
                    super.visitConstructorCallExpression(e);
                }
            };
            for (MethodNode m : c.getMethods()) if (m.getCode() != null) m.getCode().visit(v);
        }
    }

    private static List<String> split(String sig) {
        List<String> out = new ArrayList<>();
        int d = 0, from = 1;
        for (int i = 1; i < sig.length(); i++) {
            char k = sig.charAt(i);
            if (k == '<') d++;
            else if (k == '>') d--;
            else if (d == 0 && (k == ',' || i == sig.length() - 1)) { String p = sig.substring(from, i).strip(); if (!p.isEmpty()) out.add(p); from = i + 1; }
        }
        return out;
    }

    private void expressions(java.util.function.Consumer<ASTNode> f) {
        if (module == null) return;
        ClassCodeVisitorSupport v = new ClassCodeVisitorSupport() {
            @Override protected SourceUnit getSourceUnit() { return sourceUnit; }
            @Override public void visitBlockStatement(BlockStatement b) { b.getStatements().forEach(f); super.visitBlockStatement(b); }
            @Override public void visitMethodCallExpression(MethodCallExpression e) { f.accept(e); super.visitMethodCallExpression(e); }
            @Override public void visitPropertyExpression(PropertyExpression e) { f.accept(e); super.visitPropertyExpression(e); }
            @Override public void visitBinaryExpression(BinaryExpression e) { f.accept(e); super.visitBinaryExpression(e); }
            @Override public void visitConstantExpression(ConstantExpression e) { f.accept(e); super.visitConstantExpression(e); }
            @Override public void visitConstructorCallExpression(ConstructorCallExpression e) { f.accept(e); super.visitConstructorCallExpression(e); }
            @Override public void visitListExpression(ListExpression e) { f.accept(e); super.visitListExpression(e); }
            @Override public void visitMapExpression(MapExpression e) { f.accept(e); super.visitMapExpression(e); }
            @Override public void visitGStringExpression(GStringExpression e) { f.accept(e); super.visitGStringExpression(e); }
            @Override public void visitTernaryExpression(TernaryExpression e) { f.accept(e); super.visitTernaryExpression(e); }
            @Override public void visitCastExpression(CastExpression e) { f.accept(e); super.visitCastExpression(e); }
            @Override public void visitClosureExpression(ClosureExpression e) { f.accept(e); super.visitClosureExpression(e); }
            @Override public void visitVariableExpression(VariableExpression e) { f.accept(e); super.visitVariableExpression(e); }
        };
        for (ClassNode c : module.getClasses()) if (c.getOuterClass() == null) v.visitClass(c);
    }

    @Override public Expr expression(int a, int b) {
        Expr[] r = {null};
        expressions(n -> {
            Span s = span(n);
            if (r[0] == null && n instanceof Expression e && s != null && s.start() == a && s.end() == b) {
                ClassNode t = typeOf(e);
                r[0] = new Expr(s, t == null || ClassHelper.isObjectType(t) ? "def" : Members.show(t));
            }
        });
        return r[0];
    }

    @Override public Span statement(int offset) {
        Span[] r = {null};
        expressions(n -> {
            Span s = n instanceof Statement ? span(n) : null;
            if (s != null && s.has(offset) && (r[0] == null || s.end() - s.start() <= r[0].end() - r[0].start())) r[0] = s;
        });
        return r[0];
    }

    @Override public String typeText(Ref r) {
        ClassNode t = r.target() instanceof MethodNode m ? m.getReturnType() : r.target() instanceof Checker.DataVar d ? d.type : r.node() instanceof Expression e ? typeOf(e) : r.target() instanceof Variable v ? v.getType() : null;
        return t == null || ClassHelper.isObjectType(t) ? "def" : Members.show(t);
    }

    /** Source of every inherited abstract method the class doesn't implement; referenced types go to imports. */
    public List<String> missing(String type, Set<String> imports) {
        List<String> out = new ArrayList<>();
        if (module == null) return out;
        for (ClassNode c : module.getClasses()) {
            if (!c.getName().equals(type) || (c.getModifiers() & 0x400) != 0) continue;
            for (MethodNode m : c.getAbstractMethods() == null ? List.<MethodNode>of() : c.getAbstractMethods()) {
                if (m.getDeclaringClass().getName().equals("groovy.lang.GroovyObject") || m.getDeclaringClass() == c) continue;
                List<ClassNode> used = new ArrayList<>(List.of(m.getReturnType()));
                for (Parameter p : m.getParameters()) used.add(p.getType());
                for (ClassNode t : used) { while (t.isArray()) t = t.getComponentType(); if (!ClassHelper.isPrimitiveType(t) && !t.isGenericsPlaceHolder()) imports.add(t.redirect().getName().replace('$', '.')); }
                out.add("@Override\n" + Members.show(m.getReturnType()) + " " + m.getName() + Members.signature(m) + " {\n\tthrow new UnsupportedOperationException()\n}");
            }
        }
        return out;
    }
}
