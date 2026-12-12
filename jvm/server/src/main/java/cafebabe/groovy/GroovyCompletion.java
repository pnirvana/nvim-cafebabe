package cafebabe.groovy;

import cafebabe.*;
import cafebabe.Sources.Source;
import cafebabe.Text.Span;
import cafebabe.java.JavaCompletion;

import com.google.gson.JsonObject;
import org.codehaus.groovy.ast.*;
import org.codehaus.groovy.ast.expr.*;
import org.codehaus.groovy.ast.stmt.*;
import org.codehaus.groovy.control.SourceUnit;
import org.codehaus.groovy.transform.stc.ExtensionMethodCache;
import org.codehaus.groovy.transform.stc.StaticTypesMarker;

import java.util.*;

import static cafebabe.Items.*;

/** Code completion for Groovy, including Spock specifications. */
public final class GroovyCompletion {
    private static final String DUMMY = "cafebabe__";
    private final GroovyAnalyzer analyzer;
    private final JavaCompletion.Types types;

    public GroovyCompletion(GroovyAnalyzer a, JavaCompletion.Types t) { analyzer = a; types = t; }

    /** What the placeholder identifier turned out to be. */
    private static final class Found {
        ASTNode node;
        Expression receiver;
        boolean spread, method, pointer, construct, argument;
        ConstructorCallExpression creation;
        MethodNode in;
        ClassNode cls;
        final List<ClosureExpression> closures = new ArrayList<>();
        final List<Object[]> locals = new ArrayList<>(); // {name, node}
    }

    public Items complete(Source s, int offset) {
        Items it = new Items(s.text, offset);
        String src = s.text.s;
        int line = s.text.line(offset);
        String before = src.substring(s.text.lineStart(line), it.start);
        Imports imports = new Imports(s.text, true, s.pkg());
        if (before.matches("\\s*import\\s+(static\\s+)?[\\w.]*")) { imports(s, it, before); return it; }
        if (before.matches("\\s*package\\s+[\\w.]*")) return it;
        Lexer.Token inside = literal(src, offset);
        if (inside != null && !interpolated(src, inside, offset)) return it;
        if (before.matches(".*@\\w*")) { typeNames(s, it, imports, true); return it; }
        if (before.matches(".*\\b(class|interface|trait|enum)\\s+\\w+.*\\b(extends|implements)\\s+.*")) { typeNames(s, it, imports, false); return it; }
        if (before.matches(".*\\bnew\\s+")) { types.each(s, it, (n, r) -> type(s, it, imports, n, 10 + r, true)); return it; }

        GroovyUnit u = parse(s, it, offset, inside != null);
        Found f = u == null ? null : find(u, it.start);
        if (f == null) { // unparsable context: types are still useful
            if (before.endsWith(".")) return it;
            typeNames(s, it, imports, false);
            keywords(it);
            return it;
        }
        if (f.receiver != null) {
            ClassNode t = u.receiver(f.receiver, f.spread);
            boolean statics = f.receiver instanceof ClassExpression;
            if (t == null) t = ClassHelper.OBJECT_TYPE;
            members(it, u, t, statics ? Boolean.TRUE : Boolean.FALSE, 10, f.pointer, f.cls);
            if (statics) it.add("class", KEYWORD, "", "Class", "class", false, 30);
            Span rs = u.span(f.receiver);
            if (!statics && !f.spread && !f.pointer && inside == null && rs != null) it.postfix(rs.start(), true, Members.show(t));
            if (f.receiver instanceof VariableExpression v && v.getAccessedVariable() instanceof DynamicVariable) packages(s, it, imports, f.receiver.getText());
            else if (f.receiver instanceof PropertyExpression p && ClassHelper.isObjectType(t)) packages(s, it, imports, p.getText());
            return it;
        }
        if (f.creation != null) namedArguments(it, u, f.creation.getType());
        for (Object[] l : f.locals) {
            ClassNode t = l[1] instanceof Checker.DataVar d ? d.type : l[1] instanceof ClassNode c ? c : u.typeOf((ASTNode) l[1]);
            it.add((String) l[0], VARIABLE, "", Members.show(t), (String) l[0], false, 5);
        }
        for (ClosureExpression c : f.closures) {
            Object d = c.getNodeMetaData(StaticTypesMarker.DELEGATION_METADATA);
            ClassNode t = delegate(d);
            if (t != null) members(it, u, t, Boolean.FALSE, 7, false, f.cls);
        }
        boolean st = f.in != null && f.in.isStatic();
        int depth = 0;
        for (ClassNode c = f.cls; c != null; c = c.getOuterClass()) members(it, u, c, st ? Boolean.TRUE : Boolean.FALSE, 10 + 4 * depth++, false, f.cls);
        boolean spec = f.cls != null && Members.hierarchy(f.cls).stream().anyMatch(c -> c.getName().equals("spock.lang.Specification"));
        if (spec && before.isBlank()) spock(it, f.in != null && f.in.getCode() != null && u.span(f.in).has(it.start) && insideBody(u, f.in, it.start));
        keywords(it);
        it.add("println", METHOD, "(value)", "void", "println $0", true, 30);
        types.each(s, it, (n, r) -> type(s, it, imports, n, 20 + r, false));
        return it;
    }

