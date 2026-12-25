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
    /** Packages nobody means to open unless they ask for them by name. */
    private static final java.util.regex.Pattern INTERNAL = java.util.regex.Pattern.compile(
            "^(sun|jdk\\.internal|com\\.sun)\\.|\\.(internal|impl|shaded|shadow|repackaged|vendor|thirdparty)\\.");

    /**
     * One match. Sorted by: demoted internals last; then exact names, project classes, library classes; then how well the
     * name matches; then, among equals, nearness to the current file, use in the project, shorter names, top-level before
     * nested, the core JDK packages and the shorter full name. jar is null for the JDK and the project.
     */
    private record Hit(String type, String from, int quality, boolean project, int near, Path jar) {
        int group() { return quality <= 1 ? 0 : project ? 1 : 2; }
        boolean nested() { return type.indexOf('$', type.lastIndexOf('.') + 1) > 0; }
        String pkg() { return type.substring(0, Math.max(0, type.lastIndexOf('.'))); }
        int core() { return pkg().equals("java.lang") ? 0 : pkg().equals("java.util") ? 1 : pkg().startsWith("java.") ? 2 : 3; }
        boolean internal(Set<String> hidden) { return !project && (INTERNAL.matcher(type).find() || hidden.contains(type)); }
    }

    private final Engine engine;

    Classes(Engine e) { engine = e; }

    /**
     * "ArrLi", "java.util.Arr" and "Map.Entry" all work. Without all, only project classes are searched, unless none
     * matches. Each result says whether it is in the project and whether it was demoted.
     */
    JsonArray search(String query, Path near, boolean all) {
        String q = query.trim().replace('$', '.').replace(" ", "");
        if (q.isEmpty()) return new JsonArray();
        int dot = q.lastIndexOf('.');
        String name = q.substring(dot + 1), in = dot < 0 ? "" : q.substring(0, dot).toLowerCase(Locale.ROOT);
        Project.Module here = near == null ? null : engine.project.moduleOf(near);
        Map<String, Hit> out = new HashMap<>();
        for (Source s : engine.sources.all()) {
            if (s.scope == null || engine.library.contains(s.path)) continue;
            int n = (s.scope.module == here ? 0 : 1) + (s.scope.test ? 2 : 0);
            Decl.walk(engine.decls(s), d -> { if (d.isType()) add(out, d.owner, s.scope.module.toString(), name, in, true, n, null); });
        }
        boolean libraries = all || out.isEmpty();
        if (libraries) {
            Set<Path> jars = new LinkedHashSet<>();
            for (Project.Module m : engine.project.modules) jars.addAll(m.test.jars());
            for (Path j : jars) {
                String from = j.getFileName().toString().replaceAll("\\.jar$", "");
                for (String c : engine.library.classes(j)) add(out, c, from, name, in, false, LIBRARY, j);
            }
            engine.checkCancelled.run();
            engine.library.jdk().forEach((c, module) -> add(out, c, module, name, in, false, LIBRARY, null));
        }
        // Asked for by full name or by package: nothing is demoted.
        boolean explicit = !in.isEmpty();
        Set<String> hidden = new HashSet<>();
        if (libraries && !explicit) {
            Map<Path, List<String>> byJar = new HashMap<>();
            Map<String, String> jdk = new HashMap<>();
            for (Hit h : out.values()) {
                if (h.project || h.quality <= 1) continue;
                if (h.jar != null) byJar.computeIfAbsent(h.jar, k -> new ArrayList<>()).add(h.type);
                else jdk.put(h.type, h.from);
            }
            byJar.forEach((j, names) -> hidden.addAll(engine.library.hidden(j, names)));
            hidden.addAll(engine.library.hiddenJdk(jdk));
        }
        Map<String, Boolean> demoted = new HashMap<>();
        for (Hit h : out.values()) demoted.put(h.type, !explicit && h.quality > 1 && h.internal(hidden));
        Map<String, Integer> used = usage();
        List<Hit> l = new ArrayList<>(out.values());
        l.sort(Comparator.<Hit>comparingInt(h -> demoted.get(h.type) ? 1 : 0).thenComparingInt(Hit::group).thenComparingInt(Hit::quality)
                .thenComparingInt(Hit::near).thenComparingInt(h -> -used.getOrDefault(h.type.replace('$', '.'), 0)).thenComparingInt(h -> simpleName(h.type).length())
                .thenComparing(Hit::nested).thenComparingInt(Hit::core).thenComparingInt(h -> h.type.length()).thenComparing(Hit::type));
        return J.arr(l.subList(0, Math.min(LIMIT, l.size())), h -> {
            String shown = h.type.replace('$', '.');
            int p = h.type.lastIndexOf('.');
            return J.obj("class", h.type, "name", shown.substring(p + 1), "package", p < 0 ? "" : h.type.substring(0, p), "from", h.from,
                    "project", h.project, "internal", demoted.get(h.type));
        });
    }

    /** Nearness of library classes: after every project class. */
    private static final int LIBRARY = 4;

    private static String simpleName(String type) {
        String n = Sym.simple(type).replace('$', '.');
        return n.substring(n.lastIndexOf('.') + 1);
    }

    private static final java.util.regex.Pattern IMPORT = java.util.regex.Pattern.compile("(?m)^\\s*import\\s+(?:static\\s+)?([\\w.$]+?)(\\.\\*)?\\s*;?\\s*$");
    private static final java.util.regex.Pattern WORD = java.util.regex.Pattern.compile("\\b[A-Z][\\w$]*");
    private static final List<String> GROOVY_DEFAULTS = List.of("java.util", "java.io", "java.net", "groovy.lang", "groovy.util", "java.math");
    /** Per project file, the qualified names it may refer to: its imports, and each capitalised word in each package it sees whole. */
    private static final Map<Source, Long> refStamps = new WeakHashMap<>();
    private static final Map<Source, Set<String>> refs = new WeakHashMap<>();
    private static Map<String, Integer> usage = Map.of();
    private static long usageStamp = -1;
    private static Sources usageOf;

    private static Set<String> refs(Source s) {
        if (Objects.equals(refStamps.get(s), s.stamp)) return refs.get(s);
        Set<String> imports = new HashSet<>(), packages = new HashSet<>(List.of("java.lang")), words = new HashSet<>();
        if (!s.pkg().isEmpty()) packages.add(s.pkg());
        if (s.groovy) packages.addAll(GROOVY_DEFAULTS);
        for (var m = IMPORT.matcher(s.text.s); m.find(); ) (m.group(2) != null ? packages : imports).add(m.group(1));
        for (var m = WORD.matcher(s.text.s); m.find(); ) words.add(m.group());
        Set<String> out = new HashSet<>(imports);
        for (String p : packages) for (String w : words) out.add(p + "." + w);
        refs.put(s, out);
        refStamps.put(s, s.stamp);
        return out;
    }

    /** In how many project files each qualified name (nested ones with dots) may be used; rebuilt when sources change. */
    private Map<String, Integer> usage() {
        if (usageOf == engine.sources && usageStamp == engine.sources.stamp) return usage;
        Map<String, Integer> out = new HashMap<>();
        for (Source s : engine.sources.all()) {
            if (s.scope == null || engine.library.contains(s.path)) continue;
            for (String r : refs(s)) out.merge(r, 1, Integer::sum);
        }
        usage = out;
        usageStamp = engine.sources.stamp;
        usageOf = engine.sources;
        return out;
    }

    private static void add(Map<String, Hit> out, String type, String from, String query, String in, boolean project, int near, Path jar) {
        if (out.containsKey(type)) return;
        String n = Sym.simple(type).replace('$', '.');
        n = n.substring(n.lastIndexOf('.') + 1);
        int quality = quality(n, query, project);
        if (quality < 0) return;
        if (!in.isEmpty() && !type.substring(0, Math.max(0, type.length() - n.length() - 1)).replace('$', '.').toLowerCase(Locale.ROOT).contains(in)) return;
        out.put(type, new Hit(type, from, quality, project, near, jar));
    }

    /**
     * How well a simple name matches, lower is better, -1 for no match: exact, exact ignoring case, prefix, prefix ignoring
     * case, start of a camel-case word ("controller" in OrderController) or camel humps ("OrdCon"), anywhere in the name, and,
     * for project classes only, the letters in order.
     */
    static int quality(String n, String p, boolean loose) {
        if (p.isEmpty()) return 0;
        String ln = n.toLowerCase(Locale.ROOT), lp = p.toLowerCase(Locale.ROOT);
        // Case only counts when the query has capitals: "string" means String as much as anything named string.
        boolean cased = !p.equals(lp);
        if (cased && n.equals(p)) return 0;
        if (ln.equals(lp)) return 1;
        if (cased && n.startsWith(p)) return 2;
        if (ln.startsWith(lp)) return 3;
        for (int i = ln.indexOf(lp); i >= 0; i = ln.indexOf(lp, i + 1)) if (wordStart(n, i)) return 4;
        if (humps(n, p)) return 4;
        if (ln.contains(lp) && p.length() > 2) return 5;
        if (!loose || Character.toLowerCase(n.charAt(0)) != lp.charAt(0)) return -1;
        int i = 0;
        for (int k = 0; k < ln.length() && i < lp.length(); k++) if (ln.charAt(k) == lp.charAt(i)) i++;
        return i == lp.length() ? 6 : -1;
    }

    /** Whether a camel-case, digit or underscore boundary is at i. */
    private static boolean wordStart(String n, int i) {
        if (i == 0) return true;
        char c = n.charAt(i), b = n.charAt(i - 1);
        return Character.isUpperCase(c) && !Character.isUpperCase(b) || b == '_' || Character.isDigit(c) != Character.isDigit(b)
                || Character.isUpperCase(c) && i + 1 < n.length() && Character.isLowerCase(n.charAt(i + 1));
    }

    /** Whether each capitalised part of "ArrLi" (or "arrLi") starts a word of "ArrayList", in order. */
    static boolean humps(String n, String p) {
        List<String> parts = new ArrayList<>();
        int s = 0;
        for (int i = 1; i <= p.length(); i++) if (i == p.length() || Character.isUpperCase(p.charAt(i))) { parts.add(p.substring(s, i)); s = i; }
        if (parts.size() < 2) return false;
        int at = 0;
        for (int k = 0; k < parts.size(); k++) {
            String part = parts.get(k).toLowerCase(Locale.ROOT);
            int found = -1;
            for (int i = n.toLowerCase(Locale.ROOT).indexOf(part, at); i >= 0; i = n.toLowerCase(Locale.ROOT).indexOf(part, i + 1))
                if ((k == 0 ? i == 0 : wordStart(n, i))) { found = i; break; }
            if (found < 0) return false;
            at = found + part.length();
        }
        return true;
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
