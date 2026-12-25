package cafebabe.java;

import cafebabe.Decl;
import cafebabe.Decl.Kind;
import cafebabe.Text.Span;

import com.sun.source.tree.Tree;
import com.sun.tools.javac.code.Flags;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.tree.JCTree;

import java.util.*;
import java.util.function.Function;

import javax.lang.model.element.*;
import javax.lang.model.type.TypeMirror;

/** Members that exist only after annotation processing (Lombok), found by comparing the attributed unit with the parse. */
public final class JavaGenerated {
    public static final String MARK = " · Lombok";

    private JavaGenerated() { }

    /**
     * Generated members by the binary name of the type that holds them.
     * @param place where a member without a usable position of its own is shown: given the type's declaration and the member
     */
    public static Map<String, List<Decl>> of(JavaUnit u, List<Decl> parsed, Function<Decl, Function<Decl, Span>> place) {
        Map<String, List<Decl>> out = new HashMap<>();
        Map<String, TypeElement> types = new HashMap<>();
        for (Element e : u.elements == null ? List.<Element>of() : topLevel(u)) collect(u, e, types);
        Decl.walk(parsed, d -> {
            if (!d.isType()) return;
            TypeElement te = types.get(d.owner);
            if (te == null) return;
            List<Decl> extra = members(u, te, d, place.apply(d));
            if (!extra.isEmpty()) out.put(d.owner, extra);
        });
        return out;
    }

    private static List<Element> topLevel(JavaUnit u) {
        List<Element> out = new ArrayList<>();
        for (Tree t : u.cu.getTypeDecls()) {
            Element e = t instanceof JCTree.JCClassDecl c ? c.sym : null;
            if (e != null) out.add(e);
        }
        return out;
    }

    private static void collect(JavaUnit u, Element e, Map<String, TypeElement> out) {
        if (!(e instanceof TypeElement te)) return;
        out.put(u.elements.getBinaryName(te).toString(), te);
        for (Element c : te.getEnclosedElements()) collect(u, c, out);
    }

    private static List<Decl> members(JavaUnit u, TypeElement te, Decl parsed, Function<Decl, Span> place) {
        List<Decl> out = new ArrayList<>(), types = new ArrayList<>();
        String owner = u.elements.getBinaryName(te).toString();
        for (Element e : te.getEnclosedElements()) {
            if (implicit(te, e)) continue;
            if (e instanceof TypeElement nested) {
                if (written(parsed, e)) continue;
                Decl t = new Decl(kind(nested), nested.getSimpleName().toString(), u.elements.getBinaryName(nested).toString(), List.of(), new Span(0, 0), null);
                t.detail = MARK.substring(3);
                Span at = anchor(u, e, parsed, t, place, te);
                int from = at.start(), to = at.end();
                for (Decl c : members(u, nested, t, x -> { Span f = place.apply(x); return f != null ? f : at; })) {
                    t.children.add(c);
                    from = Math.min(from, c.full.start());
                    to = Math.max(to, c.full.end());
                }
                types.add(copy(t, new Span(from, to), at));
                continue;
            }
            if (written(parsed, e)) continue;
            Decl d = member(owner, e);
            if (d == null) continue;
            Span at = anchor(u, e, parsed, d, place, te);
            out.add(copy(d, at, at));
        }
        out.addAll(types);
        return out;
    }

    /** Members the language itself adds, which IDEs leave out of outlines. */
    private static boolean implicit(TypeElement owner, Element e) {
        if (e instanceof Symbol s && (s.flags() & (Flags.GENERATEDCONSTR | Flags.MANDATED | Flags.GENERATED_MEMBER | Flags.SYNTHETIC)) != 0) return true;
        if (owner.getKind() == ElementKind.ENUM && e instanceof ExecutableElement x) {
            String n = x.getSimpleName().toString();
            if (n.equals("values") && x.getParameters().isEmpty() || n.equals("valueOf") && x.getParameters().size() == 1) return true;
        }
        if (owner.getKind() == ElementKind.RECORD && e instanceof ExecutableElement x && x.getParameters().isEmpty()) {
            for (Element c : owner.getEnclosedElements())
                if (c.getKind() == ElementKind.RECORD_COMPONENT && c.getSimpleName().contentEquals(x.getSimpleName())) return true;
        }
        return e.getKind() == ElementKind.RECORD_COMPONENT || e.getKind() == ElementKind.STATIC_INIT || e.getKind() == ElementKind.INSTANCE_INIT;
    }

    /** Whether the parse already has this member. */
    private static boolean written(Decl type, Element e) {
        String name = e.getSimpleName().toString();
        for (Decl c : type.children) {
            switch (e.getKind()) {
                case CONSTRUCTOR -> { if (c.kind == Kind.CTOR && c.params.size() == ((ExecutableElement) e).getParameters().size()) return true; }
                case METHOD -> { if (c.kind == Kind.METHOD && c.name.equals(name) && c.params.size() == ((ExecutableElement) e).getParameters().size()) return true; }
                case FIELD, ENUM_CONSTANT -> { if (c.isVariable() && c.name.equals(name)) return true; }
                default -> { if (c.isType() && c.name.equals(name)) return true; }
            }
        }
        return false;
    }

    private static Kind kind(TypeElement t) {
        return switch (t.getKind()) {
            case INTERFACE -> Kind.INTERFACE;
            case ENUM -> Kind.ENUM;
            case RECORD -> Kind.RECORD;
            case ANNOTATION_TYPE -> Kind.ANNOTATION;
            default -> Kind.CLASS;
        };
    }

