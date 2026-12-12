package cafebabe.spring;

import cafebabe.*;
import cafebabe.Lexer.Token;
import cafebabe.Project.Module;
import cafebabe.Project.Scope;
import cafebabe.Sources.Source;
import cafebabe.Text.*;
import cafebabe.spring.Config.Entry;
import cafebabe.spring.Metadata.*;

import com.google.gson.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.Function;
import java.util.regex.*;
import java.util.stream.Stream;

import javax.lang.model.element.*;

/** Configuration properties: editing support for application.yml/.properties and for placeholders in code. */
public final class Settings {
    private final Engine engine;
    private final Names names;
    /** Text of a configuration file open in the editor, or null. */
    private final Function<Path, Text> open;

    Settings(Engine e, Names n, Function<Path, Text> open) {
        engine = e;
        names = n;
        this.open = open;
    }

    // ---- files

    private record Cached(Object key, Config config) { }
    private final Map<Path, Cached> configs = new HashMap<>();

    private Config config(Path p) {
        Text t = open.apply(p);
        Object key = t != null ? t : Long.valueOf(p.toFile().lastModified());
        Cached c = configs.get(p);
        if (c != null && (c.key == key || c.key.equals(key))) return c.config;
        try {
            Config n = new Config(p, t != null ? t : new Text(Files.readString(p)));
            configs.put(p, new Cached(key, n));
            return n;
        } catch (IOException e) {
            return null;
        }
    }

    private static List<Path> resources(Scope s) {
        List<Path> out = new ArrayList<>();
        for (JsonObject r : J.objs(s.module.json, s.test ? "testResources" : "resources")) out.add(Path.of(J.str(r, "dir")));
        if (out.isEmpty()) out.add(s.module.dir.resolve(s.test ? "src/test/resources" : "src/main/resources"));
        if (!s.test) out.add(s.module.dir);
        return out;
    }

    /** Configuration files that apply to code in the scope. */
    List<Config> files(Scope scope) {
        List<Config> out = new ArrayList<>();
        Set<Path> seen = new HashSet<>();
        for (Scope s : scope.visible()) for (Path r : resources(s)) for (Path d : List.of(r, r.resolve("config"))) {
            if (!Files.isDirectory(d)) continue;
            try (Stream<Path> l = Files.list(d)) {
                l.filter(Config::is).sorted().forEach(p -> { Config c = seen.add(p) ? config(p) : null; if (c != null) out.add(c); });
            } catch (IOException ignored) { }
        }
        return out;
    }

    Scope scope(Path p) {
        Module m = engine.project.moduleOf(p);
        if (m == null) m = engine.project.modules.get(0);
        return m.scope(resources(m.test).stream().anyMatch(p::startsWith));
    }

    // ---- what exists

    private final Map<Module, Metadata> libraries = new WeakHashMap<>();
    private final Map<Module, Metadata> merged = new WeakHashMap<>();
    private long stamp;

    Metadata metadata(Scope scope) {
        if (stamp != engine.sources.stamp) { merged.clear(); stamp = engine.sources.stamp; }
        return merged.computeIfAbsent(scope.module, m -> {
            Metadata out = new Metadata();
            out.add(libraries.computeIfAbsent(m, k -> {
                Metadata l = new Metadata();
                for (Path p : k.test.runtime()) if (p.toString().endsWith(".jar")) l.add(Metadata.jar(p));
                return l;
            }));
            for (Source s : engine.sources.visible(m.test)) {
                if (!s.text.s.contains("ConfigurationProperties") || engine.library.contains(s.path)) continue;
                Decl.walk(engine.decls(s), d -> {
                    Anno a = Names.annotation(s, d, "ConfigurationProperties");
                    if (a == null) return;
                    String prefix = names.string(s, d.owner, a.args().getOrDefault("prefix", a.args().get("value")));
                    if (prefix == null) prefix = "";
                    String type = d.isType() ? d.owner : d.isMethod() ? names.project(s, d.owner, returned(d)) : null;
                    if (type != null) collect(out, type, prefix, 0);
                });
            }
            for (Path r : resources(m.main)) {
                Path f = r.resolve("META-INF/additional-spring-configuration-metadata.json");
                if (Files.exists(f)) try { out.read(Files.readString(f)); } catch (IOException | RuntimeException e) { Log.info("ignoring " + f + ": " + e); }
            }
            return out;
        });
    }

