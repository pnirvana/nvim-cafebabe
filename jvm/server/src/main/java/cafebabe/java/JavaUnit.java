package cafebabe.java;

import cafebabe.*;
import cafebabe.Sources.Source;
import cafebabe.Sym.Ref;
import cafebabe.Text.Span;

import com.google.gson.JsonObject;
import com.sun.source.tree.*;
import com.sun.source.util.*;
import com.sun.tools.javac.api.JavacTaskImpl;
import com.sun.tools.javac.api.JavacTrees;
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.TreeInfo;

import java.util.*;

import javax.lang.model.element.*;
import javax.lang.model.type.*;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.*;

/** One attributed Java file. */
public final class JavaUnit implements Unit {
    public Source source;
    public Text text;
    public JavacTaskImpl task;
    public CompilationUnitTree cu;
    public Trees trees;
    public Elements elements;
    public Types types;
    public SourcePositions pos;
    public List<Diagnostic<? extends JavaFileObject>> diagnostics = new ArrayList<>();

    public int start(Tree t) { return (int) pos.getStartPosition(cu, t); }
    public int end(Tree t) { return (int) pos.getEndPosition(cu, t); }

    public Span span(Tree t) {
        int s = start(t), e = end(t);
        return s < 0 || e < s ? null : new Span(s, e);
    }

    public Element element(TreePath p) { return p == null ? null : trees.getElement(p); }
    public TypeMirror type(TreePath p) { return p == null ? null : trees.getTypeMirror(p); }

    /** Deepest path whose source range contains the offset. */
    public TreePath pathAt(int offset) {
        TreePath[] best = {null};
        new TreePathScanner<Void, Void>() {
            @Override public Void scan(Tree t, Void v) {
                if (t == null) return null;
                int s = start(t), e = end(t);
                // Synthetic nodes (Lombok, default constructors) have no usable range but may have real children.
                if (s >= 0 && e >= s && (offset < s || offset > e)) return null;
                if (s >= 0 && e >= s) {
                    TreePath p = getCurrentPath() == null ? new TreePath(cu) : new TreePath(getCurrentPath(), t);
                    if (best[0] == null || !(t instanceof ModifiersTree)) {
                        Span old = best[0] == null ? null : span(best[0].getLeaf());
                        if (old == null || e - s <= old.end() - old.start()) best[0] = p;
                    }
                }
                return super.scan(t, v);
            }
            @Override public Void visitErroneous(ErroneousTree t, Void v) { return scan(t.getErrorTrees(), v); }
        }.scan(new TreePath(cu), null);
        return best[0];
    }

    /** Range of the identifier a tree declares or refers to; null when it has none in the source. */
    public Span name(Tree t) {
        int p;
        String n;
        switch (t) {
            case ClassTree c -> { n = c.getSimpleName().toString(); p = TreeInfo.diagnosticPositionFor(((JCTree.JCClassDecl) c).sym, (JCTree) t).getStartPosition(); p = after(c.getModifiers(), p); }
            case MethodTree m -> { n = m.getName().toString(); p = ((JCTree) t).pos; if (n.equals("<init>")) { n = owner(t); } }
            case VariableTree v -> { n = v.getName().toString(); p = ((JCTree) t).pos; }
            case IdentifierTree i -> { n = i.getName().toString(); p = start(t); }
            case MemberSelectTree s -> { n = s.getIdentifier().toString(); p = end(s.getExpression()); }
            case MemberReferenceTree r -> { n = r.getName().toString(); p = end(r.getQualifierExpression()); if (n.equals("<init>")) n = "new"; }
            case LabeledStatementTree l -> { n = l.getLabel().toString(); p = start(t); }
            case TypeParameterTree tp -> { n = tp.getName().toString(); p = start(t); }
            default -> { return null; }
        }
        if (p < 0 || n.isEmpty()) return null;
        int i = Text.find(text.s, n, p);
        int limit = Math.max(end(t), p) + 1;
        return i < 0 || i + n.length() > limit + 1 ? null : new Span(i, i + n.length());
    }

    private int after(Tree modifiers, int p) { int e = end(modifiers); return e > p ? e : p; }

