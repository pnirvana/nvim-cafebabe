package cafebabe.maven;

import cafebabe.*;
import cafebabe.Text.Loc;
import cafebabe.Text.Span;

import com.google.gson.*;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.Stream;

/** Editing support for pom.xml files, based on a tolerant tag scan. */
public final class Pom {
    /** Element with its raw text; end is -1 while unclosed. */
    private static final class El {
        final String name;
        final El parent;
        final int start, body;
        int end = -1; // of the body
        final List<El> kids = new ArrayList<>();
        El(String n, El p, int s, int b) { name = n; parent = p; start = s; body = b; }
        String text(String s) { return end < 0 ? "" : s.substring(body, end).strip(); }
        El kid(String n) { for (El k : kids) if (k.name.equals(n)) return k; return null; }
        String kid(String n, String s) { El k = kid(n); return k == null ? null : k.text(s); }
    }

    private static final Pattern TAG = Pattern.compile("(?s)<!--.*?-->|<\\?.*?\\?>|<(/?)([\\w.:-]+)([^<>]*?)(/?)>");
    private static final Map<String, List<String>> CHILDREN = Map.ofEntries(
            Map.entry("project", List.of("modelVersion", "parent", "groupId", "artifactId", "version", "packaging", "name", "description", "url", "properties", "modules", "dependencyManagement", "dependencies", "build", "profiles", "repositories", "pluginRepositories", "licenses", "scm", "developers", "distributionManagement")),
            Map.entry("parent", List.of("groupId", "artifactId", "version", "relativePath")),
            Map.entry("dependency", List.of("groupId", "artifactId", "version", "scope", "type", "classifier", "optional", "exclusions")),
            Map.entry("exclusion", List.of("groupId", "artifactId")),
            Map.entry("dependencies", List.of("dependency")),
            Map.entry("exclusions", List.of("exclusion")),
            Map.entry("dependencyManagement", List.of("dependencies")),
            Map.entry("modules", List.of("module")),
            Map.entry("build", List.of("finalName", "sourceDirectory", "testSourceDirectory", "plugins", "pluginManagement", "resources", "testResources", "extensions", "directory", "defaultGoal")),
            Map.entry("pluginManagement", List.of("plugins")),
            Map.entry("plugins", List.of("plugin")),
            Map.entry("plugin", List.of("groupId", "artifactId", "version", "executions", "configuration", "dependencies", "extensions", "inherited")),
            Map.entry("executions", List.of("execution")),
            Map.entry("execution", List.of("id", "phase", "goals", "configuration", "inherited")),
            Map.entry("goals", List.of("goal")),
            Map.entry("profiles", List.of("profile")),
            Map.entry("profile", List.of("id", "activation", "properties", "modules", "dependencies", "dependencyManagement", "build", "repositories")),
            Map.entry("activation", List.of("activeByDefault", "jdk", "os", "property", "file")),
            Map.entry("resource", List.of("directory", "filtering", "includes", "excludes", "targetPath")),
            Map.entry("resources", List.of("resource")),
            Map.entry("repositories", List.of("repository")),
            Map.entry("repository", List.of("id", "name", "url", "releases", "snapshots")));
    private static final Map<String, List<String>> VALUES = Map.of(
            "scope", List.of("compile", "provided", "runtime", "test", "system", "import"),
            "packaging", List.of("jar", "war", "pom", "ear", "maven-plugin", "ejb"),
            "optional", List.of("true", "false"), "filtering", List.of("true", "false"), "activeByDefault", List.of("true", "false"),
            "phase", List.of("validate", "initialize", "generate-sources", "process-sources", "generate-resources", "process-resources", "compile", "process-classes", "generate-test-sources", "process-test-sources", "generate-test-resources", "process-test-resources", "test-compile", "process-test-classes", "test", "prepare-package", "package", "pre-integration-test", "integration-test", "post-integration-test", "verify", "install", "deploy", "clean", "site"));

    private final Project project;
    private final Path file;
    private final Text text;
    private final El root = new El("", null, 0, 0);

    public Pom(Project p, Path file, Text text) {
        project = p;
        this.file = file;
        this.text = text;
        El cur = root;
        Matcher m = TAG.matcher(text.s);
        while (m.find()) {
            if (m.group(2) == null) continue;
            if (m.group(1).isEmpty()) {
                El e = new El(m.group(2), cur, m.start(), m.end());
                cur.kids.add(e);
                if (m.group(4).isEmpty()) cur = e; else e.end = m.end();
            } else {
                for (El x = cur; x != root; x = x.parent) if (x.name.equals(m.group(2))) { x.end = m.start(); cur = x.parent; break; }
            }
        }
    }

    private El at(int o) {
        El e = root;
        for (boolean go = true; go; ) {
            go = false;
            for (El k : e.kids) if (k.body <= o && (o <= k.end || k.end < 0)) { e = k; go = true; }
        }
        return e;
    }