    private static Decl member(String owner, Element e) {
        Decl d;
        if (e instanceof ExecutableElement x) {
            boolean ctor = x.getKind() == ElementKind.CONSTRUCTOR;
            List<String> ps = new ArrayList<>();
            StringJoiner show = new StringJoiner(", ", "(", ")");
            for (VariableElement v : x.getParameters()) {
                String t = simple(v.asType());
                ps.add(t);
                show.add(t + " " + v.getSimpleName());
            }
            String name = ctor ? simpleName(owner) : x.getSimpleName().toString();
            d = new Decl(ctor ? Kind.CTOR : Kind.METHOD, name, owner, ps, new Span(0, 0), null);
            d.detail = show + (ctor ? "" : ": " + simple(x.getReturnType())) + MARK;
        } else if (e instanceof VariableElement v) {
            d = new Decl(Kind.FIELD, v.getSimpleName().toString(), owner, List.of(), new Span(0, 0), null);
            d.detail = simple(v.asType()) + MARK;
        } else {
            return null;
        }
        d.isStatic = e.getModifiers().contains(Modifier.STATIC);
        d.isPrivate = e.getModifiers().contains(Modifier.PRIVATE);
        return d;
    }

    /** The annotation or field that made the member, as far as the processor left a position behind. */
    private static Span anchor(JavaUnit u, Element e, Decl type, Decl d, Function<Decl, Span> place, TypeElement owner) {
        Span own = null;
        if (u.trees.getTree(e) instanceof JCTree t && t.pos >= 0 && t.pos < u.text.s.length()) own = word(u.text.s, t.pos);
        Span inside = new Span(Math.min(type.full.start(), type.span.start()), Math.max(type.full.end(), type.span.end()));
        if (own != null && inside.has(own.start()) && inside.has(own.end()) && !own.equals(type.span)) return own;
        Span field = place.apply(d);
        if (field != null) return field;
        Span a = annotation(u.text.s, type, causes(e, owner));
        return a != null ? a : type.span;
    }

    /** Simple names of the annotations that may have generated a member, most specific first. */
    private static List<String> causes(Element e, TypeElement owner) {
        String n = e.getSimpleName().toString();
        if (e instanceof TypeElement) return List.of("Builder", "SuperBuilder", "FieldNameConstants");
        if (e instanceof VariableElement) return List.of("Slf4j", "Log4j2", "Log", "CommonsLog", "Log4j", "XSlf4j", "JBossLog", "Flogger", "CustomLog", "FieldNameConstants");
        if (e.getKind() == ElementKind.CONSTRUCTOR) {
            int ps = ((ExecutableElement) e).getParameters().size(), fields = 0;
            for (Element f : owner.getEnclosedElements()) if (f.getKind() == ElementKind.FIELD && !f.getModifiers().contains(Modifier.STATIC)) fields++;
            if (ps == 0) return List.of("NoArgsConstructor", "Data", "RequiredArgsConstructor", "AllArgsConstructor");
            if (ps == fields) return List.of("AllArgsConstructor", "Value", "Builder", "RequiredArgsConstructor", "Data");
            return List.of("RequiredArgsConstructor", "Data", "AllArgsConstructor");
        }
        return switch (n) {
            case "equals", "hashCode", "canEqual" -> List.of("EqualsAndHashCode", "Data", "Value");
            case "toString" -> List.of("ToString", "Data", "Value");
            case "builder", "toBuilder" -> List.of("Builder", "SuperBuilder");
            default -> n.matches("(get|is)\\p{Lu}.*") ? List.of("Getter", "Data", "Value")
                    : n.matches("set\\p{Lu}.*") ? List.of("Setter", "Data")
                    : n.matches("with\\p{Lu}.*") ? List.of("With", "Wither") : List.of();
        };
    }

    /** The first of the annotations written before the type's name. */
    private static Span annotation(String text, Decl type, List<String> names) {
        if (type.full.start() >= type.span.start()) return null;
        Map<String, Span> found = new HashMap<>();
        var m = java.util.regex.Pattern.compile("@((?:[\\w$]+\\.)*([\\w$]+))").matcher(text).region(type.full.start(), type.span.start());
        while (m.find()) found.putIfAbsent(m.group(2), new Span(m.start(), m.end()));
        for (String n : names) if (found.containsKey(n)) return found.get(n);
        return null;
    }

    /** The annotation or identifier at an offset. */
    static Span word(String s, int at) {
        int i = at, j = at;
        if (i < s.length() && s.charAt(i) == '@') j++;
        while (j < s.length() && (Character.isJavaIdentifierPart(s.charAt(j)) || s.charAt(j) == '.' && j + 1 < s.length() && Character.isJavaIdentifierStart(s.charAt(j + 1)))) j++;
        return j == i ? null : new Span(i, j);
    }

    private static Decl copy(Decl d, Span full, Span span) {
        Decl c = new Decl(d.kind, d.name, d.owner, d.params, full, span);
        c.detail = d.detail;
        c.isStatic = d.isStatic;
        c.isPrivate = d.isPrivate;
        c.children.addAll(d.children);
        return c;
    }

    /** Short names for types: java.util.List<java.lang.String> becomes List<String>. */
    static String simple(TypeMirror t) { return String.valueOf(t).replaceAll("\\b(?:[a-z_$][\\w$]*\\.)+(?=[A-Za-z_$])", ""); }

    private static String simpleName(String binary) { return binary.substring(Math.max(binary.lastIndexOf('.'), binary.lastIndexOf('$')) + 1); }
}
