package cafebabe.runner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** A file of key=value lines with repeatable keys; newlines in values are escaped. */
final class Args {
    private final Map<String, List<String>> values = new HashMap<>();

    static Args read(String path) throws IOException {
        Args a = new Args();
        for (String line : Files.readAllLines(Paths.get(path), StandardCharsets.UTF_8)) {
            int i = line.indexOf('=');
            if (i > 0) a.values.computeIfAbsent(line.substring(0, i), k -> new ArrayList<>()).add(line.substring(i + 1).replace("\\n", "\n"));
        }
        return a;
    }

    List<String> all(String key) { return values.getOrDefault(key, Collections.emptyList()); }

    String one(String key) { List<String> l = all(key); return l.isEmpty() ? null : l.get(0); }
}