    private String owner(Tree ctor) {
        String[] n = {""};
        new TreeScanner<Void, String>() {
            @Override public Void visitClass(ClassTree c, String o) { return super.visitClass(c, c.getSimpleName().toString()); }
            @Override public Void visitMethod(MethodTree m, String o) { if (m == ctor) n[0] = o; return super.visitMethod(m, o); }
        }.scan(cu, "");
        return n[0];
    }

    public Scope scope(TreePath p) {
        for (; p != null; p = p.getParentPath()) {
            try {
                return ((JavacTrees) trees).getScope(p);
            } catch (RuntimeException | AssertionError e) { /* some trees have no scope: widen */ }
        }
        return null;
    }

    @Override public Source source() { return source; }
    @Override public Text text() { return text; }

    // ---- symbols

    public String binary(TypeElement t) { return elements.getBinaryName(t).toString(); }

    public String erased(TypeMirror t) {
        TypeMirror e = types.erasure(t);
        return switch (e.getKind()) {
            case ARRAY -> erased(((ArrayType) e).getComponentType()) + "[]";
            case DECLARED -> binary((TypeElement) ((DeclaredType) e).asElement());
            case ERROR, TYPEVAR, NONE -> "java.lang.Object";
            default -> e.getKind().name().toLowerCase(Locale.ROOT);
        };
    }

    private final Map<Element, Span> locals = new IdentityHashMap<>();

    public Sym sym(Element e) {
        if (e == null) return null;
        switch (e.getKind()) {
            case PACKAGE: return Sym.pkg(e.toString());
            case CLASS, INTERFACE, ENUM, RECORD, ANNOTATION_TYPE: {
                if (e.asType().getKind() == TypeKind.ERROR) return null;
                String b = binary((TypeElement) e);
                return b.isEmpty() ? null : Sym.type(b);
            }
            case METHOD, CONSTRUCTOR: {
                if (!(e.getEnclosingElement() instanceof TypeElement o)) return null;
                List<String> ps = new ArrayList<>();
                for (VariableElement p : ((ExecutableElement) e).getParameters()) ps.add(erased(p.asType()));
                return Sym.method(binary(o), e.getSimpleName().toString(), ps);
            }
            case FIELD, ENUM_CONSTANT: {
                return e.getEnclosingElement() instanceof TypeElement o ? Sym.field(binary(o), e.getSimpleName().toString()) : null;
            }
            case RECORD_COMPONENT: return Sym.field(binary((TypeElement) e.getEnclosingElement()), e.getSimpleName().toString());
            default: {
                Span s = locals.get(e);
                return s == null || source == null ? null : Sym.local(source.path, e.getSimpleName().toString(), s.start());
            }
        }
    }

    private List<Ref> refs;

