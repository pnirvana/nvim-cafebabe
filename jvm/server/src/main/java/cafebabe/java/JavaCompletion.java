package cafebabe.java;

import cafebabe.*;
import cafebabe.Sources.Source;

import com.google.gson.JsonObject;
import com.sun.source.tree.*;
import com.sun.source.tree.Scope;
import com.sun.source.util.TreePath;

import java.util.*;

import javax.lang.model.element.*;
import javax.lang.model.type.*;

import static cafebabe.Items.*;

/** Code completion for Java. */
public final class JavaCompletion {
    private static final String DUMMY = "cafebabe$$";
    private final JavaAnalyzer analyzer;
    private final Types types;

    /** Supplies type names for auto-import. */
    public interface Types {
        void each(Source s, Items items, java.util.function.BiConsumer<String, Integer> nameAndRank);
        Set<String> packages(Source s);
        /** Kind constant for an item, or -1 when the class isn't accessible. */
        int kind(Source s, String binaryName);
    }

    public JavaCompletion(JavaAnalyzer a, Types t) {
        analyzer = a;
        types = t;
    }

    public Items complete(Source s, int offset) {
        Items it = new Items(s.text, offset);
        String src = s.text.s;
        int line = s.text.line(offset);
        String before = src.substring(s.text.lineStart(line), it.start);
        if (before.matches("\\s*import\\s+(static\\s+)?[\\w.]*")) { imports(s, it, before); return it; }
        if (before.matches("\\s*package\\s+[\\w.]*")) return it;
        if (inCommentOrString(src, offset)) return it;

        boolean annotation = before.endsWith("@");
        String rest = src.substring(offset, s.text.lineEnd(line));
        String tail = src.substring(wordEnd(src, offset));
        // A trailing expression needs a terminator, or the parser swallows the next line into it.
        boolean ctor = before.matches(".*\\bnew\\s+") && !tail.stripLeading().startsWith("(") && !tail.stripLeading().startsWith("[") && !tail.stripLeading().startsWith("<");
        String patched = src.substring(0, it.start) + DUMMY + (ctor ? "()" : "") + (rest.isBlank() && !annotation ? ";" : "") + tail;
        JavaUnit u = analyzer.analyze(s, patched, false);
        TreePath p = u.pathAt(it.start + 1);
        if (p == null) return it;
        while (p.getParentPath() != null && !(p.getLeaf() instanceof MemberSelectTree || p.getLeaf() instanceof IdentifierTree || p.getLeaf() instanceof MemberReferenceTree || p.getLeaf() instanceof StatementTree || p.getLeaf() instanceof ClassTree || p.getLeaf() instanceof MethodTree)) p = p.getParentPath();
        Imports imports = new Imports(s.text, false, s.pkg());

        switch (p.getLeaf()) {
            case MemberSelectTree m -> member(s, it, u, p, m.getExpression(), false, imports);
            case MemberReferenceTree m -> member(s, it, u, p, m.getQualifierExpression(), true, imports);
            default -> {
                if (annotation) { typeNames(s, it, imports, true, 10); return it; }
                if (before.matches(".*\\bnew\\s+")) {
                    TypeMirror want = expected(u, p.getParentPath() != null && p.getParentPath().getLeaf() instanceof NewClassTree ? p.getParentPath() : p);
                    if (want instanceof DeclaredType d && d.getKind() == TypeKind.DECLARED) {
                        TypeElement e = (TypeElement) d.asElement();
                        if (!e.getModifiers().contains(Modifier.ABSTRACT)) type(s, it, imports, u.binary(e), 1, true);
                        else if (e.getQualifiedName().contentEquals("java.util.List")) type(s, it, imports, "java.util.ArrayList", 1, true);
                        else if (e.getQualifiedName().contentEquals("java.util.Map")) type(s, it, imports, "java.util.HashMap", 1, true);
                        else if (e.getQualifiedName().contentEquals("java.util.Set")) type(s, it, imports, "java.util.HashSet", 1, true);
                    }
                    types.each(s, it, (n, r) -> type(s, it, imports, n, 10 + r, true));
                    return it;
                }
                identifier(s, it, u, p, imports, before);
            }
        }
        return it;
    }

    private static int wordEnd(String s, int i) {
        while (i < s.length() && Character.isJavaIdentifierPart(s.charAt(i))) i++;
        return i;
    }