    private Project.Module module() {
        for (Project.Module m : project.modules) if (m.pom.equals(file)) return m;
        return null;
    }

    private String resolve(String s) {
        Project.Module m = module();
        if (s == null || m == null || !s.contains("${")) return s;
        Map<String, String> v = J.map(m.json, "properties");
        for (String p : new String[] {"project.", "pom.", ""}) { v.put(p + "version", m.version); v.put(p + "groupId", m.groupId); v.put(p + "artifactId", m.artifactId); }
        for (int i = 0; i < 5 && s.contains("${"); i++) s = Pattern.compile("\\$\\{([^}]+)}").matcher(s).replaceAll(x -> Matcher.quoteReplacement(v.getOrDefault(x.group(1), "?" + x.group(1))));
        return s;
    }

    private Path groupDir(String g) { return project.localRepository().resolve(g.replace('.', '/')); }

    private static List<String> dirs(Path d) {
        try (Stream<Path> s = Files.list(d)) { return s.filter(Files::isDirectory).map(p -> p.getFileName().toString()).filter(n -> !n.startsWith(".")).sorted().toList(); } catch (IOException e) { return List.of(); }
    }

    private static boolean isVersion(Path d, String artifact) { return Files.exists(d.resolve(artifact + "-" + d.getFileName() + ".pom")); }

    private List<String> versions(String g, String a) {
        Path d = groupDir(g).resolve(a);
        Set<String> out = new TreeSet<>(Pom::compare);
        for (String v : dirs(d)) if (isVersion(d.resolve(v), a)) out.add(v);
        // Versions known from remote metadata.
        try (Stream<Path> s = Files.list(d)) {
            for (Path x : s.filter(p -> p.getFileName().toString().startsWith("maven-metadata") && p.toString().endsWith(".xml")).toList()) {
                Matcher m = Pattern.compile("<version>(.*?)</version>").matcher(Files.readString(x));
                while (m.find()) out.add(m.group(1));
            }
        } catch (IOException ignored) { }
        return new ArrayList<>(out);
    }