    @Override public List<Ref> refs() {
        if (refs != null) return refs;
        Map<Object, Ref> out = new LinkedHashMap<>();
        TreePath root = new TreePath(cu);
        new TreePathScanner<Void, Void>() {
            @Override public Void visitVariable(VariableTree v, Void x) {
                Element e = trees.getElement(getCurrentPath());
                Span s = e == null || start(v) < 0 ? null : name(v);
                if (s != null && e.getKind() != ElementKind.FIELD && e.getKind() != ElementKind.ENUM_CONSTANT) locals.put(e, s);
                return super.visitVariable(v, x);
            }
            @Override public Void visitTypeParameter(TypeParameterTree t, Void x) {
                Element e = trees.getElement(getCurrentPath());
                if (e != null && name(t) != null) locals.put(e, name(t));
                return super.visitTypeParameter(t, x);
            }
        }.scan(root, null);
        new TreePathScanner<Void, Void>() {
            void add(Tree t, Element e, boolean decl) {
                Span s = start(t) < 0 && !(t instanceof ClassTree) ? null : name(t);
                Sym y = s == null ? null : sym(e);
                if (y == null || !text.sub(s).equals(y.word()) && !text.sub(s).equals("new")) return;
                out.putIfAbsent(List.of(s, y.kind(), y.name()), new Ref(s, y, decl, e, getCurrentPath()));
            }
            @Override public Void visitIdentifier(IdentifierTree t, Void x) { add(t, trees.getElement(getCurrentPath()), false); return super.visitIdentifier(t, x); }
            @Override public Void visitMemberSelect(MemberSelectTree t, Void x) {
                Element e = trees.getElement(getCurrentPath());
                // Static imports have no element of their own.
                if (e == null && getCurrentPath().getParentPath() != null && getCurrentPath().getParentPath().getLeaf() instanceof ImportTree i && i.isStatic()
                        && trees.getElement(new TreePath(getCurrentPath(), t.getExpression())) instanceof TypeElement o)
                    for (Element m : elements.getAllMembers(o)) if (m.getSimpleName().equals(t.getIdentifier())) { e = m; break; }
                add(t, e, false);
                return super.visitMemberSelect(t, x);
            }
            @Override public Void visitMemberReference(MemberReferenceTree t, Void x) { add(t, trees.getElement(getCurrentPath()), false); return super.visitMemberReference(t, x); }
            @Override public Void visitNewClass(NewClassTree t, Void x) {
                Element c = trees.getElement(getCurrentPath());
                Tree id = t.getIdentifier() instanceof ParameterizedTypeTree p ? p.getType() : t.getIdentifier();
                if (id instanceof AnnotatedTypeTree a) id = a.getUnderlyingType();
                super.visitNewClass(t, x);
                if (c instanceof ExecutableElement && t.getClassBody() == null) add(id, c, false);
                return null;
            }
            @Override public Void visitClass(ClassTree t, Void x) { add(t, trees.getElement(getCurrentPath()), true); return super.visitClass(t, x); }
            @Override public Void visitMethod(MethodTree t, Void x) { add(t, trees.getElement(getCurrentPath()), true); return super.visitMethod(t, x); }
            @Override public Void visitVariable(VariableTree t, Void x) { add(t, trees.getElement(getCurrentPath()), true); return super.visitVariable(t, x); }
            @Override public Void visitTypeParameter(TypeParameterTree t, Void x) { add(t, trees.getElement(getCurrentPath()), true); return super.visitTypeParameter(t, x); }
        }.scan(root, null);
        refs = new ArrayList<>(out.values());
        refs.sort(Comparator.comparingInt(r -> r.span().start()));
        return refs;
    }

    @Override public Set<Sym> family(Ref r) {
        Set<Sym> out = new LinkedHashSet<>();
        out.add(r.sym());
        if (r.target() instanceof ExecutableElement m && m.getKind() == ElementKind.METHOD && !m.getModifiers().contains(Modifier.STATIC) && !m.getModifiers().contains(Modifier.PRIVATE)) {
            TypeElement o = (TypeElement) m.getEnclosingElement();
            for (TypeElement s : supers(o)) for (Element x : s.getEnclosedElements())
                if (x instanceof ExecutableElement y && y.getSimpleName().equals(m.getSimpleName()) && elements.overrides(m, y, o)) out.add(sym(y));
        }
        return out;
    }

    /** All supertypes, nearest first, excluding the type itself. */
    public Set<TypeElement> supers(TypeElement t) {
        Set<TypeElement> out = new LinkedHashSet<>();
        Deque<TypeElement> q = new ArrayDeque<>(List.of(t));
        while (!q.isEmpty()) {
            TypeElement c = q.poll();
            List<TypeMirror> up = new ArrayList<>(c.getInterfaces());
            up.add(0, c.getSuperclass());
            for (TypeMirror m : up) if (m instanceof DeclaredType d && d.getKind() == TypeKind.DECLARED && out.add((TypeElement) d.asElement())) q.add((TypeElement) d.asElement());
        }
        TypeElement o = elements.getTypeElement("java.lang.Object");
        if (o != null && !t.equals(o)) out.add(o);
        return out;
    }

    @Override public Map<String, Set<String>> supertypes() {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        for (Ref r : refs()) if (r.decl() && r.target() instanceof TypeElement t) {
            Set<String> s = new LinkedHashSet<>();
            for (TypeElement x : supers(t)) s.add(binary(x));
            out.put(r.sym().owner(), s);
        }
        return out;
    }

    // ---- presentation

