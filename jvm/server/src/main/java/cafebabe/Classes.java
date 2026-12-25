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
     * name matches; then, among equals, how often it was picked before, how recently its file was open, nearness to the
     * current file, shorter names, for libraries use in the project, top-level before nested, the core JDK packages and the
     * shorter full name. jar is null for the JDK and the project.
     */
    private record Hit(String type, String from, int quality, boolean project, int near, Path jar) {
        int tier() { return quality / 100; }
        int group() { return tier() <= 1 ? 0 : project ? 1 : 2; }
        boolean nested() { return type.indexOf('$', type.lastIndexOf('.') + 1) > 0; }
        String pkg() { return type.substring(0, Math.max(0, type.lastIndexOf('.'))); }
        int core() { return pkg().equals("java.lang") ? 0 : pkg().equals("java.util") ? 1 : pkg().startsWith("java.") ? 2 : 3; }
        boolean internal(Set<String> hidden) { return !project && (INTERNAL.matcher(type).find() || hidden.contains(type)); }
    }

    private final Engine engine;

    Classes(Engine e) { engine = e; }

    /**
     * "ArrLi", "ordha", "java.util.Arr" and "Map.Entry" all work. Without all, only project classes are searched, unless none
     * matches. picked counts earlier choices per class; opened lists recently open files, latest first. Each result says
     * whether it is in the project and whether it was demoted.
     */
    JsonArray search(String query, Path near, boolean all, Map<String, Integer> picked, List<Path> opened) {
        Map<String, Integer> recent = new HashMap<>();
        for (int k = 0; k < opened.size(); k++) {
            Source s = engine.sources.get(opened.get(k));
            int i = k;
            if (s != null) Decl.walk(engine.decls(s), d -> { if (d.isType()) recent.putIfAbsent(d.owner, i); });
        }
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
                if (h.project || h.tier() <= 1) continue;
                if (h.jar != null) byJar.computeIfAbsent(h.jar, k -> new ArrayList<>()).add(h.type);
                else jdk.put(h.type, h.from);
            }
            byJar.forEach((j, names) -> hidden.addAll(engine.library.hidden(j, names)));
            hidden.addAll(engine.library.hiddenJdk(jdk));
        }
        Map<String, Boolean> demoted = new HashMap<>();
        for (Hit h : out.values()) demoted.put(h.type, !explicit && h.tier() > 1 && h.internal(hidden));
        Map<String, Integer> used = usage();
        List<Hit> l = new ArrayList<>(out.values());
        l.sort(Comparator.<Hit>comparingInt(h -> demoted.get(h.type) ? 1 : 0).thenComparingInt(Hit::group).thenComparingInt(Hit::quality)
                .thenComparingInt(h -> -picked.getOrDefault(h.type, 0)).thenComparingInt(h -> recent.getOrDefault(h.type, Integer.MAX_VALUE))
                .thenComparingInt(Hit::near).thenComparingInt(h -> simpleName(h.type).length())
                .thenComparingInt(h -> h.project ? 0 : -used.getOrDefault(h.type.replace('$', '.'), 0)).thenComparing(Hit::nested).thenComparingInt(Hit::core).thenComparingInt(h -> h.type.length()).thenComparing(Hit::type));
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
        int quality = quality(n, query);
        if (quality < 0) return;
        if (!in.isEmpty() && !type.substring(0, Math.max(0, type.length() - n.length() - 1)).replace('$', '.').toLowerCase(Locale.ROOT).contains(in)) return;
        out.put(type, new Hit(type, from, quality, project, near, jar));
    }

    /**
     * How well a simple name matches, lower is better, -1 for no match. The hundreds say how: 0 exact, 1 exact ignoring case,
     * 2 prefix, 3 prefix ignoring case, 4 pieces that each start a word, the first at the start ("ordha" in
     * OrderCommandHandlers, "ResTemp" in RestTemplate), 5 the same from a later word ("controller" in OrderController),
     * 6 anywhere in the name. The rest counts the pieces: fewer is better. As in IntelliJ, letters scattered inside words
     * do not match. Case only counts when the query has capitals.
     */
    static int quality(String n, String p) {
        if (p.isEmpty()) return 0;
        String ln = n.toLowerCase(Locale.ROOT), lp = p.toLowerCase(Locale.ROOT);
        boolean cased = !p.equals(lp);
        if (cased && n.equals(p)) return 1;
        if (ln.equals(lp)) return 101;
        if (cased && n.startsWith(p)) return 201;
        if (ln.startsWith(lp)) return 301;
        int[][] memo = new int[p.length() + 1][n.length() + 1];
        int f = pieces(n, p, 0, 0, memo);
        if (f < NONE) return 400 + Math.min(f, 99);
        int best = NONE;
        for (int j = 1; j < n.length(); j++) if (wordStart(n, j)) best = Math.min(best, pieces(n, p, 0, j, memo));
        if (best < NONE) return 500 + Math.min(best, 99);
        return ln.contains(lp) && p.length() > 2 ? 601 : -1;
    }

    private static final int NONE = 1 << 20;

    /** Fewest pieces matching p from pi on, the first starting at word start ni; a capital in p always starts a piece. */
    private static int pieces(String n, String p, int pi, int ni, int[][] memo) {
        if (pi == p.length()) return 0;
        if (memo[pi][ni] != 0) return memo[pi][ni] - 1;
        int k = 0;
        while (pi + k < p.length() && ni + k < n.length() && Character.toLowerCase(p.charAt(pi + k)) == Character.toLowerCase(n.charAt(ni + k))
                && (k == 0 || !Character.isUpperCase(p.charAt(pi + k)))) k++;
        int best = NONE;
        for (int len = k; len >= 1 && best > 1; len--) {
            if (pi + len == p.length()) { best = 1; break; }
            for (int j = ni + len; j < n.length(); j++) {
                if (!wordStart(n, j)) continue;
                int r = pieces(n, p, pi + len, j, memo);
                if (r < NONE) best = Math.min(best, 1 + r);
            }
        }
        memo[pi][ni] = best + 1;
        return best;
    }

    /** Whether a camel-case, digit or underscore boundary is at i. */
    private static boolean wordStart(String n, int i) {
        if (i == 0) return true;
        char c = n.charAt(i), b = n.charAt(i - 1);
        return Character.isUpperCase(c) && !Character.isUpperCase(b) || b == '_' || Character.isDigit(c) != Character.isDigit(b)
                || Character.isUpperCase(c) && i + 1 < n.length() && Character.isLowerCase(n.charAt(i + 1));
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
