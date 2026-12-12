package cafebabe.runner;

import java.io.*;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.util.*;

import javax.tools.*;

/**
 * Long-lived compiler process on the project's JDK. Each stdin line names an argument file; diagnostics and a
 * final DONE line go to stdout. Groovy sources are compiled with the project's own Groovy (and AST transforms).
 */
public final class CompileWorker {
    private static PrintStream out;
    private static final Map<String, URLClassLoader> LOADERS = new LinkedHashMap<String, URLClassLoader>(8, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, URLClassLoader> e) { return size() > 6; }
    };

    public static void main(String[] a) throws Exception {
        out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, "UTF-8");
        System.setOut(System.err);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        for (String line; (line = in.readLine()) != null; ) {
            boolean ok = false;
            try {
                ok = compile(Args.read(line));
            } catch (Throwable t) {
                Throwable c = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null ? t.getCause() : t;
                c.printStackTrace();
                report(new Object[] {"error", null, 0L, 0L, 0L, 0L, "Compiler crashed: " + c});
            }
            out.println("DONE\t" + ok);
        }
    }

    static synchronized void report(Object[] d) {
        StringBuilder sb = new StringBuilder("D");
        for (Object o : d) sb.append('\t').append(o == null ? "" : o.toString().replace("\\", "\\\\").replace("\t", "    ").replace("\r", "").replace("\n", "\\n"));
        out.println(sb);
    }

    private static boolean compile(Args args) throws Exception {
        List<String> java = args.all("java"), groovy = args.all("groovy"), cp = args.all("cp");
        String dest = args.one("out");
        new File(dest).mkdirs();
        if (groovy.isEmpty()) return java.isEmpty() || javac(java, javacOptions(args, dest, cp), null);

        // Jars are cached between compilations; output directories change, so they are added per compilation.
        List<URL> jars = new ArrayList<>();
        jars.add(CompileWorker.class.getProtectionDomain().getCodeSource().getLocation());
        for (String c : cp) if (new File(c).isFile()) jars.add(new File(c).toURI().toURL());
        URLClassLoader loader = LOADERS.computeIfAbsent(jars.toString(),
                k -> new URLClassLoader(jars.toArray(new URL[0]), ClassLoader.getSystemClassLoader().getParent()));
        Class<?> driver = Class.forName("cafebabe.runner.GroovyDriver", true, loader);
        Method m = driver.getMethod("compile", List.class, List.class, List.class, String.class, String.class, List.class, java.util.function.Consumer.class, java.util.function.BiPredicate.class);
        ClassLoader old = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(loader);
        java.util.function.Consumer<Object[]> sink = CompileWorker::report;
        java.util.function.BiPredicate<List<String>, List<String>> javac = (files, stubAndCp) -> {
            try {
                return javac(files, javacOptions(args, dest, cp), stubAndCp.get(0));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
        try {
            return (Boolean) m.invoke(null, java, groovy, cp, dest, args.one("target"), args.all("groovyopt"), sink, javac);
        } finally {
            Thread.currentThread().setContextClassLoader(old);
        }
    }

    private static List<String> javacOptions(Args args, String dest, List<String> cp) {
        List<String> o = new ArrayList<>(args.all("javacopt"));
        o.add("-d");
        o.add(dest);
        List<String> full = new ArrayList<>(cp);
        full.add(dest);
        o.add("-classpath");
        o.add(String.join(File.pathSeparator, full));
        List<String> pp = args.all("processorpath");
        if (!pp.isEmpty()) {
            o.add("-processorpath");
            o.add(String.join(File.pathSeparator, pp));
        }
        return o;
    }

    private static boolean javac(List<String> files, List<String> options, String stubDir) throws IOException {
        JavaCompiler c = ToolProvider.getSystemJavaCompiler();
        if (c == null) {
            report(new Object[] {"error", null, 0L, 0L, 0L, 0L, "No Java compiler in " + System.getProperty("java.home") + " (a JDK is required)"});
            return false;
        }
        List<String> opts = new ArrayList<>(options);
        if (stubDir != null) {
            opts.add("-sourcepath");
            opts.add(stubDir);
            opts.add("-implicit:none");
        }
        boolean[] failed = {false};
        DiagnosticListener<JavaFileObject> listener = d -> {
            boolean error = d.getKind() == Diagnostic.Kind.ERROR;
            failed[0] |= error;
            if (d.getKind() == Diagnostic.Kind.NOTE || d.getKind() == Diagnostic.Kind.OTHER) return;
            String file = d.getSource() == null ? null : new File(d.getSource().toUri()).getPath();
            long width = Math.max(0, d.getEndPosition() - d.getStartPosition());
            report(new Object[] {error ? "error" : "warning", file, d.getLineNumber(), d.getColumnNumber(), d.getLineNumber(), d.getColumnNumber() + width, d.getMessage(Locale.ENGLISH)});
        };
        try (StandardJavaFileManager fm = c.getStandardFileManager(listener, Locale.ENGLISH, StandardCharsets.UTF_8)) {
            return c.getTask(null, fm, listener, opts, null, fm.getJavaFileObjectsFromStrings(files)).call() && !failed[0];
        }
    }
}