    private static final java.util.regex.Pattern QUALIFIER = java.util.regex.Pattern.compile("\\b(?:[a-z_][\\w$]*\\.)+(?=[A-Z])");
    private static final java.util.regex.Pattern ANNOTATION = java.util.regex.Pattern.compile("@[\\w.]+(\\([^)]*\\))?\\s*");

    public static String show(TypeMirror t) {
        if (t == null) return "?";
        String s = ANNOTATION.matcher(t.toString()).replaceAll("");
        return QUALIFIER.matcher(s).replaceAll("").replace(",", ", ").replace(",  ", ", ");
    }

    public static String signature(ExecutableElement m, ExecutableType as) {
        StringJoiner j = new StringJoiner(", ", "(", ")");
        List<? extends VariableElement> ps = m.getParameters();
        for (int i = 0; i < ps.size(); i++) {
            String t = show(as == null ? ps.get(i).asType() : as.getParameterTypes().get(i));
            if (m.isVarArgs() && i == ps.size() - 1 && t.endsWith("[]")) t = t.substring(0, t.length() - 2) + "...";
            j.add(t + " " + ps.get(i).getSimpleName());
        }
        return j.toString();
    }

    public String describe(Element e) {
        StringBuilder sb = new StringBuilder();
        for (Modifier m : e.getModifiers()) if (m != Modifier.PUBLIC || !(e instanceof TypeElement)) sb.append(m).append(' ');
        switch (e) {
            case TypeElement t -> {
                sb.append(switch (t.getKind()) { case INTERFACE -> "interface "; case ENUM -> "enum "; case RECORD -> "record "; case ANNOTATION_TYPE -> "@interface "; default -> "class "; });
                sb.append(show(t.asType()));
                if (t.getKind() == ElementKind.RECORD) sb.append(String.join(", ", t.getRecordComponents().stream().map(c -> show(c.asType()) + " " + c.getSimpleName()).toList()).transform(x -> "(" + x + ")").toString());
                if (t.getSuperclass().getKind() == TypeKind.DECLARED && !t.getSuperclass().toString().matches("java\\.lang\\.(Object|Record|Enum<.*)")) sb.append(" extends ").append(show(t.getSuperclass()));
                if (!t.getInterfaces().isEmpty()) sb.append(t.getKind() == ElementKind.INTERFACE ? " extends " : " implements ").append(String.join(", ", t.getInterfaces().stream().map(JavaUnit::show).toList()));
                sb.append("\n// ").append(elements.getPackageOf(t));
            }
            case ExecutableElement m -> {
                if (!m.getTypeParameters().isEmpty()) sb.append('<').append(String.join(", ", m.getTypeParameters().stream().map(Object::toString).toList())).append("> ");
                String owner = m.getEnclosingElement().getSimpleName().toString();
                sb.append(m.getKind() == ElementKind.CONSTRUCTOR ? owner : show(m.getReturnType()) + " " + m.getSimpleName()).append(signature(m, null));
                if (!m.getThrownTypes().isEmpty()) sb.append(" throws ").append(String.join(", ", m.getThrownTypes().stream().map(JavaUnit::show).toList()));
                sb.append("\n// ").append(m.getEnclosingElement());
            }
            case VariableElement v -> {
                sb.append(show(v.asType())).append(' ').append(v.getSimpleName());
                if (v.getConstantValue() != null) sb.append(" = ").append(elements.getConstantExpression(v.getConstantValue()));
                sb.append(v.getKind().isField() ? "\n// " + v.getEnclosingElement() : v.getKind() == ElementKind.PARAMETER ? "\n// parameter" : "\n// local variable");
            }
            default -> sb.append(e.getKind().name().toLowerCase(Locale.ROOT).replace('_', ' ')).append(' ').append(e);
        }
        return sb.toString();
    }

    @Override public String describe(Ref r) { return r.target() instanceof Element e ? describe(e) : r.sym().name(); }