    /** Newest first. */
    static int compare(String a, String b) {
        String[] x = a.split("[.-]"), y = b.split("[.-]");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            String p = i < x.length ? x[i] : "", q = i < y.length ? y[i] : "";
            boolean pn = p.matches("\\d{1,18}"), qn = q.matches("\\d{1,18}");
            // 1.0 > 1.0-rc, but 1.0.1 > 1.0
            int c = pn && qn ? Long.compare(Long.parseLong(q), Long.parseLong(p)) : pn || p.isEmpty() && !qn ? -1 : qn || q.isEmpty() ? 1 : q.compareTo(p);
            if (c != 0) return c;
        }
        return 0;
    }

    /** Every group in the local repository. */
    private List<String> groups() {
        Path repo = project.localRepository();
        Set<String> out = new TreeSet<>();
        try {
            Files.walkFileTree(repo, new SimpleFileVisitor<>() {
                @Override public FileVisitResult visitFile(Path f, java.nio.file.attribute.BasicFileAttributes a) {
                    if (f.toString().endsWith(".pom") && f.getNameCount() - repo.getNameCount() > 3) out.add(repo.relativize(f.getParent().getParent().getParent()).toString().replace('/', '.').replace('\\', '.'));
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFileFailed(Path f, IOException e) { return FileVisitResult.CONTINUE; }
            });
        } catch (IOException ignored) { }
        return new ArrayList<>(out);
    }

    private static List<String> groups;

    public JsonObject complete(int offset) {
        JsonArray out = new JsonArray();
        String s = text.s;
        int lt = s.lastIndexOf('<', offset - 1), gt = s.lastIndexOf('>', offset - 1);
        if (lt > gt) { // in a tag name
            El in = at(lt);
            if (s.startsWith("</", lt)) {
                if (in != root) out.add(J.obj("label", in.name, "kind", 10, "textEdit", text.edit(lt + 2, offset, in.name + (s.startsWith(">", offset) ? "" : ">"))));
            } else for (String t : CHILDREN.getOrDefault(in.name, List.of())) {
                int end = offset;
                while (end < s.length() && (Character.isLetterOrDigit(s.charAt(end)) || s.charAt(end) == '>')) end++;
                out.add(J.obj("label", t, "kind", 10, "insertTextFormat", 2, "filterText", "<" + t, "textEdit", text.edit(lt, end, "<" + t + ">" + (CHILDREN.containsKey(t) ? "\n\t$0\n" : "$0") + "</" + t + ">")));
            }
            return J.obj("isIncomplete", false, "items", out);
        }
        El e = at(offset);
        int from = e.body;
        while (from < offset && Character.isWhitespace(s.charAt(from))) from++;
        int to = e.end < 0 ? offset : Math.max(offset, e.end);
        while (to > offset && Character.isWhitespace(s.charAt(to - 1))) to--;
        String typed = s.substring(from, offset);
        int dollar = typed.lastIndexOf("${");
        if (dollar >= 0 && typed.indexOf('}', dollar) < 0) {
            Project.Module m = module();
            Map<String, String> v = m == null ? new TreeMap<>() : J.map(m.json, "properties");
            for (String k : new String[] {"project.version", "project.groupId", "project.artifactId", "project.basedir", "project.build.directory"}) v.putIfAbsent(k, "");
            boolean closed = s.startsWith("}", offset);
            v.forEach((k, x) -> out.add(J.obj("label", k, "kind", 10, "detail", x, "textEdit", text.edit(offset - (typed.length() - dollar - 2), offset, k + (closed ? "" : "}")))));
            return J.obj("isIncomplete", false, "items", out);
        }
        El p = e.parent;
        boolean plugin = p != null && p.name.equals("plugin");
        String g = p == null ? null : resolve(p.kid("groupId", s)), a = p == null ? null : resolve(p.kid("artifactId", s));
        if (g == null && plugin) g = "org.apache.maven.plugins";
        List<String> items = List.of();
        switch (e.name) {
            case "groupId" -> {
                synchronized (Pom.class) { if (groups == null) groups = groups(); }
                items = groups;
            }
            case "artifactId" -> {
                if (p != null && p.name.equals("project")) break;
                if (g != null && !g.isBlank()) {
                    Path d = groupDir(g);
                    List<String> l = new ArrayList<>();
                    for (String x : dirs(d)) if (dirs(d.resolve(x)).stream().anyMatch(v -> isVersion(d.resolve(x).resolve(v), x))) l.add(x);
                    items = l;
                }
            }
            case "version" -> { if (g != null && a != null && !p.name.equals("project")) items = versions(g, a); }
            case "module" -> {
                List<String> l = new ArrayList<>();
                for (String d : dirs(file.getParent())) if (Files.exists(file.resolveSibling(d).resolve("pom.xml"))) l.add(d);
                items = l;
            }
            case "goal" -> {
                El pl = e;
                while (pl != null && !pl.name.equals("plugin")) pl = pl.parent;
                if (pl != null) items = goals(Objects.requireNonNullElse(resolve(pl.kid("groupId", s)), "org.apache.maven.plugins"), resolve(pl.kid("artifactId", s)));
            }
            default -> items = VALUES.getOrDefault(e.name, List.of());
        }
        int i = 0;
        for (String x : items) out.add(J.obj("label", x, "kind", 12, "sortText", String.format("%05d", i++), "textEdit", text.edit(from, to, x)));
        return J.obj("isIncomplete", false, "items", out);
    }

    /** Goals from the plugin descriptor inside the newest local jar. */
    private List<String> goals(String g, String a) {
        if (a == null) return List.of();
        Path d = groupDir(g).resolve(a);
        for (String v : versions(g, a)) {
            Path jar = d.resolve(v).resolve(a + "-" + v + ".jar");
            if (!Files.exists(jar)) continue;
            try (var z = new java.util.zip.ZipFile(jar.toFile())) {
                var en = z.getEntry("META-INF/maven/plugin.xml");
                if (en == null) return List.of();
                Set<String> out = new TreeSet<>();
                Matcher m = Pattern.compile("<goal>([\\w-]+)</goal>").matcher(new String(z.getInputStream(en).readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                while (m.find()) out.add(m.group(1));
                return new ArrayList<>(out);
            } catch (IOException ignored) { }
        }
        return List.of();
    }

    private static Loc top(Path p) {
        try { return Files.isRegularFile(p) ? new Loc(p, new Text(Files.readString(p)), new Span(0, 0)) : null; } catch (IOException e) { return null; }
    }

    /** The resolved coordinates of the dependency, plugin or parent around the offset. */
    private String[] gav(El e) {
        while (e != null && e.kid("artifactId") == null) e = e.parent;
        if (e == null || !Set.of("dependency", "plugin", "parent").contains(e.name)) return null;
        String g = resolve(e.kid("groupId", text.s)), a = resolve(e.kid("artifactId", text.s)), v = resolve(e.kid("version", text.s));
        if (g == null) g = "org.apache.maven.plugins";
        Project.Module m = module();
        if (v == null && m != null) {
            for (Project.Dep d : m.deps) if (d.ga().equals(g + ":" + a)) v = d.version();
            for (JsonObject p : J.objs(m.json, "plugins")) if ((J.str(p, "groupId") + ":" + J.str(p, "artifactId")).equals(g + ":" + a)) v = J.str(p, "version");
        }
        return new String[] {g, a, v};
    }

    public Loc definition(int offset) {
        Matcher m = Pattern.compile("\\$\\{([^}]+)}").matcher(text.s);
        while (m.find()) if (m.start() <= offset && offset <= m.end()) return property(m.group(1), 0);
        El e = at(offset);
        if (e.name.equals("module")) {
            Path p = file.resolveSibling(e.text(text.s)).normalize();
            return top(Files.isDirectory(p) ? p.resolve("pom.xml") : p);
        }
        String[] c = gav(e);
        if (c == null) return null;
        Project.Module r = project.module(c[0] + ":" + c[1]);
        if (r != null) return top(r.pom);
        return c[2] == null ? null : top(groupDir(c[0]).resolve(c[1]).resolve(c[2]).resolve(c[1] + "-" + c[2] + ".pom"));
    }

    /** Looks for the property here, then up the parents. */
    private Loc property(String name, int depth) {
        for (El p : root.kids) {
            El ps = p.kid("properties"), x = ps == null ? null : ps.kid(name);
            if (x != null) return new Loc(file, text, new Span(x.start + 1, x.start + 1 + name.length()));
            El parent = p.kid("parent");
            if (parent == null || depth > 10) continue;
            String rel = Objects.requireNonNullElse(parent.kid("relativePath", text.s), "../pom.xml");
            Path f = file.resolveSibling(rel).normalize();
            if (Files.isDirectory(f)) f = f.resolve("pom.xml");
            String g = parent.kid("groupId", text.s), a = parent.kid("artifactId", text.s), v = parent.kid("version", text.s);
            Project.Module m = project.module(g + ":" + a);
            if (m != null) f = m.pom;
            else if (!Files.exists(f) || !f.startsWith(project.root)) f = groupDir(String.valueOf(g)).resolve(String.valueOf(a)).resolve(String.valueOf(v)).resolve(a + "-" + v + ".pom");
            Loc l = top(f);
            return l == null ? null : new Pom(project, l.path(), l.text()).property(name, depth + 1);
        }
        return null;
    }

    public JsonObject hover(int offset) {
        Matcher m = Pattern.compile("\\$\\{([^}]+)}").matcher(text.s);
        while (m.find()) if (m.start() <= offset && offset <= m.end()) return J.obj("contents", J.obj("kind", "markdown", "value", "`" + m.group() + "` = `" + resolve(m.group()) + "`"));
        String[] c = gav(at(offset));
        if (c == null) return null;
        StringBuilder sb = new StringBuilder("**" + c[0] + ":" + c[1] + "** " + (c[2] == null ? "" : c[2]));
        if (project.module(c[0] + ":" + c[1]) != null) sb.append("\n\nModule of this project");
        else {
            if (c[2] != null) {
                Loc l = top(groupDir(c[0]).resolve(c[1]).resolve(c[2]).resolve(c[1] + "-" + c[2] + ".pom"));
                if (l != null) {
                    Pom p = new Pom(project, l.path(), l.text());
                    for (El e : p.root.kids) { String d = e.kid("description", l.text().s); if (d != null) sb.append("\n\n").append(d.replaceAll("\\s+", " ")); }
                } else sb.append("\n\nNot in the local repository");
            }
            List<String> v = versions(c[0], c[1]);
            if (!v.isEmpty()) sb.append("\n\nKnown versions: ").append(String.join(", ", v.subList(0, Math.min(10, v.size()))));
        }
        return J.obj("contents", J.obj("kind", "markdown", "value", sb.toString()));
    }

    public JsonArray diagnostics(String importError) {
        JsonArray out = new JsonArray();
        Project.Module m = module();
        List<String> msgs = new ArrayList<>(m == null ? List.of() : J.strs(m.json, "problems"));
        if (importError != null) msgs.add(importError);
        for (String x : msgs) {
            // Point at the artifact the message talks about where possible.
            Span at = null;
            Matcher q = Pattern.compile("([\\w.-]+):([\\w.-]+):(?:[\\w.-]+:)*").matcher(x);
            while (q.find() && at == null) at = find(root, q.group(2));
            Matcher l = Pattern.compile("@?\\s*line (\\d+), column (\\d+)").matcher(x);
            if (at == null && x.contains(file.toString()) && l.find()) { int o = text.offset(Integer.parseInt(l.group(1)) - 1, 0); at = new Span(o, text.lineEnd(text.line(o))); }
            if (at == null) at = new Span(0, text.lineEnd(0));
            out.add(J.obj("range", text.range(at), "severity", 1, "source", "maven", "message", x));
        }
        return out;
    }

    private Span find(El e, String artifact) {
        for (El k : e.kids) {
            if (k.name.equals("artifactId") && k.end >= 0 && k.text(text.s).equals(artifact)) return new Span(k.body, k.end);
            Span s = find(k, artifact);
            if (s != null) return s;
        }
        return null;
    }
}
