package cafebabe;

import cafebabe.Sym.Ref;
import cafebabe.Text.Span;

import java.util.*;

/** An analysed file, Java or Groovy, as seen by language-independent features. */
public interface Unit {
    Sources.Source source();
    Text text();
    /** Every resolved occurrence, ordered by position. */
    List<Ref> refs();
    /** The method itself plus everything it overrides. */
    Set<Sym> family(Ref r);
    /** Signature line(s) shown on hover. */
    String describe(Ref r);
    /** LSP diagnostics. */
    List<com.google.gson.JsonObject> diagnostics();
    /** Binary names of all supertypes for each type declared in this file. */
    Map<String, Set<String>> supertypes();

    record Expr(Span span, String type) { }

    /** Expression exactly covering the (trimmed) selection, or null. */
    Expr expression(int start, int end);

    /** Innermost statement inside a block that contains the offset, or null. */
    Span statement(int offset);

    /** Source form of the type of a variable or method result. */
    String typeText(Ref r);

    default List<Ref> at(int offset) {
        List<Ref> out = new ArrayList<>();
        for (Ref r : refs()) if (r.span().has(offset)) out.add(r);
        // Prefer the occurrence that starts at the cursor over one that merely ends there.
        if (out.stream().anyMatch(r -> r.span().end() > offset)) out.removeIf(r -> r.span().end() == offset);
        out.sort(Comparator.comparingInt(r -> r.span().end() - r.span().start()));
        if (!out.isEmpty()) { var s = out.get(0).span(); out.removeIf(r -> !r.span().equals(s)); }
        return out;
    }
}
