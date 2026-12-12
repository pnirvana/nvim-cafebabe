package cafebabe.spring;

import cafebabe.*;

import com.google.gson.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.*;

/** Descriptions of configuration properties, from libraries and from the project's own classes. */
public final class Metadata {
    /** symbol: the field or class behind the property; replacement: for deprecated ones, "" when there is none. */
    public record Prop(String name, String type, String description, String value, String replacement, Sym symbol) {
        public boolean deprecated() { return replacement != null; }
        /** Has keys of its own below it. */
        public boolean open() { return type != null && (type.matches("(java\\.util\\.)?(Map|List|Set|Collection|Properties)\\b.*") || type.endsWith("[]")); }
    }
    public record Hint(String value, String description) { }

    /** Properties by relaxed name. */
    public final Map<String, Prop> props = new TreeMap<>();
    public final Map<String, List<Hint>> hints = new HashMap<>();
    /** Relaxed prefixes that only this project or its libraries define keys under. */
    public final Set<String> roots = new TreeSet<>();

    /** Nested objects in the project's own classes, and which properties are its own. */
    public final Map<String, Sym> groups = new TreeMap<>();
    public final Set<String> own = new HashSet<>();

    private static final Map<Path, Metadata> JARS = new ConcurrentHashMap<>();

    public static Metadata jar(Path jar) {
        return JARS.computeIfAbsent(jar, j -> {
            Metadata m = new Metadata();
            if (!Files.isRegularFile(j)) return m;
            try (ZipFile z = new ZipFile(j.toFile())) {
                for (String n : new String[] {"META-INF/spring-configuration-metadata.json", "META-INF/additional-spring-configuration-metadata.json"}) {
                    ZipEntry e = z.getEntry(n);
                    if (e != null) m.read(new String(z.getInputStream(e).readAllBytes(), StandardCharsets.UTF_8));
                }
            } catch (IOException | RuntimeException e) {
                Log.info("no configuration metadata from " + j + ": " + e);
            }
            return m;
        });
    }

    public void read(String json) {
        JsonObject o = JsonParser.parseString(json).getAsJsonObject();
        for (JsonObject p : J.objs(o, "properties")) {
            String name = J.str(p, "name"), src = J.str(p, "sourceType");
            JsonObject d = J.sub(p, "deprecation");
            boolean dep = p.has("deprecation") || J.bool(p, "deprecated", false);
            Sym y = src == null ? null : Sym.field(src, camel(name.substring(name.lastIndexOf('.') + 1)));
            add(new Prop(name, J.str(p, "type"), J.str(p, "description"), value(p.get("defaultValue")), dep ? J.str(d, "replacement", "") : null, y));
        }
        for (JsonObject h : J.objs(o, "hints")) {
            List<Hint> l = new ArrayList<>();
            for (JsonObject v : J.objs(h, "values")) l.add(new Hint(value(v.get("value")), J.str(v, "description")));
            for (JsonObject v : J.objs(h, "providers")) if ("spring-profile-name".equals(J.str(v, "name"))) l.add(new Hint("\0profiles", null));
            if (!l.isEmpty()) hints.put(Config.canon(J.str(h, "name")), l);
        }
    }

    private static <T> T or(T a, T b) { return a != null ? a : b; }

    /** Additional metadata files often repeat a property just to add one detail. */
    public void add(Prop p) {
        props.merge(Config.canon(p.name), p, (a, b) -> new Prop(a.name, or(b.type, a.type), or(b.description, a.description), or(b.value, a.value), or(b.replacement, a.replacement), or(b.symbol, a.symbol)));
        int i = p.name.indexOf('.');
        if (i > 0) roots.add(Config.canon(p.name.substring(0, i)));
    }

    public void add(Metadata m) { m.props.values().forEach(this::add); hints.putAll(m.hints); roots.addAll(m.roots); }

    private static String value(JsonElement e) {
        if (e == null || e.isJsonNull()) return null;
        return e.isJsonPrimitive() ? e.getAsString() : e.toString();
    }

    static String camel(String kebab) {
        StringBuilder sb = new StringBuilder();
        for (String p : kebab.split("-")) sb.append(sb.isEmpty() ? p : Sym.capitalize(p));
        return sb.toString();
    }

    /** The property itself, or the map, list or similar that contains the key; null when unknown. */
    public Prop find(String key) {
        String c = Config.canon(key);
        Prop p = props.get(c);
        for (int i = c.lastIndexOf('.'); p == null && i > 0; i = c.lastIndexOf('.', i - 1)) {
            Prop q = props.get(c.substring(0, i));
            if (q != null) return q.open() ? q : null;
        }
        return p;
    }

    public List<Hint> hints(String key) {
        String c = Config.canon(key);
        if (c.matches("spring\\.(profiles\\.(active|include|default)|config\\.activate\\.onprofile)")) return List.of(new Hint("\0profiles", null));
        if (hints.containsKey(c)) return hints.get(c);
        Prop p = find(key);
        return p == null || Config.canon(p.name).equals(c) ? List.of() : hints.getOrDefault(Config.canon(p.name) + ".values", List.of());
    }
}