    private static boolean inCommentOrString(String s, int offset) {
        for (Lexer.Token t : Lexer.lex(s, false)) {
            if (t.start() >= offset) return false;
            if (offset > t.start() && (offset < t.end() || t.type() == Lexer.T.COMMENT && t.text().startsWith("//") && offset == t.end()) && (t.type() == Lexer.T.COMMENT || t.type() == Lexer.T.STRING)) return true;
        }
        return false;
    }

    private void imports(Source s, Items it, String before) {
        String path = before.replaceFirst("\\s*import\\s+(static\\s+)?", "");
        String pre = path.contains(".") ? path.substring(0, path.lastIndexOf('.')) : "";
        for (String p : types.packages(s)) {
            if (!p.startsWith(pre) || p.equals(pre) || !pre.isEmpty() && p.charAt(pre.length()) != '.') continue;
            String r = pre.isEmpty() ? p : p.substring(pre.length() + 1);
            String seg = r.contains(".") ? r.substring(0, r.indexOf('.')) : r;
            it.add(seg, MODULE, "", "package", seg, false, 20);
        }
        boolean semi = !s.text.s.startsWith(";", it.offset);
        types.each(s, it, (n, r) -> {
            String c = n.replace('$', '.');
            if (c.lastIndexOf('.') == pre.length() && c.startsWith(pre) && !pre.isEmpty()) it.doc(it.add(Sym.simple(n), types.kind(s, n) < 0 ? CLASS : types.kind(s, n), "", pre, Sym.simple(n) + (semi && !before.contains("static") ? ";" : ""), false, 10), Sym.type(n));
        });
        if (before.contains("static") && !pre.isEmpty()) {
            JavaUnit w = analyzer.world(s.scope);
            TypeElement e = w.elements.getTypeElement(pre);
            if (e != null) for (Element m : w.elements.getAllMembers(e))
                if (m.getModifiers().contains(Modifier.STATIC) && !m.getModifiers().contains(Modifier.PRIVATE)) it.add(m.getSimpleName().toString(), m.getKind() == ElementKind.METHOD ? METHOD : FIELD, "", pre, m.getSimpleName() + (semi ? ";" : ""), false, 5);
        }
    }

    private void member(Source s, Items it, JavaUnit u, TreePath p, ExpressionTree expr, boolean ref, Imports imports) {
        TreePath ep = new TreePath(p, expr);
        Element e = u.element(ep);
        TypeMirror t = u.type(ep);
        Scope scope = u.scope(p);
        if (e instanceof PackageElement || t == null || t.getKind() == TypeKind.PACKAGE || t.getKind() == TypeKind.ERROR) {
            String pkg = expr.toString();
            for (String k : types.packages(s)) if (k.startsWith(pkg + ".")) { String seg = k.substring(pkg.length() + 1).split("\\.")[0]; it.add(seg, MODULE, "", "package", seg, false, 20); }
            types.each(s, it, (n, r) -> { if (n.startsWith(pkg + ".") && n.lastIndexOf('.') == pkg.length()) type(s, it, imports, n, 10, false); });
            return;
        }
        boolean isType = e instanceof TypeElement || e instanceof TypeParameterElement;
        if (isType && !ref) {
            it.add("class", KEYWORD, "", "Class<" + JavaUnit.show(t) + ">", "class", false, 30);
            if (e instanceof TypeElement te && scope != null && enclosing(u, p).stream().anyMatch(x -> x.equals(te) || u.types.isSubtype(x.asType(), te.asType()))) it.add("this", KEYWORD, "", "", "this", false, 30);
        }
        if (t.getKind() == TypeKind.ARRAY) {
            if (!ref) it.add("length", FIELD, "", "int", "length", false, 5);
            t = u.elements.getTypeElement("java.lang.Object").asType();
        }
        if (ref && isType) it.add("new", KEYWORD, "", JavaUnit.show(t), "new", false, 5);
        TypeMirror want = expected(u, p);
        members(it, u, t, scope, isType && !ref ? Boolean.TRUE : isType ? null : Boolean.FALSE, ref, want, 10);
        if (!isType && !ref) it.postfix(u.start(expr), false, JavaUnit.show(t));
    }

