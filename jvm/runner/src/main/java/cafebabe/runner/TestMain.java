package cafebabe.runner;

import java.io.*;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.*;

import org.junit.platform.engine.*;
import org.junit.platform.engine.discovery.ClassNameFilter;
import org.junit.platform.engine.reporting.ReportEntry;
import org.junit.platform.engine.support.descriptor.*;
import org.junit.platform.launcher.*;
import org.junit.platform.launcher.core.*;

import static org.junit.platform.engine.discovery.DiscoverySelectors.*;

/** Test JVM entry point: runs the JUnit Platform and streams JSON events to the server. */
public final class TestMain {
    private static Writer events;
    private static volatile String current;
    /** Set while emitting, so logging done by the socket code itself can't recurse. */
    private static final ThreadLocal<Boolean> EMITTING = ThreadLocal.withInitial(() -> false);

    public static void main(String[] argv) throws Exception {
        Args args = Args.read(argv[0]);
        Socket socket = new Socket("127.0.0.1", Integer.parseInt(args.one("port")));
        events = new OutputStreamWriter(new BufferedOutputStream(socket.getOutputStream()), StandardCharsets.UTF_8);
        capture(false);
        capture(true);
        int code = 0;
        try {
            run(args);
        } catch (Throwable t) {
            t.printStackTrace();
            emit("event", "error", "message", String.valueOf(t), "trace", trace(t));
            code = 2;
        }
        System.out.flush();
        System.err.flush();
        emit("event", "end");
        ended = true;
        socket.close();
        System.exit(code); // non-daemon threads left by tests must not keep the run alive
    }

    private static void run(Args args) throws Exception {
        List<DiscoverySelector> selectors = new ArrayList<>();
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        for (String u : args.all("uid")) selectors.add(selectUniqueId(u));
        for (String c : args.all("class")) selectors.add(selectClass(c));
        for (String p : args.all("package")) selectors.add(selectPackage(p));
        for (String m : args.all("method")) {
            int i = m.indexOf('#');
            Class<?> c = Class.forName(m.substring(0, i), false, cl);
            List<Method> found = methods(c, m.substring(i + 1));
            if (found.isEmpty()) throw new IllegalArgumentException("No test method '" + m.substring(i + 1) + "' in " + c.getName());
            for (Method x : found) selectors.add(selectMethod(c, x));
        }
        Set<java.nio.file.Path> roots = new LinkedHashSet<>();
        for (String r : args.all("root")) roots.add(Paths.get(r));
        if (!roots.isEmpty()) selectors.addAll(selectClasspathRoots(roots));

        LauncherDiscoveryRequestBuilder b = LauncherDiscoveryRequestBuilder.request().selectors(selectors);
        if (!roots.isEmpty() || !args.all("package").isEmpty()) {
            List<String> include = args.all("include"), exclude = args.all("exclude");
            if (!include.isEmpty()) b.filters(ClassNameFilter.includeClassNamePatterns(include.toArray(new String[0])));
            if (!exclude.isEmpty()) b.filters(ClassNameFilter.excludeClassNamePatterns(exclude.toArray(new String[0])));
        }
        Launcher launcher = LauncherFactory.create();
        launcher.execute(b.build(), new Listener());
    }

    /** Matches a Java method name or a Spock feature name (the bytecode name of a feature is synthetic). */
    private static List<Method> methods(Class<?> c, String name) {
        List<Method> out = new ArrayList<>();
        for (Class<?> k = c; k != null && k != Object.class && out.isEmpty(); k = k.getSuperclass()) {
            for (Method m : k.getDeclaredMethods()) {
                if (m.isSynthetic() || m.isBridge()) continue;
                if (m.getName().equals(name)) out.add(m);
                else for (Annotation a : m.getDeclaredAnnotations()) {
                    if (!a.annotationType().getName().equals("org.spockframework.runtime.model.FeatureMetadata")) continue;
                    try {
                        if (name.equals(a.annotationType().getMethod("name").invoke(a))) out.add(m);
                    } catch (ReflectiveOperationException ignored) { }
                }
            }
        }
        return out;
    }

    private static final class Listener implements TestExecutionListener {
        private final Map<String, Long> started = new HashMap<>();

        @Override public void testPlanExecutionStarted(TestPlan plan) {
            for (TestIdentifier r : plan.getRoots()) describe(plan, r);
            emit("event", "plan", "count", plan.countTestIdentifiers(TestIdentifier::isTest));
        }

        private void describe(TestPlan plan, TestIdentifier t) {
            announce(t);
            for (TestIdentifier c : plan.getChildren(t)) describe(plan, c);
        }

