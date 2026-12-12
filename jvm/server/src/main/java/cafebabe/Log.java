package cafebabe;

import java.io.PrintStream;

/** Server log; goes to stderr, which the plugin redirects to a file. */
public final class Log {
    public static PrintStream out = System.err;

    public static void info(String m) { out.println("[" + java.time.LocalTime.now().withNano(0) + "] " + m); }

    public static void warn(String m, Throwable t) {
        info("WARN " + m + ": " + t);
        if (t != null) t.printStackTrace(out);
    }
}