    @Override public List<JsonObject> diagnostics() {
        List<JsonObject> out = new ArrayList<>();
        for (Diagnostic<? extends JavaFileObject> d : diagnostics) {
            // Lombok-generated code has no position worth showing.
            if (d.getPosition() == Diagnostic.NOPOS || d.getKind() == Diagnostic.Kind.NOTE) continue;
            String m = d.getMessage(Locale.ENGLISH);
            if (m.contains("$lombok")) continue;
            int s = (int) d.getStartPosition(), e = (int) d.getEndPosition(), p = (int) d.getPosition();
            // Point at the offending name rather than a whole qualified call or class body.
            if (text.line(Math.min(s, text.s.length())) != text.line(Math.min(e, text.s.length())) || d.getCode().contains("cant.resolve") || d.getCode().contains("cant.apply")) {
                int q = p;
                if (q < text.s.length() && text.s.charAt(q) == '.') q++;
                Span w = text.word(q);
                if (d.getCode().contains("does.not.override")) { Span n = text.word(Math.max(text.s.indexOf("class ", q), q) + 6); if (n != null) w = n; }
                if (w != null) { s = w.start(); e = w.end(); } else { s = p; e = Math.min(p + 1, text.s.length()); }
            }
            if (e <= s) e = Math.min(s + 1, text.s.length());
            boolean deprecated = d.getCode().contains("has.been.deprecated");
            JsonObject j = J.obj("range", text.range(s, e), "severity", d.getKind() == Diagnostic.Kind.ERROR ? 1 : deprecated ? 4 : 2, "source", "java", "code", d.getCode(), "message", m);
            if (deprecated) j.add("tags", J.arr(List.of(2)));
            out.add(j);
        }
        return out;
    }

    public void inlays(int from, int to, java.util.function.BiConsumer<Integer, String> out) {
        new TreePathScanner<Void, Void>() {
            @Override public Void scan(Tree t, Void v) {
                if (t != null && start(t) >= 0 && (end(t) < from || start(t) > to)) return null;
                return super.scan(t, v);
            }
            @Override public Void visitVariable(VariableTree t, Void x) {
                Span n = name(t);
                Element e = trees.getElement(getCurrentPath());
                boolean lambda = getCurrentPath().getParentPath().getLeaf() instanceof LambdaExpressionTree && start(t.getType()) < 0;
                boolean var = n != null && text.s.substring(Math.max(0, Math.min(start(t), n.start())), n.start()).matches("(?s).*\\bvar\\s+");
                if (n != null && e != null && var && !(t.getInitializer() instanceof NewClassTree) && e.asType().getKind() != TypeKind.ERROR) out.accept(n.end(), ": " + show(e.asType()));
                return lambda ? null : super.visitVariable(t, x);
            }
            @Override public Void visitMethodInvocation(MethodInvocationTree t, Void x) { args(t.getArguments()); return super.visitMethodInvocation(t, x); }
            @Override public Void visitNewClass(NewClassTree t, Void x) { args(t.getArguments()); return super.visitNewClass(t, x); }
            private void args(List<? extends ExpressionTree> as) {
                if (!(trees.getElement(getCurrentPath()) instanceof ExecutableElement m)) return;
                for (int i = 0; i < as.size() && i < m.getParameters().size(); i++) {
                    ExpressionTree a = as.get(i);
                    String n = m.getParameters().get(i).getSimpleName().toString();
                    if (m.isVarArgs() && i == m.getParameters().size() - 1) break;
                    if (!(a instanceof LiteralTree) || as.size() < 2 && a.getKind() != Tree.Kind.NULL_LITERAL && a.getKind() != Tree.Kind.BOOLEAN_LITERAL || n.matches("(arg|param|p)\\d+") || n.length() < 2) continue;
                    out.accept(start(a), n + ":");
                }
            }
        }.scan(new TreePath(cu), null);
    }