    static String returned(Decl m) { int i = m.detail.lastIndexOf("): "); return i < 0 ? "" : m.detail.substring(i + 3); }

    private static final Pattern PARAM = Pattern.compile("@param\\s+(\\w+)\\s+([^@]*)");

    private void collect(Metadata out, String type, String prefix, int depth) {
        Source s = engine.sources.type(null, type);
        Decl c = s == null ? null : Decl.type(engine.decls(s), type);
        if (c == null || depth > 6) return;
        Map<String, String> params = new HashMap<>();
        if (c.doc != null) { Matcher m = PARAM.matcher(c.doc); while (m.find()) params.put(m.group(1), m.group(2).replaceAll("\\s+", " ").trim()); }
        for (Decl f : c.children) {
            if (!f.isVariable() || f.isStatic || f.kind == Decl.Kind.CONSTANT) continue;
            String name = (prefix.isEmpty() ? "" : prefix + ".") + Config.kebab(f.name), t = names.project(s, type, f.detail);
            boolean many = f.detail.contains("[]") || f.detail.contains("<");
            Decl td = t == null || many ? null : names.decl(t);
            if (td != null && td.kind != Decl.Kind.ENUM) {
                out.groups.put(Config.canon(name), f.sym());
                if (!t.equals(type)) collect(out, t, name, depth + 1);
                continue;
            }
            List<Token> init = Names.initializer(s, f);
            String value = init.isEmpty() ? null : s.text.s.substring(init.get(0).start(), init.get(init.size() - 1).end());
            if (value != null && value.startsWith("\"")) value = value.substring(1, value.length() - 1);
            String doc = f.doc != null ? Docs.markdown(f.doc) : params.get(f.name);
            out.add(new Prop(name, t != null && !many ? t : imported(s, f.detail), doc, value, f.annotations.contains("Deprecated") || f.annotations.contains("DeprecatedConfigurationProperty") ? "" : null, f.sym()));
            out.own.add(Config.canon(name));
        }
        for (String up : c.supers) { String t = names.project(s, type, up); if (t != null) collect(out, t, prefix, depth + 1); }
    }

    private static String imported(Source s, String type) {
        String r = Names.raw(type);
        for (Imports.Import i : new Imports(s.text, s.groovy, s.pkg()).list) if (i.simple().equals(r)) return i.name() + type.substring(Math.min(type.length(), r.length()));
        return type;
    }

    private List<String> constants(Scope scope, String type) {
        if (type == null || !type.matches("[\\w.$]+")) return List.of();
        TypeElement e = type.contains(".") || names.decl(type) != null ? engine.java.world(scope).elements.getTypeElement(type.replace('$', '.')) : null;
        if (e == null || e.getKind() != ElementKind.ENUM) return List.of();
        List<String> out = new ArrayList<>();
        for (Element x : e.getEnclosedElements()) if (x.getKind() == ElementKind.ENUM_CONSTANT) out.add(x.getSimpleName().toString());
        return out;
    }

    // ---- placeholders