    private static boolean insideBody(GroovyUnit u, MethodNode m, int at) {
        int b = u.text.s.indexOf('{', u.span(m).start());
        return b >= 0 && at > b;
    }

    private static ClassNode delegate(Object metadata) {
        if (metadata == null) return null;
        try { // package-private in Groovy
            var m = metadata.getClass().getDeclaredMethod("getType");
            m.setAccessible(true);
            return (ClassNode) m.invoke(metadata);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    /** String or comment token containing the offset. */
    private static Lexer.Token literal(String s, int offset) {
        for (Lexer.Token t : Lexer.lex(s, true)) {
            if (t.start() >= offset) return null;
            boolean open = offset < t.end() || t.type() == Lexer.T.COMMENT && t.text().startsWith("//") && offset == t.end();
            if (open && (t.type() == Lexer.T.COMMENT || t.type() == Lexer.T.STRING)) return t;
        }
        return null;
    }

    /** Whether the offset is in ${...} or after $name. within a GString. */
    private static boolean interpolated(String s, Lexer.Token t, int offset) {
        if (t.type() != Lexer.T.STRING || t.text().startsWith("'")) return false;
        String in = s.substring(t.start(), offset);
        int open = in.lastIndexOf("${");
        return open >= 0 && in.indexOf('}', open) < 0 || in.matches("(?s).*\\$[\\w.]*");
    }

    private GroovyUnit parse(Source s, Items it, int offset, boolean inString) {
        String src = s.text.s;
        int end = offset;
        while (end < src.length() && Character.isJavaIdentifierPart(src.charAt(end))) end++;
        String head = src.substring(0, it.start) + DUMMY, tail = src.substring(end);
        int eol = tail.indexOf('\n') < 0 ? tail.length() : tail.indexOf('\n');
        List<String> tries = new ArrayList<>(List.of(head + tail));
        if (!inString) {
            // Close brackets left open on this line, then also drop what follows the cursor.
            Deque<Character> open = new ArrayDeque<>();
            for (Lexer.Token t : Lexer.lex(src.substring(s.text.lineStart(s.text.line(offset)), it.start), true)) {
                if (t.is("(") || t.is("[") || t.is("{")) open.push(t.is("(") ? ')' : t.is("[") ? ']' : '}');
                else if ((t.is(")") || t.is("]") || t.is("}")) && !open.isEmpty()) open.pop();
            }
            StringBuilder c = new StringBuilder();
            for (char x : open) c.append(x);
            tries.add(head + c + tail.substring(eol));
            tries.add(head + c.toString().replace("}", "") + tail.substring(eol));
            // A lone word is no member of a class; as the type of a field it is.
            if (src.substring(s.text.lineStart(s.text.line(offset)), it.start).isBlank()) tries.add(head + " cafebabe__field" + tail.substring(eol));
        }
        for (String t : tries) {
            GroovyAnalyzer.Parsed p = GroovyAnalyzer.parseTolerant(s.path.toString(), t);
            if (p.module != null && p.text.contains(DUMMY)) return analyzer.analyze(s, p.text);
        }
        return null;
    }

    private Found find(GroovyUnit u, int at) {
        if (u.module == null) return null;
        Found f = new Found();
        List<Object[]> declared = new ArrayList<>(); // {name, node, container span, start}
        ClassCodeVisitorSupport v = new ClassCodeVisitorSupport() {
            final Deque<Span> blocks = new ArrayDeque<>();
            final Deque<ClosureExpression> closures = new ArrayDeque<>();
            final Deque<ConstructorCallExpression> creations = new ArrayDeque<>();
            MethodNode method;
            ClassNode cls;

            @Override protected SourceUnit getSourceUnit() { return u.sourceUnit; }

            void hit(ASTNode n) {
                if (f.node != null) return;
                f.node = n;
                f.in = method;
                f.cls = cls;
                f.closures.addAll(closures);
                f.creation = creations.peek();
            }

            @Override public void visitClass(ClassNode c) {
                ClassNode o = cls;
                cls = c;
                super.visitClass(c);
                for (var i = c.getInnerClasses(); i.hasNext(); ) { InnerClassNode in = i.next(); if (!in.isAnonymous()) visitClass(in); }
                cls = o;
            }

            private void in(Span s, Runnable r) { blocks.push(s == null ? new Span(0, u.text.s.length()) : s); r.run(); blocks.pop(); }

            private void declare(String n, Object x, Span own) { if (!n.contains(DUMMY)) declared.add(new Object[] {n, x, blocks.isEmpty() ? new Span(0, u.text.s.length()) : blocks.peek(), own == null ? 0 : own.start()}); }

            @Override protected void visitConstructorOrMethod(MethodNode m, boolean ctor) {
                MethodNode o = method;
                method = m;
                in(u.span(m), () -> {
                    for (Parameter p : m.getParameters()) declare(p.getName(), p, null);
                    for (Checker.DataVar d : u.dataVars(m).values()) declare(d.name, d, null);
                    super.visitConstructorOrMethod(m, ctor);
                });
                method = o;
            }

            @Override public void visitBlockStatement(BlockStatement b) { in(u.span(b) == null || b.getLineNumber() <= 0 ? blocks.peek() : u.span(b), () -> super.visitBlockStatement(b)); }

            @Override public void visitClosureExpression(ClosureExpression c) {
                closures.push(c);
                in(u.span(c), () -> {
                    if (c.isParameterSpecified()) for (Parameter p : c.getParameters()) declare(p.getName(), p, null);
                    else {
                        ClassNode[] a = c.getNodeMetaData(StaticTypesMarker.CLOSURE_ARGUMENTS);
                        declare("it", a != null && a.length == 1 ? a[0] : ClassHelper.OBJECT_TYPE, null);
                    }
                    super.visitClosureExpression(c);
                });
                closures.pop();
            }

            @Override public void visitForLoop(ForStatement s) { in(u.span(s), () -> { if (s.getVariable() != ForStatement.FOR_LOOP_DUMMY) declare(s.getVariable().getName(), s.getVariable(), null); super.visitForLoop(s); }); }
            @Override public void visitCatchStatement(CatchStatement s) { in(u.span(s), () -> { declare(s.getVariable().getName(), s.getVariable(), null); super.visitCatchStatement(s); }); }

            @Override public void visitDeclarationExpression(DeclarationExpression d) {
                for (Expression e : d.isMultipleAssignmentDeclaration() ? d.getTupleExpression().getExpressions() : List.of(d.getLeftExpression()))
                    if (e instanceof VariableExpression x) declare(x.getName(), x, u.span(x));
                super.visitDeclarationExpression(d);
            }

            @Override public void visitVariableExpression(VariableExpression x) {
                if (x.getName().equals(DUMMY)) hit(x);
                super.visitVariableExpression(x);
            }

            @Override public void visitPropertyExpression(PropertyExpression p) {
                if (DUMMY.equals(p.getPropertyAsString())) { hit(p); f.receiver = p.getObjectExpression(); f.spread = p.isSpreadSafe(); }
                super.visitPropertyExpression(p);
            }

            @Override public void visitAttributeExpression(AttributeExpression p) { visitPropertyExpression(p); }

            @Override public void visitMethodCallExpression(MethodCallExpression c) {
                if (DUMMY.equals(c.getMethodAsString())) { hit(c); f.method = true; if (!c.isImplicitThis()) { f.receiver = c.getObjectExpression(); f.spread = c.isSpreadSafe(); } }
                super.visitMethodCallExpression(c);
            }

            @Override public void visitMethodPointerExpression(MethodPointerExpression p) {
                if (DUMMY.equals(p.getMethodName().getText())) { hit(p); f.receiver = p.getExpression(); f.pointer = true; }
                super.visitMethodPointerExpression(p);
            }

            @Override public void visitConstructorCallExpression(ConstructorCallExpression c) {
                creations.push(c);
                super.visitConstructorCallExpression(c);
                creations.pop();
            }

            @Override public void visitField(FieldNode n) { if (n.getLineNumber() > 0) super.visitField(n); }
        };
        for (ClassNode c : new ArrayList<>(u.module.getClasses())) if (c.getOuterClass() == null) v.visitClass(c);
        if (f.node == null) { // e.g. a type position at class level
            for (ClassNode c : u.module.getClasses()) { Span s = u.span(c); if (s != null && s.has(at) && (f.cls == null || c.getOuterClass() != null)) f.cls = c; }
            if (f.cls == null) return null;
        }
        Set<String> names = new HashSet<>();
        for (int i = declared.size() - 1; i >= 0; i--) {
            Object[] d = declared.get(i);
            if (((Span) d[2]).has(at) && (int) d[3] < at && names.add((String) d[0])) f.locals.add(new Object[] {d[0], d[1]});
        }
        return f;
    }

    private void members(Items it, GroovyUnit u, ClassNode type, Boolean statics, int rank, boolean pointer, ClassNode from) {
        if (type.isArray()) it.add("length", FIELD, "", "int", "length", false, 5);
        Set<String> seen = new HashSet<>();
        boolean own = from != null && (from == type || from.getName().equals(type.getName()));
        for (ClassNode c : Members.hierarchy(type)) {
            boolean object = c.getName().equals("java.lang.Object") || c.getName().equals("groovy.lang.GroovyObject");
            int r = rank + (object ? 20 : c.redirect() == type.redirect() ? 0 : 1);
            for (PropertyNode p : c.getProperties()) if (!statics || p.isStatic()) {
                seen.add(p.getName());
                it.doc(it.add(p.getName(), PROPERTY, "", Members.show(p.isDynamicTyped() && p.getField() != null ? u.checkers.isEmpty() ? null : u.checkers.get(0).fieldType(p.getField()) : p.getType()), p.getName(), false, r), Sym.field(c.redirect().getName(), p.getName()));
            }
            for (FieldNode f : c.getFields()) {
                if (f.getName().contains("$") || f.isPrivate() && !own && !c.isPrimaryClassNode() || statics && !f.isStatic() || seen.contains(f.getName())) continue;
                if (f.isPrivate() && !own) continue;
                it.doc(it.add(f.getName(), f.isEnum() ? ENUM_MEMBER : f.isStatic() && f.isFinal() ? CONSTANT : FIELD, "", Members.show(f.getType()), f.getName(), false, r + (f.isStatic() && !statics ? 4 : 0)), Sym.field(c.redirect().getName(), f.getName()));
            }
            for (MethodNode m : new ArrayList<>(c.getMethods())) {
                String n = m.getName();
                if (n.contains("$") || n.startsWith("<") || m.isSynthetic() || m.isPrivate() && !own || statics && !m.isStatic()) continue;
                if (!m.isPublic() && !m.isProtected() && !m.isPrivate() && !samePackage(c, from)) continue;
                if (m.isProtected() && !own && !samePackage(c, from) && from != null && !from.isDerivedFrom(c)) continue;
                if (!GroovyDecls.isIdentifier(n)) continue;
                Sym sym = GroovyUnit.sym(m);
                String prop = sym.property();
                if (!pointer && prop != null && !n.startsWith("set") && !seen.contains(prop) && !object && !m.isStatic() && !ClassHelper.isPrimitiveVoid(m.getReturnType())) {
                    seen.add(prop);
                    it.doc(it.add(prop, PROPERTY, "", Members.show(m.getReturnType()), prop, false, r), sym);
                }
                method(it, m, sym, pointer, r + (prop != null ? 3 : 1));
            }
            for (MethodNode m : extensions(u, c.redirect().isArray() ? "[Ljava.lang.Object;" : c.redirect().getName())) {
                if (statics != m.isStatic() && statics) continue;
                method(it, m, GroovyUnit.sym(m), pointer, rank + (object ? 12 : 4));
            }
        }
    }

    private static boolean samePackage(ClassNode a, ClassNode b) { return b != null && Objects.equals(a.getPackageName(), b.getPackageName()); }

    private static List<MethodNode> extensions(GroovyUnit u, String type) {
        try {
            return ExtensionMethodCache.INSTANCE.get(u.loader).getOrDefault(type, List.of());
        } catch (RuntimeException | LinkageError e) {
            return List.of();
        }
    }

    private static void method(Items it, MethodNode m, Sym sym, boolean pointer, int rank) {
        if (!it.matches(m.getName())) return;
        List<String> ps = new ArrayList<>();
        for (Parameter p : m.getParameters()) ps.add(p.getName());
        Parameter[] a = m.getParameters();
        String insert;
        if (pointer || it.hasParens()) insert = escape(m.getName());
        else if (a.length > 0 && a[a.length - 1].getType().getName().equals("groovy.lang.Closure")) {
            String rest = a.length == 1 ? "" : it.call("", ps.subList(0, a.length - 1)).replace("$0", "");
            insert = escape(m.getName()) + rest + " { $0 }";
        } else insert = it.call(m.getName(), ps);
        it.doc(it.add(m.getName(), METHOD, Members.signature(m), Members.show(m.getReturnType()), insert, !pointer, rank), sym);
    }

    private static void namedArguments(Items it, GroovyUnit u, ClassNode t) {
        for (ClassNode c : Members.hierarchy(t)) {
            for (PropertyNode p : c.getProperties()) it.add(p.getName(), PROPERTY, ":", Members.show(p.getType()), p.getName() + ": $0", true, 3);
            for (MethodNode m : c.getMethods()) if (m.getName().startsWith("set") && m.getParameters().length == 1 && GroovyUnit.sym(m).property() != null)
                it.add(GroovyUnit.sym(m).property(), PROPERTY, ":", Members.show(m.getParameters()[0].getType()), GroovyUnit.sym(m).property() + ": $0", true, 3);
        }
    }

    private static void spock(Items it, boolean inMethod) {
        if (inMethod) {
            int i = 0;
            for (String l : List.of("given", "when", "then", "expect", "where", "and", "cleanup", "setup")) it.add(l, SNIPPET, ":", "Spock block", l + ":\n$0", true, 1 + i++);
            it.add("table", SNIPPET, "", "Spock data table", "where:\n${1:input} || ${2:expected}\n${3:1}     || ${4:1}$0", true, 9);
            return;
        }
        it.add("feature", SNIPPET, "", "Spock feature", "def \"${1:does something}\"() {\n\tgiven:\n\t$0\n\n\twhen:\n\n\tthen:\n}", true, 1);
        it.add("expect", SNIPPET, "", "Spock expect feature", "def \"${1:does something}\"() {\n\texpect:\n\t$0\n}", true, 2);
        it.add("wherefeature", SNIPPET, "", "Spock data-driven feature", "def \"${1:maps #input to #expected}\"() {\n\texpect:\n\t${2:input} == expected\n\n\twhere:\n\tinput || expected\n\t${3:1}     || ${4:1}$0\n}", true, 3);
        for (String m : List.of("setup", "cleanup", "setupSpec", "cleanupSpec")) it.add(m, SNIPPET, "()", "Spock fixture", "def " + m + "() {\n\t$0\n}", true, 4);
    }

    private static void keywords(Items it) {
        for (String k : "def return if else for while switch case try catch finally throw new in instanceof as assert null true false this super class interface enum trait extends implements static final private protected public abstract import break continue void int long double boolean var".split(" "))
            it.add(k, KEYWORD, "", "", k, false, 40);
    }

    private void imports(Source s, Items it, String before) {
        String path = before.replaceFirst("\\s*import\\s+(static\\s+)?", "");
        String pre = path.contains(".") ? path.substring(0, path.lastIndexOf('.')) : "";
        for (String p : types.packages(s)) {
            if (!p.startsWith(pre) || p.equals(pre) || !pre.isEmpty() && p.charAt(pre.length()) != '.') continue;
            String seg = (pre.isEmpty() ? p : p.substring(pre.length() + 1)).split("\\.")[0];
            it.add(seg, MODULE, "", "package", seg, false, 20);
        }
        types.each(s, it, (n, r) -> {
            String c = n.replace('$', '.');
            if (!pre.isEmpty() && c.lastIndexOf('.') == pre.length() && c.startsWith(pre)) it.doc(it.add(Sym.simple(n), Math.max(CLASS, types.kind(s, n)), "", pre, Sym.simple(n), false, 10), Sym.type(n));
        });
    }

    private void packages(Source s, Items it, Imports imports, String pkg) {
        for (String k : types.packages(s)) if (k.startsWith(pkg + ".")) { String seg = k.substring(pkg.length() + 1).split("\\.")[0]; it.add(seg, MODULE, "", "package", seg, false, 20); }
        types.each(s, it, (n, r) -> { if (n.startsWith(pkg + ".") && n.lastIndexOf('.') == pkg.length()) it.add(Sym.simple(n), CLASS, "", pkg, Sym.simple(n), false, 10); });
    }

    private void typeNames(Source s, Items it, Imports imports, boolean annotations) {
        types.each(s, it, (n, r) -> { if (!annotations || types.kind(s, n) == INTERFACE) type(s, it, imports, n, 10 + r, false); });
    }

    private void type(Source s, Items it, Imports imports, String binary, int rank, boolean construct) {
        String simple = Sym.simple(binary), canonical = binary.replace('$', '.');
        if (!it.matches(simple)) return;
        int k = types.kind(s, binary);
        if (k < 0) return;
        String insert = imports.conflict(canonical) ? canonical : simple;
        boolean call = construct && !it.hasParens();
        JsonObject o = it.add(simple, construct ? CTOR : k, "", canonical.contains(".") ? canonical.substring(0, canonical.lastIndexOf('.')) : "", call ? escape(insert) + "($1)$0" : insert, call, rank + (imports.visible(canonical) ? 0 : 2));
        edits(o, imports.add(canonical));
        it.doc(o, Sym.type(binary));
    }
}
