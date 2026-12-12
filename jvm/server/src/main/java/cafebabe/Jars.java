package cafebabe;

import com.google.gson.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Browses the content of dependencies. */
final class Jars {
    private final Engine engine;

    Jars(Engine e) { engine = e; }

    private Path file(JsonObject p) {
        Path any = null;
        String v = J.str(p, "version", ""), c = J.str(p, "classifier", "");
        for (Project.Module m : engine.project.modules) for (Project.Dep d : m.deps) {
            if (d.file() == null || d.reactor() || !Files.isRegularFile(d.file()) || !d.ga().equals(J.str(p, "groupId") + ":" + J.str(p, "artifactId")) || !c.equals(Objects.requireNonNullElse(d.classifier(), ""))) continue;
            if (d.version().equals(v)) return d.file();
            any = d.file();
        }
        return any;
    }

    /** One level: packages (joined while they contain nothing else), classes, then other files. null without a jar. */
    JsonObject list(JsonObject p) {
        Path jar = file(p);
        if (jar == null) return null;
        try (ZipFile z = new ZipFile(jar.toFile())) {
            NavigableSet<String> names = new TreeSet<>();
            z.stream().filter(e -> !e.isDirectory() && shown(e.getName())).forEach(e -> names.add(e.getName()));
            String dir = J.str(p, "dir", "");
            List<JsonObject> dirs = new ArrayList<>(), classes = new ArrayList<>(), files = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (String n : below(names, dir)) {
                String rest = n.substring(dir.length());
                int i = rest.indexOf('/');
                if (i >= 0) {
                    String sub = dir + rest.substring(0, i + 1);
                    if (!seen.add(sub)) continue;
                    for (String only; (only = single(names, sub)) != null; ) sub = only;
                    boolean meta = sub.startsWith("META-INF/");
                    String label = sub.substring(dir.length(), sub.length() - 1);
                    dirs.add(J.obj("name", meta ? label : label.replace('/', '.'), "dir", sub));
                } else if (n.endsWith(".class")) classes.add(J.obj("name", rest.substring(0, rest.length() - 6), "class", n.substring(0, n.length() - 6).replace('/', '.')));
                else files.add(J.obj("name", rest, "file", n));
            }
            dirs.addAll(classes);
            dirs.addAll(files);
            return J.obj("jar", jar.getFileName().toString(), "entries", J.arr(dirs));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Nested classes are part of their outer class's file; versioned copies cannot be opened on their own. */
    private static boolean shown(String n) { return !n.endsWith(".class") || !n.startsWith("META-INF/") && !n.endsWith("-info.class") && n.indexOf('$', n.lastIndexOf('/') + 2) < 0; }

    private static SortedSet<String> below(NavigableSet<String> names, String dir) { return dir.isEmpty() ? names : names.subSet(dir, dir + Character.MAX_VALUE); }

    /** The only directory in a directory that holds nothing else, or null. */
    private static String single(NavigableSet<String> names, String dir) {
        SortedSet<String> l = below(names, dir);
        String a = l.first(), b = l.last();
        int i = a.indexOf('/', dir.length());
        return i > 0 && b.startsWith(a.substring(0, i + 1)) ? a.substring(0, i + 1) : null;
    }

    /** Extracts a text file; null when it is binary or gone. */
    Path extract(JsonObject p) {
        Path jar = file(p);
        try {
            return jar == null ? null : engine.library.file(jar, J.str(p, "file"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