    /** onlyStatic: TRUE statics, FALSE everything usable on an instance, null both. */
    private void members(Items it, JavaUnit u, TypeMirror t, Scope scope, Boolean onlyStatic, boolean ref, TypeMirror want, int rank) {
        while (t instanceof TypeVariable v) t = v.getUpperBound();
        List<DeclaredType> parts = new ArrayList<>();
        if (t instanceof IntersectionType i) i.getBounds().forEach(b -> { if (b instanceof DeclaredType d) parts.add(d); });
        else if (t instanceof DeclaredType d) parts.add(d);
        for (DeclaredType d : parts) {
            TypeElement te = (TypeElement) d.asElement();
            for (Element m : u.elements.getAllMembers(te)) {
                boolean st = m.getModifiers().contains(Modifier.STATIC);
                if (m.getKind() == ElementKind.CONSTRUCTOR || Boolean.TRUE.equals(onlyStatic) && !st && !(m instanceof TypeElement)) continue;
                if (Boolean.FALSE.equals(onlyStatic) && m instanceof TypeElement) continue;
                if (!it.matches(m.getSimpleName().toString())) continue;
                if (scope != null && !u.trees.isAccessible(scope, m, d)) continue;
                int r = rank + (Boolean.FALSE.equals(onlyStatic) && st ? 5 : 0) + (m.getEnclosingElement().toString().equals("java.lang.Object") ? 20 : m.getEnclosingElement().equals(te) ? 0 : 1);
                element(it, u, m, d, ref, want, r);
            }
        }
    }

    private void element(Items it, JavaUnit u, Element m, DeclaredType in, boolean ref, TypeMirror want, int rank) {
        String n = m.getSimpleName().toString();
        boolean deprecated = u.elements.isDeprecated(m);
        JsonObject o;
        if (m instanceof ExecutableElement x) {
            ExecutableType as = null;
            try { if (in != null) as = (ExecutableType) u.types.asMemberOf(in, x); } catch (IllegalArgumentException ignored) { }
            TypeMirror ret = as == null ? x.getReturnType() : as.getReturnType();
            List<String> ps = new ArrayList<>();
            for (VariableElement p : x.getParameters()) ps.add(p.getSimpleName().toString());
            o = it.add(n, METHOD, JavaUnit.signature(x, as), JavaUnit.show(ret), ref ? n : it.call(n, ps), !ref, rank - fits(u, ret, want) + (deprecated ? 25 : 0));
        } else if (m instanceof TypeElement) {
            o = it.add(n, kind(m), "", m.getEnclosingElement().toString(), n, false, rank + 8);
        } else {
            TypeMirror t = m.asType();
            try { if (in != null) t = u.types.asMemberOf(in, m); } catch (IllegalArgumentException ignored) { }
            int k = m.getKind() == ElementKind.ENUM_CONSTANT ? ENUM_MEMBER : m.getKind().isField() ? m.getModifiers().contains(Modifier.STATIC) && m.getModifiers().contains(Modifier.FINAL) ? CONSTANT : FIELD : VARIABLE;
            o = it.add(n, k, "", JavaUnit.show(t), n, false, rank - fits(u, t, want));
        }
        if (deprecated && o.has("label")) o.add("tags", J.arr(List.of(1)));
        if (m.getEnclosingElement() instanceof TypeElement) it.doc(o, u.sym(m));
    }

    private static int fits(JavaUnit u, TypeMirror t, TypeMirror want) {
        if (want == null || t == null || t.getKind() == TypeKind.VOID || t.getKind() == TypeKind.ERROR || want.toString().equals("java.lang.Object")) return 0;
        try { return u.types.isAssignable(t, want) ? 8 : 0; } catch (RuntimeException e) { return 0; }
    }

    private static int kind(Element e) { return e.getKind() == ElementKind.INTERFACE || e.getKind() == ElementKind.ANNOTATION_TYPE ? INTERFACE : e.getKind() == ElementKind.ENUM ? ENUM : CLASS; }

    static List<TypeElement> enclosing(JavaUnit u, TreePath p) {
        List<TypeElement> out = new ArrayList<>();
        for (; p != null; p = p.getParentPath()) if (p.getLeaf() instanceof ClassTree && u.trees.getElement(p) instanceof TypeElement t) out.add(t);
        return out;
    }

