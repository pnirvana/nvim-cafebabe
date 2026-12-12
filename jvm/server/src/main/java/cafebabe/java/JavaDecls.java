package cafebabe.java;

import cafebabe.Decl;
import cafebabe.Decl.Kind;
import cafebabe.Sym;
import cafebabe.Text.Span;

import com.sun.source.tree.*;
import com.sun.source.util.TreePath;

import java.util.*;

import javax.lang.model.element.Modifier;

/** Extracts declarations from an unattributed Java parse tree. */
public final class JavaDecls {
    public static List<Decl> of(JavaUnit u) {
        List<Decl> out = new ArrayList<>();
        String pkg = u.cu.getPackageName() == null ? "" : u.cu.getPackageName() + ".";
        TreePath root = new TreePath(u.cu);
        for (Tree t : u.cu.getTypeDecls()) if (t instanceof ClassTree c) out.add(type(u, c, pkg, new TreePath(root, c)));
        return out;
    }

    private static Decl type(JavaUnit u, ClassTree c, String prefix, TreePath path) {
        Kind k = switch (c.getKind()) {
            case INTERFACE -> Kind.INTERFACE;
            case ENUM -> Kind.ENUM;
            case RECORD -> Kind.RECORD;
            case ANNOTATION_TYPE -> Kind.ANNOTATION;
            default -> Kind.CLASS;
        };
        String name = c.getSimpleName().toString(), fqn = prefix + name;
        Decl d = new Decl(k, name, fqn, List.of(), u.span(c), typeName(u, c));
        meta(u, d, c.getModifiers(), path);
        List<String> sup = new ArrayList<>();
        if (c.getExtendsClause() != null) sup.add(raw(c.getExtendsClause()));
        for (Tree i : c.getImplementsClause()) sup.add(raw(i));
        d.supers = sup;
        d.detail = sup.isEmpty() ? "" : ": " + String.join(", ", sup);
        boolean iface = k == Kind.INTERFACE || k == Kind.ANNOTATION;
        for (Tree m : c.getMembers()) {
            TreePath p = new TreePath(path, m);
            Span full = u.span(m);
            if (full == null) continue;
            if (m instanceof ClassTree n) d.children.add(type(u, n, fqn + "$", p));
            else if (m instanceof VariableTree v) {
                Span s = u.name(v);
                if (s == null) continue;
                boolean constant = k == Kind.ENUM && v.getInitializer() instanceof NewClassTree && full.start() == s.start();
                Decl f = new Decl(constant ? Kind.CONSTANT : Kind.FIELD, v.getName().toString(), fqn, List.of(), full, s);
                f.detail = constant ? "" : String.valueOf(v.getType());
                meta(u, f, v.getModifiers(), p);
                f.isStatic |= iface || constant;
                d.children.add(f);
            } else if (m instanceof MethodTree x) {
                boolean ctor = x.getName().contentEquals("<init>");
                Span s = u.name(x);
                if (s == null) continue;
                List<String> ps = new ArrayList<>();
                StringJoiner show = new StringJoiner(", ", "(", ")");
                for (VariableTree v : x.getParameters()) {
                    String t = String.valueOf(v.getType());
                    ps.add(t);
                    show.add(t + " " + v.getName());
                }
                Decl f = new Decl(ctor ? Kind.CTOR : Kind.METHOD, ctor ? name : x.getName().toString(), fqn, ps, full, s);
                f.detail = show + (ctor ? "" : ": " + x.getReturnType());
                meta(u, f, x.getModifiers(), p);
                f.isAbstract |= iface && x.getBody() == null;
                d.children.add(f);
            }
        }
        return d;
    }

    private static Span typeName(JavaUnit u, ClassTree c) {
        // No symbol exists before attribution, so search after the modifiers.
        int from = Math.max(u.start(c), u.end(c.getModifiers()));
        int i = cafebabe.Text.find(u.text.s, c.getSimpleName().toString(), from);
        return i < 0 ? null : new Span(i, i + c.getSimpleName().length());
    }

    private static void meta(JavaUnit u, Decl d, ModifiersTree m, TreePath path) {
        d.isStatic = m.getFlags().contains(Modifier.STATIC);
        d.isPrivate = m.getFlags().contains(Modifier.PRIVATE);
        d.isAbstract = m.getFlags().contains(Modifier.ABSTRACT);
        Set<String> a = new LinkedHashSet<>();
        for (AnnotationTree x : m.getAnnotations()) a.add(Sym.simple(x.getAnnotationType().toString()));
        d.annotations = a;
        d.doc = u.trees.getDocComment(path);
    }

    private static String raw(Tree t) { return (t instanceof ParameterizedTypeTree p ? p.getType() : t).toString(); }
}
