package cafebabe.groovy;

import cafebabe.*;
import cafebabe.Decl.Kind;
import cafebabe.Text.Span;

import org.codehaus.groovy.ast.*;
import org.codehaus.groovy.ast.stmt.*;

import java.util.*;

/** Extracts declarations from an unresolved Groovy AST. */
final class GroovyDecls {
    private final Text text;

    private GroovyDecls(Text t) { text = t; }

    static List<Decl> of(ModuleNode m, Text t) {
        GroovyDecls d = new GroovyDecls(t);
        List<Decl> out = new ArrayList<>();
        for (ClassNode c : m.getClasses()) if (c.getOuterClass() == null) out.add(d.type(c));
        return out;
    }

    static Span span(Text t, ASTNode n) {
        if (n == null || n.getLineNumber() <= 0) return null;
        int s = t.offset(n.getLineNumber() - 1, n.getColumnNumber() - 1);
        int e = n.getLastLineNumber() <= 0 ? s : t.offset(n.getLastLineNumber() - 1, n.getLastColumnNumber() - 1);
        return new Span(s, Math.max(s, e));
    }

    /** Span of a declared name (identifier, or the text inside quotes for Spock features). */
    static Span name(Text t, AnnotatedNode n, String name) {
        Span full = span(t, n);
        if (full == null || name == null) return null;
        int from = full.start();
        for (AnnotationNode a : n.getAnnotations()) { Span s = span(t, a); if (s != null && s.end() > from && s.end() <= full.end()) from = s.end(); }
        ClassNode type = n instanceof MethodNode m ? m.getReturnType() : n instanceof Variable v ? v.getOriginType() : null;
        Span ts = type == null ? null : span(t, type);
        if (ts != null && ts.end() > from && ts.end() <= full.end()) from = ts.end();
        if (n instanceof MethodNode && !isIdentifier(name)) {
            for (int q = from; q < full.end(); q++) {
                char c = t.s.charAt(q);
                if (c != '"' && c != '\'') continue;
                int e = q + 1;
                while (e < t.s.length() && t.s.charAt(e) != c && t.s.charAt(e) != '\n') e += t.s.charAt(e) == '\\' ? 2 : 1;
                return new Span(q + 1, Math.min(e, t.s.length()));
            }
            return new Span(from, from);
        }
        int i = Text.find(t.s, name, from);
        return i < 0 || i > full.end() ? null : new Span(i, i + name.length());
    }

    static boolean isIdentifier(String s) {
        if (s.isEmpty() || !Character.isJavaIdentifierStart(s.charAt(0))) return false;
        for (char c : s.toCharArray()) if (!Character.isJavaIdentifierPart(c)) return false;
        return true;
    }

    /** A feature is a method containing Spock block labels. */
    static boolean feature(MethodNode m) {
        if (m.getCode() instanceof BlockStatement b)
            for (Statement s : b.getStatements()) if (s.getStatementLabels() != null) for (String l : s.getStatementLabels()) if (LABELS.contains(l)) return true;
        return false;
    }

    static final Set<String> LABELS = Set.of("given", "setup", "when", "then", "expect", "where", "cleanup", "and", "combined", "filter");

    private Decl type(ClassNode c) {
        boolean trait = false;
        for (AnnotationNode a : c.getAnnotations()) trait |= a.getClassNode().getName().endsWith("Trait");
        Kind k = trait ? Kind.TRAIT : c.isAnnotationDefinition() ? Kind.ANNOTATION : c.isInterface() ? Kind.INTERFACE : c.isEnum() ? Kind.ENUM : c.isRecord() ? Kind.RECORD : Kind.CLASS;
        String simple = Sym.simple(c.getName());
        Span full = span(text, c);
        if (full == null) full = new Span(0, c.isScript() ? text.s.length() : 0);
        Decl d = new Decl(k, simple, c.getName(), List.of(), full, c.isScript() ? null : name(text, c, simple));
        meta(d, c, c.getModifiers());
        List<String> sup = new ArrayList<>();
        ClassNode s = c.getUnresolvedSuperClass(false);
        if (s != null && s != ClassHelper.OBJECT_TYPE && !c.isScript()) sup.add(s.getUnresolvedName());
        for (ClassNode i : c.getUnresolvedInterfaces(false)) sup.add(i.getUnresolvedName());
        d.supers = sup;
        d.detail = sup.isEmpty() ? "" : ": " + String.join(", ", sup);
        Set<String> props = new HashSet<>();
        for (PropertyNode p : c.getProperties()) {
            props.add(p.getName());
            variable(d, p, p.getField() == null ? p : p.getField(), p.getName(), Kind.PROPERTY, p.getModifiers(), p.isDynamicTyped(), p.getType());
        }
        for (FieldNode f : c.getFields()) if (!props.contains(f.getName()) && f.getLineNumber() > 0)
            variable(d, f, f, f.getName(), f.isEnum() ? Kind.CONSTANT : Kind.FIELD, f.getModifiers(), f.isDynamicTyped(), f.getType());
        for (ConstructorNode m : c.getDeclaredConstructors()) if (m.getLineNumber() > 0) method(d, m, simple, Kind.CTOR);
        for (MethodNode m : c.getMethods()) if (m.getLineNumber() > 0 && !m.isSynthetic() && !(c.isScript() && m.getName().equals("run"))) method(d, m, m.getName(), feature(m) ? Kind.FEATURE : Kind.METHOD);
        for (var it = c.getInnerClasses(); it.hasNext(); ) {
            InnerClassNode in = it.next();
            if (!in.isAnonymous() && in.getLineNumber() > 0) d.children.add(type(in));
        }
        d.children.sort(Comparator.comparingInt(x -> x.full.start()));
        return d;
    }

    private void variable(Decl d, AnnotatedNode n, AnnotatedNode at, String name, Kind k, int mod, boolean dynamic, ClassNode type) {
        Span full = span(text, n);
        if (full == null) full = span(text, at);
        if (full == null) return;
        Decl v = new Decl(k, name, d.owner, List.of(), full, name(text, n.getLineNumber() > 0 ? n : at, name));
        v.detail = dynamic ? "def" : Members.show(type);
        meta(v, at, mod);
        d.children.add(v);
    }

    private void method(Decl d, MethodNode m, String name, Kind k) {
        List<String> ps = new ArrayList<>();
        int required = 0;
        for (Parameter p : m.getParameters()) {
            ps.add(Members.show(p.getType()));
            if (!p.hasInitialExpression()) required++;
        }
        Decl x = new Decl(k, name, d.owner, ps, span(text, m), name(text, m, name));
        x.required = required;
        x.detail = k == Kind.FEATURE ? "" : "(" + String.join(", ", ps) + ")" + (k == Kind.CTOR || m.isDynamicReturnType() ? "" : ": " + Members.show(m.getReturnType()));
        meta(x, m, m.getModifiers());
        d.children.add(x);
    }

    private void meta(Decl d, AnnotatedNode n, int mod) {
        d.isStatic = (mod & 8) != 0;
        d.isPrivate = (mod & 2) != 0;
        d.isAbstract = (mod & 0x400) != 0;
        Set<String> a = new LinkedHashSet<>();
        for (AnnotationNode x : n.getAnnotations()) a.add(Sym.simple(x.getClassNode().getUnresolvedName()));
        d.annotations = a;
        if (n.getGroovydoc() != null && n.getGroovydoc().isPresent()) d.doc = n.getGroovydoc().getContent();
    }
}
