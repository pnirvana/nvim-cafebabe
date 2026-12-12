package cafebabe.maven;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

/** Finds installed JDKs and picks a fitting one. */
public final class Jdks {
    public record Jdk(Path home, int version, String full) { }

    private static List<Jdk> cached;

    public static synchronized List<Jdk> all() {
        if (cached != null) return cached;
        Path user = Path.of(System.getProperty("user.home"));
        LinkedHashSet<Path> homes = new LinkedHashSet<>();
        for (String v : new String[] {System.getenv("JAVA_HOME"), System.getProperty("java.home")}) if (v != null) homes.add(Path.of(v));
        children(Path.of("/Library/Java/JavaVirtualMachines"), "Contents/Home", homes);
        children(user.resolve("Library/Java/JavaVirtualMachines"), "Contents/Home", homes);
        children(Path.of("/opt/homebrew/opt"), "libexec/openjdk.jdk/Contents/Home", homes);
        children(Path.of("/usr/local/opt"), "libexec/openjdk.jdk/Contents/Home", homes);
        children(Path.of("/usr/lib/jvm"), "", homes);
        children(user.resolve(".sdkman/candidates/java"), "", homes);
        children(user.resolve(".local/share/mise/installs/java"), "", homes);
        children(user.resolve(".asdf/installs/java"), "", homes);
        children(user.resolve(".jdks"), "", homes);
        Map<Path, Jdk> out = new LinkedHashMap<>();
        for (Path h : homes) {
            Jdk j = read(h);
            if (j == null) continue;
            try { out.putIfAbsent(h.toRealPath(), j); } catch (IOException ignored) { }
        }
        List<Jdk> l = new ArrayList<>(out.values());
        l.sort(Comparator.comparingInt(Jdk::version));
        return cached = l;
    }

    private static void children(Path dir, String rel, Set<Path> out) {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.list(dir)) {
            s.sorted().map(d -> rel.isEmpty() ? d : d.resolve(rel)).filter(Files::isDirectory).forEach(out::add);
        } catch (IOException ignored) { }
    }

    public static Jdk read(Path home) {
        if (!Files.isExecutable(home.resolve("bin/javac")) && !Files.exists(home.resolve("bin/javac.exe"))) return null;
        String full = null;
        try {
            for (String l : Files.readAllLines(home.resolve("release"))) if (l.startsWith("JAVA_VERSION=")) full = l.substring(13).replace("\"", "");
        } catch (IOException e) {
            return null;
        }
        if (full == null) return null;
        String[] p = full.split("[.+_-]");
        try {
            return new Jdk(home, Integer.parseInt(p[0].equals("1") ? p[1] : p[0]), full);
        } catch (NumberFormatException | ArrayIndexOutOfBoundsException e) {
            return null;
        }
    }

    /** Exact match, else the nearest newer LTS, else the nearest newer release, else the newest there is. */
    public static Jdk pick(int level) {
        List<Jdk> l = all();
        for (Jdk j : l) if (j.version == level) return j;
        for (Jdk j : l) if (j.version > level && Set.of(8, 11, 17, 21, 25, 29).contains(j.version)) return j;
        for (Jdk j : l) if (j.version > level) return j;
        return l.isEmpty() ? null : l.get(l.size() - 1);
    }
}
