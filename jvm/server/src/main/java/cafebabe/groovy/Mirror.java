package cafebabe.groovy;

import cafebabe.java.JavaUnit;

import org.codehaus.groovy.ast.*;
import org.codehaus.groovy.ast.expr.*;
import org.codehaus.groovy.control.ClassNodeResolver;
import org.codehaus.groovy.control.CompilationUnit;

import java.util.*;

import javax.lang.model.element.*;
import javax.lang.model.type.*;

/** Presents Java source types (javac symbols) to the Groovy compiler, so uncompiled Java is visible from Groovy. */
final class Mirror {
    private final JavaUnit world;
    private final ClassNodeResolver resolver;
    private final CompilationUnit unit;

    Mirror(JavaUnit world, ClassNodeResolver resolver, CompilationUnit unit) {
        this.world = world;
        this.resolver = resolver;
        this.unit = unit;
    }

    ClassNode find(String binaryName) {
        TypeElement e = world.elements.getTypeElement(binaryName.replace('$', '.'));
        return e == null || e.asType().getKind() == TypeKind.ERROR ? null : new Node(e, binaryName);
    }

    final class Node extends ClassNode {
        final TypeElement element;
        private boolean supers, members;

        Node(TypeElement e, String name) {
            super(name, modifiers(e), null, null, MixinNode.EMPTY_ARRAY);
            element = e;
            isPrimaryNode = false;
        }

        @Override public boolean isResolved() { return true; }
        @Override public Class getTypeClass() { throw new NoClassDefFoundError(getName()); }
        @Override public boolean isSealed() { return element.getModifiers().contains(Modifier.SEALED); }

        private void supers() {
            if (supers) return;
            supers = true;
            GenericsType[] g = params(element.getTypeParameters());
            if (g != null) { super.setGenericsTypes(g); super.setUsingGenerics(true); }
            TypeMirror s = element.getSuperclass();
            super.setSuperClass(s.getKind() == TypeKind.DECLARED ? type(s) : ClassHelper.OBJECT_TYPE);
            super.setInterfaces(element.getInterfaces().stream().filter(t -> t.getKind() == TypeKind.DECLARED).map(Mirror.this::type).toArray(ClassNode[]::new));
            annotate(this, element);
        }

        private void members() {
            if (members) return;
            members = true;
            for (Element m : element.getEnclosedElements()) {
                switch (m.getKind()) {
                    case FIELD, ENUM_CONSTANT -> {
                        FieldNode f = new FieldNode(m.getSimpleName().toString(), modifiers(m), type(m.asType()), this, null);
                        f.setDeclaringClass(this);
                        addField(f);
                    }
                    case METHOD, CONSTRUCTOR -> {
                        ExecutableElement x = (ExecutableElement) m;
                        Parameter[] ps = new Parameter[x.getParameters().size()];
                        for (int i = 0; i < ps.length; i++) {
                            VariableElement p = x.getParameters().get(i);
                            ps[i] = new Parameter(type(p.asType()), p.getSimpleName().toString());
                            annotate(ps[i], p);
                        }
                        ClassNode[] ex = x.getThrownTypes().stream().map(Mirror.this::type).toArray(ClassNode[]::new);
                        int mod = modifiers(m) | (x.isVarArgs() ? 0x80 : 0);
                        MethodNode n;
                        if (m.getKind() == ElementKind.CONSTRUCTOR) {
                            addConstructor((ConstructorNode) (n = new ConstructorNode(mod, ps, ex, null)));
                        } else {
                            n = new MethodNode(x.getSimpleName().toString(), mod, type(x.getReturnType()), ps, ex, null);
                            addMethod(n);
                        }
                        GenericsType[] g = params(x.getTypeParameters());
                        if (g != null) n.setGenericsTypes(g);
                        annotate(n, m);
                    }
                    default -> { }
                }
            }
        }

        @Override public List<AnnotationNode> getAnnotations() { supers(); return super.getAnnotations(); }
        @Override public List<AnnotationNode> getAnnotations(ClassNode t) { supers(); return super.getAnnotations(t); }
        @Override public GenericsType[] getGenericsTypes() { supers(); return super.getGenericsTypes(); }
        @Override public ClassNode[] getInterfaces() { supers(); return super.getInterfaces(); }
        @Override public ClassNode[] getUnresolvedInterfaces(boolean r) { supers(); return super.getUnresolvedInterfaces(r); }
        @Override public ClassNode getUnresolvedSuperClass(boolean r) { supers(); return super.getUnresolvedSuperClass(r); }
        @Override public boolean isUsingGenerics() { supers(); return super.isUsingGenerics(); }
        @Override public List<ConstructorNode> getDeclaredConstructors() { members(); return super.getDeclaredConstructors(); }
        @Override public FieldNode getDeclaredField(String n) { members(); return super.getDeclaredField(n); }
        @Override public List<MethodNode> getDeclaredMethods(String n) { members(); return super.getDeclaredMethods(n); }
        @Override public List<FieldNode> getFields() { members(); return super.getFields(); }
        @Override public List<MethodNode> getMethods() { members(); return super.getMethods(); }
        @Override public ClassNode getOuterClass() {
            Element o = element.getEnclosingElement();
            return o instanceof TypeElement t ? named(world.elements.getBinaryName(t).toString()) : null;
        }
    }

