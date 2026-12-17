package cafebabe;

import cafebabe.Project.Dep;
import cafebabe.Project.Module;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.Stream;

/**
 * A project without Maven or Gradle. Source folders, libraries and the output folder come from an Eclipse
 * .classpath or an IntelliJ .iml when there is one, else from the usual layouts: src/main/java, src and test, jars
 * in lib.
 */
final class Plain {
    private Plain() { }

    private static final Pattern ENTRY = Pattern.compile("<classpathentry\\b([^>]*?)(/>|>(.*?)</classpathentry>)", Pattern.DOTALL);
    private static final Pattern ATTR = Pattern.compile("(\\w+)=\"([^\"]*)\"");
    private static final Pattern FOLDER = Pattern.compile("<sourceFolder\\b([^>]*)/?>");
    private static final Pattern JAR = Pattern.compile("url=\"jar://([^\"!]+)!/\"");
    private static final Pattern LEVEL = Pattern.compile("(?:languageLevel=\"JDK_(?:1_)?(\\d+)|compiler\\.source=(?:1\\.)?(\\d+))");

    static Project load(Path root) {
        Project p = new Project();
        p.root = root;
        Module m = new Module();
        m.artifactId = root.getFileName() == null ? "project" : root.getFileName().toString();
        m.groupId = "";
        m.dir = root;
        m.pom = root.resolve("pom.xml");
        Set<Path> jars = new LinkedHashSet<>();
        if (!eclipse(root, m, jars) && !intellij(root, m, jars)) layout(root, m);
        if (m.classes == null) {
            boolean pom = Files.exists(root.resolve("pom.xml")); // until or unless the Maven import works
            m.target = root.resolve(pom ? "target" : "out");
            m.classes = pom ? m.target.resolve("classes") : m.target.resolve("production").resolve(m.artifactId);
            m.testClasses = pom ? m.target.resolve("test-classes") : m.target.resolve("test").resolve(m.artifactId);
        }
        if (m.target == null) m.target = m.classes.getParent();
        if (m.testClasses == null) m.testClasses = m.classes;
        for (String d : new String[] {"lib", "libs"}) jars(root.resolve(d), jars);
        for (Path j : jars) m.deps.add(dep(j));
        int level = level(root);
        if (level > 0) {
            JsonObject c = new JsonObject();
            c.addProperty("source", String.valueOf(level));
            m.json.add("compiler", c);
        }
        p.add(m);
        return p;
    }

    /** Changes when anything load reads changes, apart from the sources themselves. */
    static String signature(Path root) {
        StringBuilder sb = new StringBuilder();
        for (String f : new String[] {".classpath", ".idea/misc.xml", ".settings/org.eclipse.jdt.core.prefs", "src", "test", "tests", "lib", "libs", "pom.xml"})
            sb.append(f).append(root.resolve(f).toFile().lastModified());
        try (Stream<Path> s = Files.list(root)) {
            s.filter(f -> f.toString().endsWith(".iml")).sorted().forEach(f -> sb.append(f).append(f.toFile().lastModified()));
        } catch (IOException ignored) { }
        Set<Path> jars = new TreeSet<>();
        for (String d : new String[] {"lib", "libs"}) jars(root.resolve(d), jars);
        for (Path j : jars) sb.append(j).append(j.toFile().lastModified());
        return sb.toString();
    }

