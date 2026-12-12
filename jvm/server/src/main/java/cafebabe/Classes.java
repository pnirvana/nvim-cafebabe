package cafebabe;

import cafebabe.Project.*;
import cafebabe.Sources.Source;
import cafebabe.Text.Loc;

import com.google.gson.*;

import java.nio.file.Path;
import java.util.*;

/** Finds types by name in the project, its dependencies and the JDK. */
final class Classes {
    private static final int LIMIT = 200;

    private record Hit(String type, String from, int rank) { }

    private final Engine engine;

    Classes(Engine e) { engine = e; }

    /** "ArrLi", "java.util.Arr" and "Map.Entry" all work. */
    JsonArray search(String query) {
        String q = query.trim().replace('$', '.').replace(" ", "");
        int dot = q.lastIndexOf('.');
        Items name = new Items(new Text(q.substring(dot + 1)), q.length() - dot - 1);
        String in = dot < 0 ? "" : q.substring(0, dot).toLowerCase(Locale.ROOT);
        Map<String, Hit> out = new HashMap<>();
        if (q.isEmpty()) return new JsonArray();
        for (Source s : engine.sources.all()) {
            if (s.scope == null || engine.library.contains(s.path)) continue;
            Decl.walk(engine.decls(s), d -> { if (d.isType()) add(out, d.owner, s.scope.module.toString(), name, in, 0); });
        }
        Set<Path> jars = new LinkedHashSet<>();
        for (Project.Module m : engine.project.modules) jars.addAll(m.test.jars());
        for (Path j : jars) {
            String from = j.getFileName().toString().replaceAll("\\.jar$", "");
            for (String c : engine.library.classes(j)) add(out, c, from, name, in, 1);
        }
        engine.checkCancelled.run();
        engine.library.jdk().forEach((c, module) -> add(out, c, module, name, in, 1));
        List<Hit> l = new ArrayList<>(out.values());
        l.sort(Comparator.comparingInt(Hit::rank).thenComparingInt(h -> Sym.simple(h.type).length()).thenComparing(Hit::type));
        return J.arr(l.subList(0, Math.min(LIMIT, l.size())), h -> {
            String shown = h.type.replace('$', '.');
            int p = h.type.lastIndexOf('.');
            return J.obj("class", h.type, "name", shown.substring(p + 1), "package", p < 0 ? "" : h.type.substring(0, p), "from", h.from);
        });
    }

    private static void add(Map<String, Hit> out, String type, String from, Items name, String in, int library) {
        String n = Sym.simple(type);
        if (!name.matches(n) || out.containsKey(type)) return;
        if (!in.isEmpty() && !type.substring(0, Math.max(0, type.length() - n.length() - 1)).replace('$', '.').toLowerCase(Locale.ROOT).contains(in)) return;
        String p = name.prefix;
        int close = n.equals(p) ? 0 : n.equalsIgnoreCase(p) ? 1 : n.startsWith(p) ? 2 : n.toLowerCase(Locale.ROOT).startsWith(p.toLowerCase(Locale.ROOT)) ? 3 : humps(n, p) ? 4 : 5;
        out.put(type, new Hit(type, from, close * 2 + library));
    }

    /** Whether each part of "ArrLi" starts a word of "ArrayList". */
    private static boolean humps(String n, String p) {
        StringBuilder sb = new StringBuilder();
        for (char c : p.toCharArray()) { if (Character.isUpperCase(c)) sb.append("[^A-Z]*?"); sb.append(java.util.regex.Pattern.quote("" + c)); }
        return java.util.regex.Pattern.compile("^" + sb.toString().replaceFirst("^\\[\\^A-Z]\\*\\?", "") + ".*").matcher(n).matches();
    }

    /** Where a type is declared; library files are extracted or decompiled for this. */
    Loc locate(Path near, String type) {
        List<Scope> scopes = new ArrayList<>();
        Project.Module m = near == null ? null : engine.project.moduleOf(near);
        if (m != null) scopes.add(m.test);
        for (Project.Module x : engine.project.modules) scopes.add(x.test);
        for (Scope s : scopes) {
            Engine.Found f = engine.find(s, Sym.type(type));
            if (f != null) return f.loc();
        }
        return null;
    }
}
