package cafebabe;

import cafebabe.Sources.Source;
import cafebabe.groovy.*;
import cafebabe.java.*;

import com.google.gson.*;

import java.util.*;
import java.util.regex.*;

/** Runs the inspections for a file and applies settings and suppressions. */
public final class Inspections {
    private final Engine engine;

    Inspections(Engine e) { engine = e; }

    /** Findings to show, with their final severity. */
    public List<Finding> of(Source s) {
        JsonObject set = J.sub(engine.settings, "inspections");
        if (!J.bool(engine.settings, "inspect", true) || s.scope == null) return List.of();
        List<Finding> all = new ArrayList<>(), out = new ArrayList<>();
        try {
            Unit u = engine.unit(s);
            all.addAll(u instanceof JavaUnit j ? new JavaInspections(j, s).run() : new GroovyInspections((GroovyUnit) u, s).run());
        } catch (RuntimeException | AssertionError e) { // never at the expense of compiler errors
            Log.warn("inspections of " + s.path, e);
        }
        all.addAll(engine.spring.inspect(s));
        for (Finding f : all) {
            JsonElement v = set.get(f.id());
            String level = v == null || !v.isJsonPrimitive() ? "" : v.getAsString();
            int sev = switch (level) { case "false", "off" -> 0; case "error" -> 1; case "warn", "warning" -> 2; case "info" -> 3; case "hint" -> 4; default -> f.severity(); };
            if (sev > 0 && !suppressed(s, f)) out.add(sev == f.severity() ? f : new Finding(f.span(), f.id(), sev, f.message(), f.fixes()));
        }
        out.sort(Comparator.comparingInt(f -> f.span().start()));
        return out;
    }

    JsonArray diagnostics(Source s) {
        return J.arr(of(s), f -> {
            JsonObject d = J.obj("range", s.text.range(f.span()), "severity", f.severity(), "source", "cafebabe", "code", f.id(), "message", f.message());
            if (f.id().equals("unused")) d.add("tags", J.arr(List.of(1)));
            return d;
        });
    }

    private static final Pattern COMMENT = Pattern.compile("//\\s*noinspection\\s+([\\w, ]+)");

    private boolean suppressed(Source s, Finding f) {
        int line = s.text.line(f.span().start());
        for (int l = line - 1; l >= 0 && l >= line - 2; l--) {
            Matcher m = COMMENT.matcher(s.text.lineText(l));
            if (m.find() && names(m.group(1), f.id())) return true;
            if (!s.text.lineText(l).strip().startsWith("@")) break; // an annotation may sit in between
        }
        // On a local variable or statement; declarations are handled below.
        if (Pattern.compile("@SuppressWarnings\\s*\\(([^)]*)\\)").matcher(s.text.lineText(line) + (line > 0 ? "\n" + s.text.lineText(line - 1) : "")).results().anyMatch(r -> names(r.group(1), f.id()))) return true;
        for (List<Decl> ds = engine.decls(s); ; ) {
            Decl in = null;
            for (Decl d : ds) if (d.full.has(f.span().start())) in = d;
            if (in == null) return false;
            if (in.annotations.contains("SuppressWarnings")) for (Anno a : Anno.parse(s.text.s, in.full.start(), in.span.start(), s.groovy))
                if (a.name().equals("SuppressWarnings") && names(s.text.s.substring(a.start(), a.end()), f.id())) return true;
            ds = in.children;
        }
    }

    private static boolean names(String list, String id) {
        Matcher m = Pattern.compile("\\w+").matcher(list);
        while (m.find()) if (m.group().equals(id) || m.group().equalsIgnoreCase("all")) return true;
        return false;
    }
}