    private void identifier(Source s, Items it, JavaUnit u, TreePath p, Imports imports, String before) {
        Scope scope = u.scope(p);
        TypeMirror want = expected(u, p);
        TreePath owner = p;
        while (owner != null && !(owner.getLeaf() instanceof MethodTree || owner.getLeaf() instanceof ClassTree || owner.getLeaf() instanceof BlockTree || owner.getLeaf() instanceof LambdaExpressionTree)) owner = owner.getParentPath();
        boolean inBody = owner != null && !(owner.getLeaf() instanceof ClassTree) && !(owner.getLeaf() instanceof MethodTree);
        boolean typePosition = p.getParentPath() != null && (p.getParentPath().getLeaf() instanceof ClassTree || p.getParentPath().getLeaf() instanceof MethodTree || p.getParentPath().getLeaf() instanceof ParameterizedTypeTree);
        boolean initializer = p.getParentPath() != null && p.getParentPath().getLeaf() instanceof VariableTree v && v.getInitializer() == p.getLeaf();

        if (p.getParentPath() != null && p.getParentPath().getLeaf() instanceof CaseTree) {
            TreePath sw = p.getParentPath().getParentPath();
            ExpressionTree sel = sw.getLeaf() instanceof SwitchTree x ? x.getExpression() : sw.getLeaf() instanceof SwitchExpressionTree y ? y.getExpression() : null;
            if (sel instanceof ParenthesizedTree q) sel = q.getExpression();
            TypeMirror t = sel == null ? null : u.trees.getTypeMirror(TreePath.getPath(u.cu, sel));
            if (t instanceof DeclaredType d && d.asElement().getKind() == ElementKind.ENUM)
                for (Element e : d.asElement().getEnclosedElements()) if (e.getKind() == ElementKind.ENUM_CONSTANT) element(it, u, e, null, false, null, 1);
        }
        if (inBody || initializer) {
            for (Scope sc = scope; sc != null; sc = sc.getEnclosingScope()) {
                if (sc.getEnclosingClass() == null) break;
                for (Element e : sc.getLocalElements()) {
                    String n = e.getSimpleName().toString();
                    if (n.contains(DUMMY) || n.isEmpty() || e instanceof TypeElement) continue;
                    if (n.equals("this") || n.equals("super")) { it.add(n, KEYWORD, "", JavaUnit.show(e.asType()), n, false, 30); continue; }
                    if (e.getKind() == ElementKind.METHOD || e.getKind().isField()) element(it, u, e, null, false, want, 16); // static imports
                    else element(it, u, e, null, false, want, 10);
                }
            }
            boolean st = owner != null && staticContext(p);
            int depth = 0;
            for (TypeElement t : enclosing(u, p)) members(it, u, t.asType(), scope, st && depth == 0 ? Boolean.TRUE : Boolean.FALSE, false, want, 12 + 3 * depth++);
            if (want instanceof DeclaredType d && d.asElement().getKind() == ElementKind.ENUM && d.asElement() instanceof TypeElement te)
                for (Element e : te.getEnclosedElements()) if (e.getKind() == ElementKind.ENUM_CONSTANT) {
                    JsonObject o = it.add(te.getSimpleName() + "." + e.getSimpleName(), ENUM_MEMBER, "", "", te.getSimpleName() + "." + e.getSimpleName(), false, 2);
                    edits(o, imports.add(u.elements.getBinaryName(te).toString().replace('$', '.')));
                }
            for (String k : "return if for while do switch try throw new var final null true false instanceof break continue assert synchronized yield".split(" ")) it.add(k, KEYWORD, "", "", k, false, 40);
            snippets(it);
        } else if (!typePosition || owner != null && owner.getLeaf() instanceof ClassTree) {
            overrides(s, it, u, p, imports, before);
            for (String k : "public private protected static final abstract class interface enum record void int long double boolean char byte short float synchronized default sealed non-sealed extends implements throws".split(" ")) it.add(k, KEYWORD, "", "", k, false, 40);
            if (it.prefix.startsWith("psv")) it.add("psvm", SNIPPET, "", "main method", "public static void main(String[] args) {\n\t$0\n}", true, 1);
        }
        types.each(s, it, (n, r) -> type(s, it, imports, n, 20 + r, false));
    }

    private static void snippets(Items it) {
        it.add("sout", SNIPPET, "", "System.out.println", "System.out.println($0);", true, 35);
        it.add("fori", SNIPPET, "", "index loop", "for (int ${1:i} = 0; ${1:i} < ${2:n}; ${1:i}++) {\n\t$0\n}", true, 35);
        it.add("iter", SNIPPET, "", "for-each", "for (var ${1:item} : ${2:items}) {\n\t$0\n}", true, 35);
        it.add("ifn", SNIPPET, "", "if null", "if (${1:x} == null) {\n\t$0\n}", true, 35);
        it.add("trycatch", SNIPPET, "", "try / catch", "try {\n\t$0\n} catch (${1:Exception} e) {\n\tthrow new RuntimeException(e);\n}", true, 35);
    }