    record Placeholder(String key, Span span) { }

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^${}:\"'\\s]*)");

    /** The ${key} around an offset. */
    static Placeholder placeholder(Text t, int offset) {
        int l = t.line(offset), b = t.lineStart(l);
        Matcher m = PLACEHOLDER.matcher(t.lineText(l));
        while (m.find()) if (b + m.start(1) <= offset && offset <= b + m.end(1)) return new Placeholder(m.group(1), new Span(b + m.start(1), b + m.end(1)));
        return null;
    }

    List<Loc> definition(Scope scope, String key) {
        List<Loc> out = new ArrayList<>();
        String c = Config.canon(key);
        for (Config f : files(scope)) for (Entry e : f.entries) if (!e.group() && Config.canon(e.key()).equals(c)) out.add(new Loc(f.path, f.text, e.span()));
        if (out.isEmpty()) out.addAll(declaration(scope, key));
        return out;
    }

    private List<Loc> declaration(Scope scope, String key) {
        Metadata m = metadata(scope);
        Prop p = m.find(key);
        Sym y = p != null ? p.symbol() : m.groups.get(Config.canon(key));
        Engine.Found f = y == null ? null : engine.find(scope, y);
        return f == null ? List.of() : List.of(f.loc());
    }

    String describe(Scope scope, String key) {
        StringBuilder sb = new StringBuilder();
        Prop p = metadata(scope).find(key);
        if (p != null) {
            sb.append("**").append(p.name()).append("**");
            if (p.type() != null) sb.append("  \n`").append(p.type().replaceAll("[\\w]+[.$](?=\\w)", "")).append("`");
            if (p.value() != null) sb.append(" = `").append(p.value()).append("`");
            if (p.deprecated()) sb.append("\n\n**Deprecated.**").append(p.replacement().isEmpty() ? "" : " Use `" + p.replacement() + "`.");
            if (p.description() != null && !p.description().isBlank()) sb.append("\n\n").append(p.description());
        }
        String c = Config.canon(key);
        StringBuilder values = new StringBuilder();
        for (Config f : files(scope)) for (Entry e : f.entries) if (!e.group() && Config.canon(e.key()).equals(c))
            values.append("\n- `").append(secret(e.key()) ? "…" : e.value()).append("` in ").append(f.path.getFileName()).append(f.profile(e) == null ? "" : " (" + f.profile(e) + ")");
        if (!values.isEmpty()) sb.append(sb.isEmpty() ? "**" + key + "**\n" : "\n\nSet to\n").append(values);
        return sb.toString();
    }

    private static boolean secret(String key) { return key.toLowerCase(Locale.ROOT).matches(".*(password|secret|token|credential|api-?key).*"); }

    /** Keys usable in a placeholder. */
    JsonArray placeholders(Scope scope, Text t, Placeholder p, int offset) {
        Map<String, String> keys = new TreeMap<>();
        for (Config f : files(scope)) for (Entry e : f.entries) if (!e.group() && !e.key().contains("[")) keys.putIfAbsent(e.key(), secret(e.key()) ? "" : e.value());
        Metadata m = metadata(scope);
        Set<String> have = new HashSet<>();
        for (String k : keys.keySet()) have.add(Config.canon(k));
        m.props.forEach((k, v) -> { if (!have.contains(k)) keys.put(v.name(), v.value() == null ? "" : v.value()); });
        boolean closed = p.span.end() < t.s.length() && "}:".indexOf(t.s.charAt(p.span.end())) >= 0;
        String typed = t.s.substring(p.span.start(), offset);
        JsonArray out = new JsonArray();
        keys.forEach((k, v) -> {
            int r = rank(k, typed);
            if (r >= 0) out.add(item(t, k, Items.PROPERTY, v, p.span.start(), p.span.end(), k + (closed ? "" : "}"), (have.contains(Config.canon(k)) ? r : r + 4), m.find(k)));
        });
        return best(out);
    }

    private static JsonArray best(JsonArray items) {
        List<JsonObject> l = new ArrayList<>();
        for (JsonElement e : items) l.add(e.getAsJsonObject());
        l.sort(Comparator.comparing(o -> J.str(o, "sortText")));
        return J.arr(l.size() > 300 ? l.subList(0, 300) : l);
    }

    private static JsonObject item(Text t, String label, int kind, String detail, int from, int to, String insert, int rank, Prop p) {
        JsonObject o = J.obj("label", label, "kind", kind, "labelDetails", J.obj("description", detail), "filterText", label, "sortText", "%d%s".formatted(rank, label), "textEdit", t.edit(from, to, insert));
        if (p != null && p.description() != null) o.add("documentation", J.obj("kind", "markdown", "value", p.description()));
        if (p != null && p.deprecated()) o.add("tags", J.arr(List.of(1)));
        return o;
    }

    /** How well a key matches what was typed; negative when not at all. */
    private static int rank(String key, String typed) {
        String k = Config.canon(key), t = Config.canon(typed);
        if (k.startsWith(t)) return 0;
        if (k.contains("." + t)) return 1;
        if (k.contains(t)) return 2;
        // "s.d.url" for "spring.datasource.url"
        String[] a = k.split("\\."), b = t.split("\\.");
        int i = 0;
        for (String x : a) if (i < b.length && x.startsWith(b[i])) i++;
        return b.length > 1 && i == b.length ? 3 : -1;
    }

    // ---- editing configuration files

    public final class File {
        private final Config c;
        private final Scope scope;

        File(Path p, Text t) {
            c = new Config(p, t);
            scope = Settings.this.scope(p);
        }

        private Metadata meta() { return metadata(scope); }

        public JsonArray definition(int o) {
            Placeholder p = placeholder(c.text, o);
            Entry e = c.at(o);
            return p != null ? J.arr(Settings.this.definition(scope, p.key), Loc::json) : e == null ? new JsonArray() : J.arr(declaration(scope, e.key()), Loc::json);
        }

        public JsonObject hover(int o) {
            Placeholder p = placeholder(c.text, o);
            Entry e = c.at(o);
            String s = p != null ? describe(scope, p.key) : e == null ? "" : describe(scope, e.key());
            return s.isEmpty() ? null : J.obj("contents", J.obj("kind", "markdown", "value", s), "range", c.text.range(p != null ? p.span : e.span()));
        }

        /** Other places that use or set the key. */
        public JsonArray references(int o) {
            Placeholder p = placeholder(c.text, o);
            Entry e = c.at(o);
            return p == null && e == null ? new JsonArray() : J.arr(uses(p != null ? p.key : e.key()), u -> new Loc(u.path, u.text, u.span).json());
        }

        public JsonArray symbols() {
            JsonArray out = new JsonArray();
            for (Entry e : c.entries) if (!e.group() && e.span().end() > e.span().start()) out.add(J.obj("name", e.key(), "detail", secret(e.key()) ? "" : e.value(), "kind", 7, "range", c.text.range(e.span().start(), e.valueSpan().end()), "selectionRange", c.text.range(e.span())));
            return out;
        }

        public JsonObject complete(int o) {
            Placeholder p = placeholder(c.text, o);
            if (p != null) return J.obj("isIncomplete", true, "items", placeholders(scope, c.text, p, o));
            int l = c.text.line(o), b = c.text.lineStart(l);
            String before = c.text.s.substring(b, o), line = c.text.lineText(l);
            if (before.trim().startsWith("#")) return null;
            Matcher v = Pattern.compile(c.yaml ? "^(\\s*(?:- +)*)([^\\s:#][^:#]*?):[ \\t]+(.*)$" : "^(\\s*)([^=:\\s]+)\\s*[=:]\\s*(.*)$").matcher(before);
            JsonArray out = new JsonArray();
            if (v.matches()) {
                String parent = c.yaml ? c.parent(l, v.group(1).length()) : "";
                values((parent.isEmpty() ? "" : parent + ".") + v.group(2).replaceAll("[\"']", ""), v.group(3), o, out);
                return J.obj("isIncomplete", false, "items", out);
            }
            Matcher k = Pattern.compile("^(\\s*)((?:- +)*)(\\S*)$").matcher(before);
            if (!k.matches()) return null;
            if (c.yaml && !k.group(2).isEmpty() || c.yaml && before.trim().equals("-")) {
                // A list item: values of the list, or keys of its elements.
                String parent = c.parent(l, k.group(1).length() + 1);
                values(parent.replaceAll("\\[\\d+]$", ""), k.group(3), o, out);
                return J.obj("isIncomplete", false, "items", out);
            }
            String typed = k.group(3), parent = c.yaml ? c.parent(l, k.group(1).length()) : "", indent = k.group(1);
            int end = o;
            while (end < c.text.lineEnd(l) && "=: \t".indexOf(c.text.s.charAt(end)) < 0) end++;
            boolean hasValue = line.substring(end - b).matches("\\s*[=:].*");
            int doc = c.doc(l);
            Set<String> used = new HashSet<>();
            for (Entry e : c.entries) if (e.doc() == doc && c.text.line(e.span().start()) != l) used.add(Config.canon(e.key()));
            String under = parent.isEmpty() ? "" : Config.canon(parent) + ".";
            Metadata m = meta();
            for (var x : m.props.entrySet()) {
                Prop q = x.getValue();
                if (!x.getKey().startsWith(under) || used.contains(x.getKey()) || q.deprecated() && typed.length() < 3) continue;
                int skip = under.isEmpty() ? 0 : (int) parent.replaceAll("\\[\\d*]", "").chars().filter(ch -> ch == '.').count() + 1;
                String rest = String.join(".", Arrays.asList(q.name().split("\\.")).subList(skip, q.name().split("\\.").length));
                int r = rank(rest, typed);
                if (r < 0) continue;
                String detail = (q.value() == null ? "" : "= " + q.value() + "  ") + (q.type() == null ? "" : q.type().replaceAll("[\\w]+[.$](?=\\w)", ""));
                out.add(item(c.text, rest, Items.PROPERTY, detail, b + indent.length(), end, hasValue ? rest : c.yaml ? nested(rest, under, used, indent, q) : rest + "=", r + (m.own.contains(x.getKey()) ? 0 : 1) + (q.deprecated() ? 4 : 0), q));
            }
            return J.obj("isIncomplete", true, "items", best(out));
        }

        /** New keys as a block, unless part of it exists already: YAML forbids repeating a key, dotted keys don't clash. */
        private String nested(String rest, String under, Set<String> used, String indent, Prop q) {
            String[] ps = rest.split("\\.");
            String tail = q.open() && !q.type().matches("(java\\.util\\.)?(Map|Properties)\\b.*") ? "" : " ";
            if (used.contains(under + Config.canon(ps[0]))) return rest + ":" + tail;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < ps.length; i++) sb.append(i == 0 ? "" : "\n" + indent + "  ".repeat(i)).append(ps[i]).append(":");
            return sb + tail;
        }

        private void values(String key, String typed, int o, JsonArray out) {
            Prop p = meta().find(key);
            Map<String, String> vs = new LinkedHashMap<>();
            for (Hint h : meta().hints(key)) {
                if (!"\0profiles".equals(h.value())) { vs.put(h.value(), h.description()); continue; }
                for (Config f : files(scope)) for (Entry e : f.entries) if (f.profile(e) != null) vs.put(f.profile(e), "profile");
            }
            String type = p == null || p.type() == null ? "" : p.type();
            String el = type.replaceAll("^(?:java\\.util\\.)?(?:List|Set|Collection)<(.*)>$", "$1");
            if (Sym.simple(el).equalsIgnoreCase("boolean")) { vs.put("true", null); vs.put("false", null); }
            for (String x : constants(scope, el)) vs.put(Config.kebab(x.toLowerCase(Locale.ROOT)), null);
            String last = typed.substring(typed.lastIndexOf(',') + 1).stripLeading();
            vs.forEach((v, d) -> {
                if (v.toLowerCase(Locale.ROOT).contains(last.toLowerCase(Locale.ROOT)))
                    out.add(item(c.text, v, Items.VALUE, v.equals(p == null ? null : p.value()) ? "default" : d == null ? "" : d.lines().findFirst().orElse(""), o - last.length(), o, v, v.startsWith(last) ? 0 : 1, null));
            });
        }

        public JsonArray diagnostics() {
            JsonArray out = new JsonArray();
            Metadata m = meta();
            Map<String, Entry> seen = new HashMap<>();
            for (Entry e : c.entries) {
                if (e.group() || e.span().end() == e.span().start()) continue;
                Entry twice = c.yaml || e.key().contains("[") ? null : seen.put(e.doc() + Config.canon(e.key()), e);
                if (twice != null) out.add(problem(twice.span(), 2, "duplicate.property", "Overridden by the same property on line " + (c.text.line(e.span().start()) + 1)));
                if (m.props.isEmpty() || e.key().contains("…")) continue;
                Prop p = m.find(e.key());
                String canon = Config.canon(e.key());
                if (p == null) {
                    String root = canon.contains(".") ? canon.substring(0, canon.indexOf('.')) : canon;
                    if (!m.roots.contains(root) || m.groups.containsKey(canon) || used(canon)) continue;
                    String near = nearest(m, canon);
                    JsonObject d = problem(e.span(), 2, "unknown.property", "Unknown property '" + e.key() + "'" + (near == null ? "" : "; did you mean '" + near + "'?"));
                    if (near != null) d.add("data", J.obj("key", e.key(), "to", near));
                    out.add(d);
                } else if (p.deprecated() && canon.equals(Config.canon(p.name()))) {
                    JsonObject d = problem(e.span(), 4, "deprecated.property", "Deprecated" + (p.replacement().isEmpty() ? "" : ", use '" + p.replacement() + "'"));
                    d.add("tags", J.arr(List.of(2)));
                    if (!p.replacement().isEmpty()) d.add("data", J.obj("key", e.key(), "to", p.replacement()));
                    out.add(d);
                }
                if (p != null && canon.equals(Config.canon(p.name()))) {
                    String bad = check(p, e.value());
                    if (bad != null) out.add(problem(e.valueSpan(), 1, "invalid.value", bad));
                }
            }
            return out;
        }

        private JsonObject problem(Span s, int severity, String code, String message) {
            return J.obj("range", c.text.range(s), "severity", severity, "source", "spring", "code", code, "message", message);
        }

        /** Read by the project's own code under this name. */
        private boolean used(String canon) {
            for (Use u : uses(canon)) if (Sources.isSource(u.path)) return true;
            return false;
        }

        private String check(Prop p, String v) {
            if (p.type() == null || v.isEmpty() || v.equals("…") || v.contains("${") || v.contains("@") || v.contains("#{") || v.equals("null") || v.equals("~")) return null;
            String t = Sym.simple(p.type());
            String want = switch (t) {
                case "Integer", "int", "Long", "long", "Short", "short", "Byte", "byte" -> v.replace("_", "").matches("[-+]?(\\d+|0[xX][0-9a-fA-F]+)") ? null : "a whole number";
                case "Double", "double", "Float", "float", "BigDecimal" -> v.matches("[-+]?(\\d+\\.?\\d*|\\.\\d+)([eE][-+]?\\d+)?") ? null : "a number";
                case "Boolean", "boolean" -> v.matches("(?i)true|false|on|off|yes|no|0|1") ? null : "true or false";
                case "Duration" -> v.matches("(?i)[-+]?\\d+\\s*(ns|us|ms|s|m|h|d)?|[-+]?P.*") ? null : "a duration such as 10s or 5m";
                case "DataSize" -> v.matches("(?i)[-+]?\\d+\\s*(B|KB|MB|GB|TB)?") ? null : "a size such as 10MB";
                default -> null;
            };
            if (want == null) {
                List<String> cs = constants(scope, p.type());
                // YAML reads off/no as false, which Spring maps back to OFF/NO.
                if (!cs.isEmpty() && !v.matches("(?i)true|false|on|off|yes|no") && cs.stream().noneMatch(x -> Config.canon(x).equals(Config.canon(v))))
                    want = cs.size() > 8 ? "one of " + String.join(", ", cs.subList(0, 8)) + ", …" : "one of " + String.join(", ", cs);
            }
            return want == null ? null : "'" + v + "' is not valid for " + p.name() + ": expected " + want;
        }

        /** Replaces misspelt and deprecated keys. */
        public JsonArray actions(JsonObject context) {
            JsonArray out = new JsonArray();
            for (JsonObject d : J.objs(context, "diagnostics")) {
                JsonObject data = J.sub(d, "data");
                if (!data.has("to")) continue;
                String key = J.str(data, "key"), to = J.str(data, "to");
                int i = key.lastIndexOf('.'), k = to.lastIndexOf('.');
                boolean same = i > 0 && k > 0 && Config.canon(key.substring(0, i)).equals(Config.canon(to.substring(0, k)));
                if (c.yaml && !same) continue;
                JsonObject e = c.text.edit(c.text.offset(J.sub(J.sub(d, "range"), "start")), c.text.offset(J.sub(J.sub(d, "range"), "end")), c.yaml ? to.substring(k + 1) : to);
                out.add(J.obj("title", "Change to '" + to + "'", "kind", "quickfix", "isPreferred", true, "diagnostics", List.of(d), "edit", J.obj("changes", J.obj(Uris.of(c.path), List.of(e)))));
            }
            return out;
        }
    }

    private static String nearest(Metadata m, String canon) {
        String best = null;
        int d = Math.max(1, Math.min(3, canon.length() / 6)) + 1, dot = canon.lastIndexOf('.');
        for (var x : m.props.entrySet()) {
            if (Math.abs(x.getKey().length() - canon.length()) >= d || x.getValue().deprecated() || x.getKey().lastIndexOf('.') != dot && dot > 0) continue;
            int n = distance(x.getKey(), canon);
            if (n < d) { d = n; best = x.getValue().name(); }
        }
        return best;
    }

    private static int distance(String a, String b) {
        int[] p = new int[b.length() + 1];
        for (int j = 0; j < p.length; j++) p[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int diag = p[0];
            p[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int up = p[j];
                p[j] = Math.min(Math.min(p[j], p[j - 1]) + 1, diag + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
                diag = up;
            }
        }
        return p[b.length()];
    }

    // ---- usages

    /** A key in a configuration file or placeholder; part is the index of the first segment the span covers. */
    record Use(Path path, Text text, Span span, String key, int part, int version) { }

    private static final Pattern GET = Pattern.compile("\\bget(?:Required)?Property\\s*\\(\\s*[\"']([\\w.-]+)[\"']");

    /** Everything that sets or reads a key, or keys below it. */
    private List<Use> uses(String key) {
        String c = Config.canon(key);
        List<Use> out = new ArrayList<>();
        Set<Path> seen = new HashSet<>();
        for (Module m : engine.project.modules) for (Config f : files(m.test)) {
            if (!seen.add(f.path)) continue;
            for (Entry e : f.entries) if (below(e.key(), c) && e.span().end() > e.span().start())
                if (!f.yaml || Config.canon(e.key()).equals(c)) out.add(new Use(f.path, f.text, e.span(), e.key(), f.yaml ? Math.max(0, segments(e.key()) - segments(f.text.sub(e.span()))) : 0, 0));
            find(PLACEHOLDER, f.path, f.text, c, out);
        }
        for (Source s : engine.sources.all()) {
            if (engine.library.contains(s.path) || !s.text.s.contains("${") && !s.text.s.contains("Property(")) continue;
            find(PLACEHOLDER, s.path, s.text, c, out);
            find(GET, s.path, s.text, c, out);
        }
        return out;
    }

    private static int segments(String key) { return key.split("\\.").length; }

    private static boolean below(String key, String canon) { String k = Config.canon(key); return k.equals(canon) || k.startsWith(canon + "."); }

    private static void find(Pattern p, Path path, Text t, String canon, List<Use> out) {
        Matcher m = p.matcher(t.s);
        while (m.find()) if (below(m.group(1), canon)) out.add(new Use(path, t, new Span(m.start(1), m.end(1)), m.group(1), 0, 0));
    }

    /** Key bound to a field of a @ConfigurationProperties class, or null. */
    private String key(Sym field) {
        for (Module m : engine.project.modules) {
            Metadata d = metadata(m.test);
            for (String k : d.own) if (field.equals(d.props.get(k).symbol())) return d.props.get(k).name();
            for (var g : d.groups.entrySet()) if (field.equals(g.getValue())) return g.getKey();
        }
        return null;
    }

    List<Loc> references(Sym field) {
        String k = field.kind() == Sym.Kind.FIELD ? key(field) : null;
        List<Loc> out = new ArrayList<>();
        if (k != null) for (Use u : uses(k)) if (Config.canon(u.key).equals(Config.canon(k))) out.add(new Loc(u.path, u.text, u.span));
        return out;
    }

    /** Edits by file that keep configuration in step with a renamed field. */
    Map<Path, List<JsonObject>> rename(Sym field, String to) {
        Map<Path, List<JsonObject>> out = new LinkedHashMap<>();
        String k = field.kind() == Sym.Kind.FIELD ? key(field) : null;
        if (k == null) return out;
        int seg = segments(k) - 1;
        for (Use u : uses(k)) {
            String[] parts = u.text.sub(u.span).split("\\.", -1);
            int i = seg - u.part, at = u.span.start();
            if (i < 0 || i >= parts.length) continue;
            for (int j = 0; j < i; j++) at += parts[j].length() + 1;
            String now = parts[i].replaceAll("\\[.*", "").replaceAll("[\"']", "");
            at += parts[i].indexOf(now);
            out.computeIfAbsent(u.path, p -> new ArrayList<>()).add(u.text.edit(at, at + now.length(), now.matches(".*[A-Z].*") ? to : Config.kebab(to)));
        }
        return out;
    }

    File file(Path p, Text t) { return new File(p, t); }
}
