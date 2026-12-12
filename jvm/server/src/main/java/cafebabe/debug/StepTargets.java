package cafebabe.debug;

import cafebabe.*;
import cafebabe.Sources.Source;
import cafebabe.Sym.Kind;

import com.google.gson.*;

import java.util.*;

/** The calls of a line that stepping into can lead to, in the order they run. */
public final class StepTargets {
    private record Call(Sym sym, int end) { }

    /** [{name, owner, nth, label}]; nth counts the calls of the same name before it. */
    public static JsonArray of(Engine e, Source s, int line) {
        List<Call> calls = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (Sym.Ref r : e.unit(s).refs()) {
            if (r.decl() || r.sym().kind() != Kind.METHOD && r.sym().kind() != Kind.CTOR || s.text.line(r.span().start()) != line) continue;
            if (seen.add(r.span().start()) && !DebugServer.machinery(r.sym().owner())) calls.add(new Call(r.sym(), end(s.text.s, r.span().end())));
        }
        calls.sort(Comparator.comparingInt(Call::end)); // arguments run before the call they are for
        JsonArray out = new JsonArray();
        Map<String, Integer> names = new HashMap<>();
        for (Call c : calls) {
            Sym y = c.sym;
            List<String> params = y.params() == null ? List.of() : y.params().stream().map(Sym::simple).toList();
            String call = (y.kind() == Kind.CTOR ? "new " + Sym.simple(y.owner()) : Sym.simple(y.owner()) + "." + y.name()) + "(" + String.join(", ", params) + ")";
            String name = y.kind() == Kind.CTOR ? "<init>" : y.name();
            out.add(J.obj("name", name, "owner", y.owner(), "nth", names.merge(y.kind() == Kind.CTOR ? name + y.owner() : name, 1, Integer::sum), "label", call));
        }
        return out;
    }

    /** End of the argument list that follows a name. */
    private static int end(String t, int i) {
        int p = i;
        if (p < t.length() && t.charAt(p) == '<') while (p < t.length() && t.charAt(p) != '(' && t.charAt(p) != ';') p++;
        while (p < t.length() && Character.isWhitespace(t.charAt(p))) p++;
        if (p >= t.length() || t.charAt(p) != '(') return i;
        int depth = 0;
        for (; p < t.length(); p++) {
            char c = t.charAt(p);
            if (c == '"' || c == '\'') {
                for (p++; p < t.length() && t.charAt(p) != c && t.charAt(p) != '\n'; p++) if (t.charAt(p) == '\\') p++;
            } else if (c == '(') depth++;
            else if (c == ')' && --depth == 0) return p;
        }
        return i;
    }
}