    /** Coordinates from the pom.properties that Maven puts into a jar, so that sources can be fetched. */
    private static Dep dep(Path jar) {
        String name = jar.getFileName().toString().replaceAll("\\.jar$", "");
        try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(jar.toFile())) {
            List<? extends java.util.zip.ZipEntry> props = z.stream().filter(e -> e.getName().startsWith("META-INF/maven/") && e.getName().endsWith("/pom.properties")).toList();
            if (props.size() == 1) {
                Properties p = new Properties();
                try (var in = z.getInputStream(props.get(0))) { p.load(in); }
                String g = p.getProperty("groupId"), a = p.getProperty("artifactId"), v = p.getProperty("version");
                if (g != null && a != null && v != null) return new Dep(g, a, v, null, "compile", jar, false);
            }
        } catch (IOException | RuntimeException ignored) { }
        return new Dep("", name, "", null, "compile", jar, false);
    }

    private static void jars(Path dir, Set<Path> into) {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.walk(dir, 4)) {
            s.filter(f -> f.toString().endsWith(".jar") && !f.getFileName().toString().endsWith("-sources.jar") && !f.getFileName().toString().endsWith("-javadoc.jar")).sorted().forEach(into::add);
        } catch (IOException ignored) { }
    }

    /** src/main/java and the like, else src and test or tests, else the folder itself. */
    private static void layout(Path root, Module m) {
        for (String l : new String[] {"java", "groovy"}) {
            if (Files.isDirectory(root.resolve("src/main/" + l))) m.mainRoots.add(root.resolve("src/main/" + l));
            if (Files.isDirectory(root.resolve("src/test/" + l))) m.testRoots.add(root.resolve("src/test/" + l));
        }
        if (!m.mainRoots.isEmpty() || !m.testRoots.isEmpty()) return;
        if (Files.isDirectory(root.resolve("src"))) m.mainRoots.add(root.resolve("src"));
        for (String t : new String[] {"test", "tests"}) if (Files.isDirectory(root.resolve(t)) && !m.mainRoots.isEmpty()) m.testRoots.add(root.resolve(t));
        if (m.mainRoots.isEmpty() && !root.equals(Path.of(System.getProperty("user.home"))) && root.getNameCount() > 1 && sources(root)) m.mainRoots.add(root);
    }

    /** Whether the folder holds Java or Groovy files itself, as loose files or a source folder without a name. */
    private static boolean sources(Path dir) {
        try (Stream<Path> s = Files.list(dir)) {
            return s.anyMatch(f -> f.toString().endsWith(".java") || f.toString().endsWith(".groovy") || Files.isDirectory(f) && !f.getFileName().toString().startsWith("."));
        } catch (IOException e) {
            return false;
        }
    }

    /** Eclipse's .classpath, also written by VS Code's Java support. */
    private static boolean eclipse(Path root, Module m, Set<Path> jars) {
        String text;
        try { text = Files.readString(root.resolve(".classpath")); } catch (IOException e) { return false; }
        Matcher e = ENTRY.matcher(text);
        while (e.find()) {
            Map<String, String> a = attrs(e.group(1));
            String kind = a.getOrDefault("kind", ""), path = a.get("path");
            if (path == null) continue;
            boolean test = e.group(3) != null && e.group(3).matches("(?s).*name=\"test\"\\s+value=\"true\".*");
            switch (kind) {
                case "src" -> { if (!path.startsWith("/")) (test ? m.testRoots : m.mainRoots).add(root.resolve(path).normalize()); }
                case "lib" -> { Path j = root.resolve(path).normalize(); if (Files.exists(j)) jars.add(j); }
                case "output" -> m.classes = root.resolve(path).normalize();
                default -> { }
            }
        }
        if (m.classes != null) { m.target = m.classes; m.testClasses = m.classes; } // keeps our own files in there
        return !m.mainRoots.isEmpty() || !m.testRoots.isEmpty();
    }

    /** IntelliJ's module file, with the jars of its module libraries and of the project's libraries. */
    private static boolean intellij(Path root, Module m, Set<Path> jars) {
        Path iml;
        try (Stream<Path> s = Files.list(root)) {
            iml = s.filter(f -> f.toString().endsWith(".iml")).sorted().findFirst().orElse(null);
        } catch (IOException e) {
            return false;
        }
        if (iml == null) return false;
        String text;
        try { text = Files.readString(iml); } catch (IOException e) { return false; }
        Matcher f = FOLDER.matcher(text);
        while (f.find()) {
            Map<String, String> a = attrs(f.group(1));
            String url = a.getOrDefault("url", "");
            if (!url.startsWith("file://") || "java-resource".equals(a.get("type")) || "java-test-resource".equals(a.get("type"))) continue;
            Path dir = Path.of(url.substring(7).replace("$MODULE_DIR$", root.toString())).normalize();
            ("true".equals(a.get("isTestSource")) ? m.testRoots : m.mainRoots).add(dir);
        }
        List<String> files = new ArrayList<>(List.of(text));
        try (Stream<Path> s = Files.list(root.resolve(".idea/libraries"))) {
            for (Path l : s.filter(x -> x.toString().endsWith(".xml")).toList()) files.add(Files.readString(l));
        } catch (IOException ignored) { }
        for (String t : files) {
            Matcher j = JAR.matcher(t);
            while (j.find()) {
                Path jar = Path.of(j.group(1).replace("$MODULE_DIR$", root.toString()).replace("$PROJECT_DIR$", root.toString())).normalize();
                if (Files.exists(jar)) jars.add(jar);
            }
        }
        m.target = root.resolve("out");
        m.classes = m.target.resolve("production").resolve(iml.getFileName().toString().replaceAll("\\.iml$", ""));
        m.testClasses = m.target.resolve("test").resolve(iml.getFileName().toString().replaceAll("\\.iml$", ""));
        return !m.mainRoots.isEmpty() || !m.testRoots.isEmpty();
    }

    /** Language level an IDE was told about, or 0. */
    private static int level(Path root) {
        for (String f : new String[] {".settings/org.eclipse.jdt.core.prefs", ".idea/misc.xml"}) {
            try {
                Matcher l = LEVEL.matcher(Files.readString(root.resolve(f)));
                if (l.find()) return Integer.parseInt(l.group(1) != null ? l.group(1) : l.group(2));
            } catch (IOException | NumberFormatException ignored) { }
        }
        return 0;
    }

    private static Map<String, String> attrs(String s) {
        Map<String, String> out = new HashMap<>();
        Matcher a = ATTR.matcher(s);
        while (a.find()) out.put(a.group(1), a.group(2));
        return out;
    }
}
