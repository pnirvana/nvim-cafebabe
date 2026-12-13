package cafebabe;

import cafebabe.Project.Module;
import cafebabe.Project.Scope;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/**
 * Compiled classes of the project that have no known source, e.g. from a generator that could not run here. Only
 * packages without any source count: elsewhere a class without source is most likely a left-over of a deleted one.
 */
public final class Outputs {
    private final Sources sources;
    private volatile Map<Scope, Map<String, Path>> classes = Map.of();
    private int signature;

    Outputs(Sources sources) { this.sources = sources; }

    /** Looks at the disk again; true if the compiler has to see the output folders anew. */
    synchronized boolean refresh(Project project) {
        Map<Scope, Map<String, Path>> out = new HashMap<>();
        int[] hash = {1};
        for (Module m : project.modules) for (Scope s : List.of(m.main, m.test)) {
            Path root = s.output();
            if (root == null || !Files.isDirectory(root)) continue;
            hash[0] = 31 * hash[0] + root.hashCode();
            Set<String> own = new HashSet<>();
            for (Scope x : List.of(m.main, m.test)) own.addAll(sources.packageNames(x));
            Map<String, Path> found = new HashMap<>();
            try {
                Files.walkFileTree(root, new SimpleFileVisitor<>() {
                    @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                        String n = f.getFileName().toString();
                        if (!n.endsWith(".class") || n.endsWith("-info.class") || n.matches(".*\\$\\d.*")) return FileVisitResult.CONTINUE;
                        String pkg = root.relativize(f.getParent()).toString().replace(root.getFileSystem().getSeparator(), ".");
                        if (own.contains(pkg)) return FileVisitResult.CONTINUE;
                        found.put((pkg.isEmpty() ? "" : pkg + ".") + n.substring(0, n.length() - 6), f);
                        hash[0] = 31 * (31 * hash[0] + f.hashCode()) + a.lastModifiedTime().hashCode();
                        return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult visitFileFailed(Path f, IOException e) { return FileVisitResult.CONTINUE; }
                });
            } catch (IOException ignored) { }
            if (!found.isEmpty()) out.put(s, found);
        }
        classes = out;
        boolean changed = signature != hash[0];
        signature = hash[0];
        return changed;
    }

    /** Binary names visible from the scope. */
    Set<String> names(Scope scope) {
        Set<String> out = new LinkedHashSet<>();
        for (Scope s : scope.visible()) out.addAll(classes.getOrDefault(s, Map.of()).keySet());
        return out;
    }

    record Found(Scope scope, Path file) { }

    Found find(Scope scope, String fqn) {
        for (Scope s : scope.visible()) {
            Path p = classes.getOrDefault(s, Map.of()).get(fqn);
            if (p != null) return new Found(s, p);
        }
        return null;
    }

    /** The source, if it lies somewhere in the build folder after all. */
    static Path source(Scope s, String top) {
        if (!Files.isDirectory(s.module.target)) return null;
        for (String ext : new String[] {".java", ".groovy"}) {
            Path rel = Path.of(top.replace('.', '/') + ext);
            try (var files = Files.find(s.module.target, 24, (p, a) -> a.isRegularFile() && p.endsWith(rel) && !p.toString().contains("stubs"))) {
                Path p = files.findFirst().orElse(null);
                if (p != null) return p;
            } catch (IOException | java.io.UncheckedIOException ignored) { }
        }
        return null;
    }
}
