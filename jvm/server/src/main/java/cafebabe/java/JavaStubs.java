package cafebabe.java;

import java.util.*;

import javax.lang.model.element.*;

/** Generates implementations of inherited abstract methods. */
public final class JavaStubs {
    public static List<String> missing(JavaUnit u, String type, Set<String> imports) {
        List<String> out = new ArrayList<>();
        TypeElement t = u.elements.getTypeElement(type.replace('$', '.'));
        if (t == null || t.getModifiers().contains(Modifier.ABSTRACT)) return out;
        for (ExecutableElement m : JavaCompletion.overridable(u, t)) {
            if (!m.getModifiers().contains(Modifier.ABSTRACT)) continue;
            // An inherited concrete method may already satisfy the interface.
            boolean done = false;
            for (Element e : u.elements.getAllMembers(t))
                if (e instanceof ExecutableElement x && !x.getModifiers().contains(Modifier.ABSTRACT) && x.getSimpleName().equals(m.getSimpleName()) && u.elements.overrides(x, m, t)) done = true;
            if (done) continue;
            out.add(JavaCompletion.stub(u, t, m, false));
            imports.addAll(JavaCompletion.mentioned(u, m));
        }
        return out;
    }
}