    private static boolean staticContext(TreePath p) {
        for (; p != null && !(p.getLeaf() instanceof ClassTree); p = p.getParentPath()) {
            if (p.getLeaf() instanceof MethodTree m) return m.getModifiers().getFlags().contains(Modifier.STATIC);
            if (p.getParentPath() != null && p.getParentPath().getLeaf() instanceof ClassTree && p.getLeaf() instanceof VariableTree v) return v.getModifiers().getFlags().contains(Modifier.STATIC);
            if (p.getLeaf() instanceof BlockTree b && p.getParentPath() != null && p.getParentPath().getLeaf() instanceof ClassTree) return b.isStatic();
        }
        return false;
    }

    /** Offers whole overriding methods when typing a name at class level. */
    private void overrides(Source s, Items it, JavaUnit u, TreePath p, Imports imports, String before) {
        List<TypeElement> en = enclosing(u, p);
        if (en.isEmpty() || it.prefix.isEmpty()) return;
        TypeElement t = en.get(0);
        for (ExecutableElement m : overridable(u, t)) {
            if (!it.matches(m.getSimpleName().toString())) continue;
            String code = stub(u, t, m, true);
            JsonObject o = it.add(m.getSimpleName().toString(), METHOD, JavaUnit.signature(m, null) + " {…}", "override", code.replaceFirst("^((public|protected) )", before.matches(".*\\b(public|protected)\\s+") ? "" : "$1"), true, m.getModifiers().contains(Modifier.ABSTRACT) ? 1 : 5);
            List<JsonObject> ed = new ArrayList<>();
            for (String n : mentioned(u, m)) ed.add(imports.add(n));
            edits(o, ed.toArray(new JsonObject[0]));
            it.doc(o, u.sym(m));
        }
    }

    static List<ExecutableElement> overridable(JavaUnit u, TypeElement t) {
        List<ExecutableElement> out = new ArrayList<>();
        for (Element e : u.elements.getAllMembers(t)) {
            if (!(e instanceof ExecutableElement m) || m.getKind() != ElementKind.METHOD || m.getEnclosingElement().equals(t)) continue;
            Set<Modifier> f = m.getModifiers();
            if (f.contains(Modifier.STATIC) || f.contains(Modifier.FINAL) || f.contains(Modifier.PRIVATE)) continue;
            out.add(m);
        }
        return out;
    }

    /** Canonical names of types in a method's signature, for imports. */
    static Set<String> mentioned(JavaUnit u, ExecutableElement m) {
        Set<String> out = new LinkedHashSet<>();
        List<TypeMirror> q = new ArrayList<>(List.of(m.getReturnType()));
        m.getParameters().forEach(p -> q.add(p.asType()));
        q.addAll(m.getThrownTypes());
        for (int i = 0; i < q.size(); i++) {
            TypeMirror t = q.get(i);
            if (t instanceof ArrayType a) q.add(a.getComponentType());
            else if (t instanceof WildcardType w) { if (w.getExtendsBound() != null) q.add(w.getExtendsBound()); if (w.getSuperBound() != null) q.add(w.getSuperBound()); }
            else if (t instanceof DeclaredType d && d.getKind() == TypeKind.DECLARED) { out.add(((TypeElement) d.asElement()).getQualifiedName().toString()); q.addAll(d.getTypeArguments()); }
        }
        return out;
    }

    static String stub(JavaUnit u, TypeElement in, ExecutableElement m, boolean snippet) {
        ExecutableType as = null;
        try { as = (ExecutableType) u.types.asMemberOf((DeclaredType) in.asType(), m); } catch (IllegalArgumentException ignored) { }
        TypeMirror ret = as == null ? m.getReturnType() : as.getReturnType();
        StringBuilder sb = new StringBuilder("@Override\n");
        sb.append(m.getModifiers().contains(Modifier.PUBLIC) ? "public " : m.getModifiers().contains(Modifier.PROTECTED) ? "protected " : "");
        if (!m.getTypeParameters().isEmpty()) sb.append('<').append(String.join(", ", m.getTypeParameters().stream().map(Object::toString).toList())).append("> ");
        sb.append(JavaUnit.show(ret)).append(' ').append(m.getSimpleName()).append(JavaUnit.signature(m, as));
        if (!m.getThrownTypes().isEmpty()) sb.append(" throws ").append(String.join(", ", m.getThrownTypes().stream().map(JavaUnit::show).toList()));
        String body;
        if (m.getModifiers().contains(Modifier.ABSTRACT)) {
            body = switch (ret.getKind()) {
                case VOID -> "";
                case BOOLEAN -> "return false;";
                case INT, LONG, SHORT, BYTE, CHAR, FLOAT, DOUBLE -> "return 0;";
                default -> "return null;";
            };
        } else {
            body = (ret.getKind() == TypeKind.VOID ? "" : "return ") + "super." + m.getSimpleName() + "(" + String.join(", ", m.getParameters().stream().map(p -> p.getSimpleName().toString()).toList()) + ");";
        }
        String head = snippet ? escape(sb.toString()) : sb.toString();
        return head + " {\n\t" + (snippet ? "${0:" + body.replace("$", "\\$").replace("}", "\\}") + "}" : body) + "\n}";
    }

