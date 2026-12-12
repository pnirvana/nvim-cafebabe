package cafebabe;

import cafebabe.Sources.Source;
import cafebabe.Text.*;

import com.google.gson.*;

import java.util.*;
import java.util.regex.*;

/** Lombok's logger annotations only work with the library they are for. */
public final class Loggers {
    private record Kind(String annotation, String type, String library) { }

    /** In the order in which they are offered as replacements. */
    private static final List<Kind> KINDS = List.of(
            new Kind("lombok.extern.slf4j.Slf4j", "org.slf4j.Logger", "SLF4J"),
            new Kind("lombok.extern.log4j.Log4j2", "org.apache.logging.log4j.Logger", "Log4j 2"),
            new Kind("lombok.extern.apachecommons.CommonsLog", "org.apache.commons.logging.Log", "Commons Logging"),
            new Kind("lombok.extern.log4j.Log4j", "org.apache.log4j.Logger", "Log4j 1.x"),
            new Kind("lombok.extern.slf4j.XSlf4j", "org.slf4j.ext.XLogger", "slf4j-ext"),
            new Kind("lombok.extern.jbosslog.JBossLog", "org.jboss.logging.Logger", "JBoss Logging"),
            new Kind("lombok.extern.flogger.Flogger", "com.google.common.flogger.FluentLogger", "Flogger"));

    public static final String CODE = "lombok.logger";

    /** Name of an annotation at an offset and what it stands for, if its library is missing. */
    private static Kind missing(Engine engine, Source s, Span w) {
        String n = w == null ? "" : s.text.sub(w);
        for (Kind k : KINDS) if (Sym.simple(k.annotation).equals(n) && !there(engine, s, k)) return k;
        return null;
    }

    private static boolean there(Engine engine, Source s, Kind k) {
        return engine.library.names(s.scope).getOrDefault(Sym.simple(k.type), List.of()).contains(k.type) || engine.sources.type(s.scope, k.type) != null;
    }

    /** Replaces the compiler's message, which is about a package that the code does not mention. */
    static void diagnostics(Engine engine, Source s, JsonArray out) {
        if (s.groovy || s.scope == null || !s.text.s.contains("lombok.extern")) return;
        for (Matcher m = Pattern.compile("@(?:lombok\\.extern\\.\\w+\\.)?(\\w+)").matcher(s.text.s); m.find(); ) {
            if (!s.text.lineText(s.text.line(m.start())).stripLeading().startsWith("@")) continue; // in a comment
            Span w = new Span(m.start(1), m.end(1));
            Kind k = missing(engine, s, w);
            boolean used = k != null && (m.group().contains(".") || new Imports(s.text, false, s.pkg()).list.stream().anyMatch(i -> i.name().equals(k.annotation) || i.star() && i.name().equals(k.annotation.replaceAll("\\w+$", "*"))));
            if (!used) continue;
            String compiler = "package " + k.type.substring(0, k.type.lastIndexOf('.')) + " does not exist";
            for (var d = out.iterator(); d.hasNext(); ) {
                JsonObject o = d.next().getAsJsonObject();
                int at = s.text.offset(J.sub(J.sub(o, "range"), "start"));
                if (J.str(o, "message", "").startsWith(compiler) && !s.text.lineText(s.text.line(at)).contains(k.type.substring(0, k.type.lastIndexOf('.')))) d.remove();
            }
            out.add(J.obj("range", s.text.range(m.start(), m.end()), "severity", 1, "source", "lombok", "code", CODE,
                    "message", "@" + m.group(1) + " needs " + k.library + ", which is not on the class path: 'log' has no type"));
        }
    }

    /** Replacements whose library is there. */
    static List<Finding.Fix> fixes(Engine engine, Source s, int at) {
        Span w = s.text.word(s.text.s.startsWith("@", at) ? at + 1 : at);
        Kind k = missing(engine, s, w);
        List<Finding.Fix> out = new ArrayList<>();
        if (k == null || s.text.s.startsWith("@lombok.", at)) return out;
        for (Kind o : KINDS) {
            String n = Sym.simple(o.annotation);
            if (o == k || !there(engine, s, o)) continue;
            List<Finding.Edit> edits = new ArrayList<>(List.of(new Finding.Edit(w.start(), w.end(), n)));
            boolean replaced = false;
            for (Imports.Import i : new Imports(s.text, s.groovy, s.pkg()).list) if (i.name().equals(k.annotation)) {
                int a = s.text.s.indexOf(k.annotation, i.start());
                if (a >= 0) { edits.add(new Finding.Edit(a, a + k.annotation.length(), o.annotation)); replaced = true; }
            }
            out.add(new Finding.Fix("Use @" + n + " instead (" + o.library + ")", edits, replaced ? List.of() : List.of(o.annotation)));
        }
        return out;
    }
}
