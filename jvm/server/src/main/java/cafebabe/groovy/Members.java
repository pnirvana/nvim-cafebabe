package cafebabe.groovy;

import org.codehaus.groovy.ast.*;

import java.util.*;

/** Member lookup over Groovy class nodes, including properties synthesised from accessors. */
final class Members {
    static List<ClassNode> hierarchy(ClassNode t) {
        LinkedHashSet<ClassNode> out = new LinkedHashSet<>();
        Deque<ClassNode> q = new ArrayDeque<>();
        if (t != null) q.add(t);
        while (!q.isEmpty()) {
            ClassNode c = q.poll();
            if (!out.add(c)) continue;
            try {
                if (c.getSuperClass() != null) q.add(c.getSuperClass());
                Collections.addAll(q, c.getInterfaces());
            } catch (RuntimeException | LinkageError ignored) { }
        }
        out.add(ClassHelper.OBJECT_TYPE);
        return new ArrayList<>(out);
    }

    static FieldNode field(ClassNode t, String name) {
        if (t == null || name == null) return null;
        for (ClassNode c : hierarchy(t)) {
            FieldNode f = c.getDeclaredField(name);
            if (f != null) return f;
        }
        return null;
    }

    /** Field, Groovy property or bean accessor behind obj.name. */
    static Object property(ClassNode t, String name, boolean write) {
        if (t == null || name == null || name.isEmpty()) return null;
        String cap = Character.toUpperCase(name.charAt(0)) + name.substring(1);
        for (ClassNode c : hierarchy(t)) {
            PropertyNode p = c.getProperty(name);
            if (p != null) return p.getField() != null ? p.getField() : p;
            for (String g : write ? new String[] {"set" + cap, "get" + cap, "is" + cap} : new String[] {"get" + cap, "is" + cap, "set" + cap})
                for (MethodNode m : c.getDeclaredMethods(g)) if (m.getParameters().length == (g.startsWith("set") ? 1 : 0) && !m.isStatic()) return m;
        }
        return field(t, name);
    }

    static String typeName(ClassNode t) {
        if (t == null) return "java.lang.Object";
        if (t.isArray()) return typeName(t.getComponentType()) + "[]";
        return t.redirect().isArray() ? typeName(t.redirect()) : t.redirect().getName();
    }

    static List<String> params(MethodNode m) {
        List<String> out = new ArrayList<>();
        for (Parameter p : m.getParameters()) out.add(typeName(p.getType()));
        return out;
    }

    /** Human-readable type with generics. */
    static String show(ClassNode t) {
        if (t == null) return "Object";
        if (t.isArray()) return show(t.getComponentType()) + "[]";
        if (t.isGenericsPlaceHolder()) return t.getUnresolvedName();
        String n = t.getName();
        n = n.substring(n.lastIndexOf('.') + 1).replace('$', '.');
        GenericsType[] g = t.getGenericsTypes();
        if (g == null || g.length == 0) return n;
        StringJoiner j = new StringJoiner(", ", n + "<", ">");
        for (GenericsType x : g) {
            if (x.isWildcard()) j.add(x.getUpperBounds() != null ? "? extends " + show(x.getUpperBounds()[0]) : x.getLowerBound() != null ? "? super " + show(x.getLowerBound()) : "?");
            else if (x.isPlaceholder()) j.add(x.getName());
            else j.add(show(x.getType()));
        }
        return j.toString();
    }

    static String signature(MethodNode m) {
        StringJoiner j = new StringJoiner(", ", "(", ")");
        Parameter[] ps = m.getParameters();
        for (int i = 0; i < ps.length; i++) {
            String t = show(ps[i].getType());
            if (i == ps.length - 1 && t.endsWith("[]") && (m.getModifiers() & 0x80) != 0) t = t.substring(0, t.length() - 2) + "...";
            j.add((ps[i].isDynamicTyped() ? "def" : t) + " " + ps[i].getName());
        }
        return j.toString();
    }
}
