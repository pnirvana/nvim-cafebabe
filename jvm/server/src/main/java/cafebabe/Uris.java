package cafebabe;

import java.net.URI;
import java.nio.file.Path;

public final class Uris {
    public static String of(Path p) {
        String s = p.toUri().toString();
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    public static Path path(String uri) {
        try {
            return uri.startsWith("file:") ? Path.of(URI.create(uri)).normalize() : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