    /** Reports every method or constructor the call at the offset could mean. */
    public void overloads(int at, Engine.Overload out) {
        TreePath p = pathAt(at);
        while (p != null && !(p.getLeaf() instanceof MethodInvocationTree) && !(p.getLeaf() instanceof NewClassTree)) p = p.getParentPath();
        if (p == null) return;
        List<ExecutableElement> ms = new ArrayList<>();
        DeclaredType in = null;
        if (p.getLeaf() instanceof NewClassTree n) {
            if (type(new TreePath(p, n.getIdentifier())) instanceof DeclaredType d) { in = d; for (Element e : d.asElement().getEnclosedElements()) if (e.getKind() == ElementKind.CONSTRUCTOR) ms.add((ExecutableElement) e); }
        } else {
            ExpressionTree sel = ((MethodInvocationTree) p.getLeaf()).getMethodSelect();
            if (sel instanceof MemberSelectTree m) {
                TypeMirror t = type(new TreePath(new TreePath(p, m), m.getExpression()));
                while (t instanceof TypeVariable v) t = v.getUpperBound();
                if (t instanceof DeclaredType d && d.getKind() == TypeKind.DECLARED) { in = d; add((TypeElement) d.asElement(), m.getIdentifier().toString(), ms); }
            } else if (sel instanceof IdentifierTree i) {
                for (TypeElement t : JavaCompletion.enclosing(this, p)) { if (ms.isEmpty()) add(t, i.getName().toString(), ms); }
                if (ms.isEmpty() && element(new TreePath(p, sel)) instanceof ExecutableElement e) ms.add(e);
                if (i.getName().contentEquals("this") || i.getName().contentEquals("super")) {
                    TypeElement t = JavaCompletion.enclosing(this, p).get(0);
                    if (i.getName().contentEquals("super") && t.getSuperclass() instanceof DeclaredType d) t = (TypeElement) d.asElement();
                    for (Element e : t.getEnclosedElements()) if (e.getKind() == ElementKind.CONSTRUCTOR) ms.add((ExecutableElement) e);
                }
            }
        }
        Scope sc = scope(p);
        for (ExecutableElement m : ms) {
            if (sc != null && in != null && !trees.isAccessible(sc, m, in)) continue;
            ExecutableType as = null;
            try { if (in != null) as = (ExecutableType) types.asMemberOf(in, m); } catch (IllegalArgumentException ignored) { }
            List<String> ps = new ArrayList<>();
            for (int i = 0; i < m.getParameters().size(); i++) ps.add(show(as == null ? m.getParameters().get(i).asType() : as.getParameterTypes().get(i)) + " " + m.getParameters().get(i).getSimpleName());
            if (m.isVarArgs()) ps.set(ps.size() - 1, ps.get(ps.size() - 1).replace("[] ", "... "));
            boolean ctor = m.getKind() == ElementKind.CONSTRUCTOR;
            out.accept((ctor ? m.getEnclosingElement().getSimpleName() : m.getSimpleName()) + "(" + String.join(", ", ps) + ")" + (ctor ? "" : ": " + show(as == null ? m.getReturnType() : as.getReturnType())), ps, sym(m));
        }
    }

    private void add(TypeElement t, String name, List<ExecutableElement> out) {
        for (Element e : elements.getAllMembers(t)) if (e instanceof ExecutableElement m && m.getSimpleName().contentEquals(name)) out.add(m);
    }

    @Override public Expr expression(int a, int b) {
        Expr[] r = {null};
        new TreePathScanner<Void, Void>() {
            @Override public Void scan(Tree t, Void v) {
                if (t instanceof ExpressionTree && start(t) == a && end(t) == b && r[0] == null) {
                    TreePath p = new TreePath(getCurrentPath(), t);
                    TypeMirror m = type(p);
                    if (m != null && m.getKind() != TypeKind.VOID && m.getKind() != TypeKind.PACKAGE && m.getKind() != TypeKind.EXECUTABLE && !(element(p) instanceof TypeElement)) r[0] = new Expr(new Span(a, b), m.getKind() == TypeKind.NULL ? "Object" : show(m));
                }
                return super.scan(t, v);
            }
        }.scan(new TreePath(cu), null);
        return r[0];
    }

    @Override public Span statement(int offset) {
        for (TreePath p = pathAt(offset); p != null; p = p.getParentPath())
            if (p.getLeaf() instanceof StatementTree && p.getParentPath() != null && (p.getParentPath().getLeaf() instanceof BlockTree || p.getParentPath().getLeaf() instanceof CaseTree)) return span(p.getLeaf());
        return null;
    }

    @Override public String typeText(Ref r) {
        return r.target() instanceof ExecutableElement m ? show(m.getReturnType()) : r.target() instanceof Element e ? show(e.asType()) : "Object";
    }
}