        private void announce(TestIdentifier t) {
            String cls = null, method = null, home = null;
            TestSource s = t.getSource().orElse(null);
            if (s instanceof ClassSource) cls = ((ClassSource) s).getClassName();
            else if (s instanceof MethodSource) {
                cls = ((MethodSource) s).getClassName();
                method = ((MethodSource) s).getMethodName();
                home = home(cls, method);
            }
            emit("event", "test", "id", t.getUniqueId(), "parent", t.getParentId().orElse(null), "name", t.getDisplayName(),
                    "container", !t.isTest(), "class", cls, "method", method, "home", home);
        }

        /** The class that declares the method if that is not the one it runs in. */
        private String home(String cls, String method) {
            try {
                List<Method> found = methods(Class.forName(cls, false, Thread.currentThread().getContextClassLoader()), method);
                return found.isEmpty() || found.get(0).getDeclaringClass().getName().equals(cls) ? null : found.get(0).getDeclaringClass().getName();
            } catch (ClassNotFoundException | LinkageError e) {
                return null;
            }
        }

        @Override public void dynamicTestRegistered(TestIdentifier t) { announce(t); }

        @Override public void executionSkipped(TestIdentifier t, String reason) {
            emit("event", "finish", "id", t.getUniqueId(), "status", "skipped", "message", reason);
        }

        @Override public void executionStarted(TestIdentifier t) {
            started.put(t.getUniqueId(), System.nanoTime());
            current = t.getUniqueId();
            emit("event", "start", "id", t.getUniqueId());
        }

        @Override public void executionFinished(TestIdentifier t, TestExecutionResult r) {
            Long at = started.remove(t.getUniqueId());
            Object ms = at == null ? null : (System.nanoTime() - at) / 1_000_000;
            String status = r.getStatus() == TestExecutionResult.Status.SUCCESSFUL ? "passed"
                    : r.getStatus() == TestExecutionResult.Status.ABORTED ? "skipped" : "failed";
            Throwable x = r.getThrowable().orElse(null);
            System.out.flush();
            System.err.flush();
            if (x == null) emit("event", "finish", "id", t.getUniqueId(), "status", status, "ms", ms);
            else emit("event", "finish", "id", t.getUniqueId(), "status", status, "ms", ms, "type", x.getClass().getName(),
                    "message", String.valueOf(x.getMessage()), "trace", trace(x), "expected", value(x, "getExpected"), "actual", value(x, "getActual"));
            current = t.getParentId().orElse(null);
        }

        @Override public void reportingEntryPublished(TestIdentifier t, ReportEntry e) {
            emit("event", "out", "id", t.getUniqueId(), "text", e.getKeyValuePairs() + "\n");
        }
    }

    private static String trace(Throwable t) {
        StringWriter w = new StringWriter();
        t.printStackTrace(new PrintWriter(w, true));
        return w.toString();
    }

    /** opentest4j and JUnit 4 comparison failures both expose expected/actual. */
    private static String value(Throwable x, String getter) {
        try {
            Object v = x.getClass().getMethod(getter).invoke(x);
            if (v == null) return null;
            if (v.getClass().getName().equals("org.opentest4j.ValueWrapper"))
                v = v.getClass().getMethod("getStringRepresentation").invoke(v);
            return String.valueOf(v);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static void capture(boolean err) throws UnsupportedEncodingException {
        final PrintStream original = err ? System.err : System.out;
        OutputStream sink = new OutputStream() {
            private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

            @Override public synchronized void write(int b) {
                buf.write(b);
                if (b == '\n') flush();
            }

            @Override public synchronized void write(byte[] b, int off, int len) {
                buf.write(b, off, len);
                if (len > 0 && b[off + len - 1] == '\n') flush();
            }

            @Override public synchronized void flush() {
                if (buf.size() == 0) return;
                String text = new String(buf.toByteArray(), StandardCharsets.UTF_8);
                buf.reset();
                if (ended || EMITTING.get()) original.print(text);
                else emit("event", "out", "id", current, "err", err, "text", text);
            }
        };
        PrintStream p = new PrintStream(sink, false, "UTF-8");
        if (err) System.setErr(p); else System.setOut(p);
    }

    /** Set once results are complete; shutdown hooks may still print. */
    private static volatile boolean ended;

    private static void emit(Object... kv) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < kv.length; i += 2) {
            if (kv[i + 1] == null) continue;
            if (sb.length() > 1) sb.append(',');
            string(sb, kv[i].toString());
            sb.append(':');
            if (kv[i + 1] instanceof Number || kv[i + 1] instanceof Boolean) sb.append(kv[i + 1]);
            else string(sb, kv[i + 1].toString());
        }
        sb.append("}\n");
        EMITTING.set(true);
        try {
            synchronized (events) {
                events.write(sb.toString());
                events.flush();
            }
        } catch (IOException e) {
            Runtime.getRuntime().halt(3); // server is gone; exit() could deadlock inside a shutdown hook
        } finally {
            EMITTING.set(false);
        }
    }

    private static void string(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c == '\n') sb.append("\\n");
            else if (c < 0x20 || c == 0x2028 || c == 0x2029 || Character.isSurrogate(c)) sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        sb.append('"');
    }
}