    private GenericsType[] params(List<? extends TypeParameterElement> ps) {
        if (ps.isEmpty()) return null;
        GenericsType[] out = new GenericsType[ps.size()];
        for (int i = 0; i < out.length; i++) {
            TypeParameterElement p = ps.get(i);
            ClassNode n = variable(p.getSimpleName().toString());
            ClassNode[] bounds = null;
            if (!busy.contains(p)) {
                busy.add(p);
                List<? extends TypeMirror> b = p.getBounds();
                if (!b.isEmpty() && !b.get(0).toString().equals("java.lang.Object")) bounds = b.stream().map(this::type).toArray(ClassNode[]::new);
                busy.remove(p);
            }
            out[i] = new GenericsType(n, bounds, null);
            out[i].setPlaceholder(true);
            out[i].setName(p.getSimpleName().toString());
            if (bounds != null) n.setRedirect(bounds[0].redirect());
        }
        return out;
    }

    private final Set<Object> busy = new HashSet<>();

    private static ClassNode variable(String name) {
        ClassNode n = ClassHelper.makeWithoutCaching(name);
        n.setGenericsPlaceHolder(true);
        n.setRedirect(ClassHelper.OBJECT_TYPE);
        return n;
    }

    private ClassNode named(String binary) {
        ClassNodeResolver.LookupResult r = resolver.resolveName(binary, unit);
        if (r == null) return ClassHelper.OBJECT_TYPE;
        if (!r.isSourceUnit()) return r.getClassNode();
        ClassNode known = unit.getAST().getClass(binary);
        if (known != null) return known;
        ClassNode n = ClassHelper.makeWithoutCaching(binary);
        unit.getAST().addClassNodeToCompile(n, r.getSourceUnit());
        unit.addSource(r.getSourceUnit());
        return n;
    }

    ClassNode type(TypeMirror t) {
        switch (t.getKind()) {
            case BOOLEAN: return ClassHelper.boolean_TYPE;
            case BYTE: return ClassHelper.byte_TYPE;
            case SHORT: return ClassHelper.short_TYPE;
            case INT: return ClassHelper.int_TYPE;
            case LONG: return ClassHelper.long_TYPE;
            case CHAR: return ClassHelper.char_TYPE;
            case FLOAT: return ClassHelper.float_TYPE;
            case DOUBLE: return ClassHelper.double_TYPE;
            case VOID: return ClassHelper.VOID_TYPE;
            case ARRAY: return type(((ArrayType) t).getComponentType()).makeArray();
            case TYPEVAR: {
                ClassNode n = variable(t.toString().replaceAll("@\\S+ ", ""));
                GenericsType g = new GenericsType(n);
                g.setPlaceholder(true);
                n.setGenericsTypes(new GenericsType[] {g});
                return n;
            }
            case DECLARED: {
                DeclaredType d = (DeclaredType) t;
                ClassNode base = named(world.elements.getBinaryName((TypeElement) d.asElement()).toString());
                if (d.getTypeArguments().isEmpty()) return base;
                ClassNode n = base.getPlainNodeReference();
                n.setGenericsTypes(d.getTypeArguments().stream().map(this::argument).toArray(GenericsType[]::new));
                return n;
            }
            default: return ClassHelper.OBJECT_TYPE; // erroneous types degrade to Object
        }
    }

    private GenericsType argument(TypeMirror a) {
        if (a instanceof WildcardType w) {
            ClassNode q = ClassHelper.makeWithoutCaching("?");
            q.setRedirect(ClassHelper.OBJECT_TYPE);
            GenericsType g = new GenericsType(q, w.getExtendsBound() == null ? null : new ClassNode[] {type(w.getExtendsBound())}, w.getSuperBound() == null ? null : type(w.getSuperBound()));
            g.setWildcard(true);
            return g;
        }
        ClassNode n = type(a);
        GenericsType g = new GenericsType(n);
        if (a.getKind() == TypeKind.TYPEVAR) { g.setPlaceholder(true); g.setName(n.getUnresolvedName()); }
        return g;
    }

    /** Only annotations the Groovy type checker interprets are carried over. */
    private void annotate(AnnotatedNode n, Element e) {
        for (AnnotationMirror a : e.getAnnotationMirrors()) {
            String name = a.getAnnotationType().toString();
            if (!name.equals("groovy.lang.DelegatesTo") && !name.startsWith("groovy.transform.stc.") && !name.equals("java.lang.Deprecated") && !name.equals("java.lang.FunctionalInterface")) continue;
            AnnotationNode an = new AnnotationNode(named(name));
            for (var v : a.getElementValues().entrySet()) {
                Object o = v.getValue().getValue();
                Expression x = o instanceof TypeMirror tm ? new ClassExpression(type(tm))
                        : o instanceof List<?> l ? new ListExpression(new ArrayList<>(l.stream().map(i -> (Expression) new ConstantExpression(((AnnotationValue) i).getValue())).toList()))
                        : new ConstantExpression(o);
                an.setMember(v.getKey().getSimpleName().toString(), x);
            }
            n.addAnnotation(an);
        }
    }

    private static int modifiers(Element e) {
        int m = 0;
        for (Modifier x : e.getModifiers()) m |= switch (x) {
            case PUBLIC -> 1;
            case PRIVATE -> 2;
            case PROTECTED -> 4;
            case STATIC -> 8;
            case FINAL -> 16;
            case VOLATILE -> 0x40;
            case TRANSIENT -> 0x80;
            case ABSTRACT -> 0x400;
            default -> 0;
        };
        if (e.getKind() == ElementKind.INTERFACE) m |= 0x600;
        if (e.getKind() == ElementKind.ANNOTATION_TYPE) m |= 0x2600;
        if (e.getKind() == ElementKind.ENUM || e.getKind() == ElementKind.ENUM_CONSTANT) m |= 0x4000;
        if (e.getKind() == ElementKind.ENUM_CONSTANT) m |= 25;
        return m;
    }
}