    private void typeNames(Source s, Items it, Imports imports, boolean annotations, int rank) {
        types.each(s, it, (n, r) -> {
            if (types.kind(s, n) != INTERFACE) return;
            JavaUnit w = analyzer.world(s.scope);
            TypeElement e = w.elements.getTypeElement(n.replace('$', '.'));
            if (e != null && e.getKind() == ElementKind.ANNOTATION_TYPE) type(s, it, imports, n, rank + r, false);
        });
    }

    private void type(Source s, Items it, Imports imports, String binary, int rank, boolean construct) {
        String simple = Sym.simple(binary), canonical = binary.replace('$', '.');
        if (!it.matches(simple)) return;
        int k = types.kind(s, binary);
        if (k < 0) return;
        String pkg = canonical.contains(".") ? canonical.substring(0, canonical.lastIndexOf('.')) : "";
        String insert = imports.conflict(canonical) ? canonical : simple;
        JsonObject o = it.add(simple, construct ? CTOR : k, "", pkg, construct && !it.hasParens() ? escape(insert) + "($1)$0" : insert, construct && !it.hasParens(), rank + (imports.visible(canonical) ? 0 : 2));
        edits(o, imports.add(canonical));
        it.doc(o, Sym.type(binary));
    }

    /** Type required by the context of an expression, when it is easy to tell. */
    static TypeMirror expected(JavaUnit u, TreePath p) {
        try {
            TreePath up = p.getParentPath();
            if (up == null) return null;
            Tree leaf = p.getLeaf();
            switch (up.getLeaf()) {
                case VariableTree v when v.getInitializer() == leaf && v.getType() != null -> { return u.type(new TreePath(up, v.getType())); }
                case AssignmentTree a when a.getExpression() == leaf -> { return u.type(new TreePath(up, a.getVariable())); }
                case ParenthesizedTree x -> { return up.getParentPath().getLeaf() instanceof IfTree || up.getParentPath().getLeaf() instanceof WhileLoopTree ? u.types.getPrimitiveType(TypeKind.BOOLEAN) : expected(u, up); }
                case ReturnTree r -> {
                    for (TreePath q = up; q != null; q = q.getParentPath()) {
                        if (q.getLeaf() instanceof LambdaExpressionTree) return null;
                        if (q.getLeaf() instanceof MethodTree m) return m.getReturnType() == null ? null : u.type(new TreePath(q, m.getReturnType()));
                    }
                    return null;
                }
                case MethodInvocationTree c when c.getArguments().contains(leaf) -> {
                    if (u.element(new TreePath(up, c.getMethodSelect())) instanceof ExecutableElement m) return param(m, c.getArguments().indexOf(leaf));
                    String name = c.getMethodSelect() instanceof MemberSelectTree ms ? ms.getIdentifier().toString() : c.getMethodSelect().toString();
                    TypeElement in = c.getMethodSelect() instanceof MemberSelectTree ms && u.type(TreePath.getPath(u.cu, ms.getExpression())) instanceof DeclaredType d ? (TypeElement) d.asElement() : enclosing(u, p).get(0);
                    TypeMirror found = null;
                    for (Element e : u.elements.getAllMembers(in)) if (e instanceof ExecutableElement m && m.getSimpleName().contentEquals(name)) {
                        TypeMirror t = param(m, c.getArguments().indexOf(leaf));
                        if (t == null) continue;
                        if (found != null && !u.types.isSameType(found, t)) return null;
                        found = t;
                    }
                    return found;
                }
                case NewClassTree c when c.getArguments().contains(leaf) -> { return u.element(up) instanceof ExecutableElement m ? param(m, c.getArguments().indexOf(leaf)) : null; }
                default -> { return null; }
            }
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static TypeMirror param(ExecutableElement m, int i) {
        List<? extends VariableElement> ps = m.getParameters();
        return i < 0 || i >= ps.size() ? null : ps.get(i).asType();
    }
}
