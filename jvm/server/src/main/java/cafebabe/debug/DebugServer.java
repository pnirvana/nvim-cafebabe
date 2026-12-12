package cafebabe.debug;

import cafebabe.*;
import cafebabe.Sources.Source;

import com.google.gson.*;
import com.sun.jdi.*;
import com.sun.jdi.connect.*;
import com.sun.jdi.event.*;
import com.sun.jdi.request.*;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;

/** Debug Adapter Protocol server for one session, speaking JDI to the debuggee. */
public final class DebugServer {
    /** Frames and stepping targets that belong to language or test machinery rather than to the user. */
    private static final String[] INTERNAL = {"org.codehaus.groovy.*", "org.apache.groovy.*", "groovy.lang.*", "groovy.util.*", "java.lang.reflect.*", "java.lang.invoke.*", "jdk.internal.*", "sun.*", "com.sun.proxy.*", "org.spockframework.*", "org.junit.*", "cafebabe.runner.*", "jdk.proxy*"};
    private static final String[] NO_STEP = {"java.*", "javax.*", "jdk.*", "sun.*", "com.sun.*"};

    private final Engine engine;
    private final ServerSocket server;
    private Rpcish io;
    private VirtualMachine vm;
    private volatile boolean suspended, evaluating;
    private boolean showInternal;
    private final List<Object> handles = new ArrayList<>(); // variablesReference - 1
    private final List<Object[]> frames = new ArrayList<>(); // {thread, depth}
    private final Map<String, List<JsonObject>> breakpoints = new LinkedHashMap<>(); // source path -> requested
    private final Map<String, List<EventRequest>> installed = new HashMap<>();
    private final Map<EventRequest, Integer> hits = new HashMap<>();
    private boolean caught, uncaught;
    private ObjectReference exception;

    /** Content-Length framed JSON with DAP sequence numbers. */
    private static final class Rpcish {
        final InputStream in;
        final OutputStream out;
        int seq;
        Rpcish(Socket s) throws IOException { in = new BufferedInputStream(s.getInputStream()); out = new BufferedOutputStream(s.getOutputStream()); }

        JsonObject read() throws IOException {
            int len = -1;
            StringBuilder h = new StringBuilder();
            while (true) {
                int c = in.read();
                if (c < 0) return null;
                if (c == '\n') {
                    String l = h.toString().strip();
                    h.setLength(0);
                    if (l.isEmpty() && len >= 0) break;
                    if (l.toLowerCase(Locale.ROOT).startsWith("content-length:")) len = Integer.parseInt(l.substring(15).strip());
                } else h.append((char) c);
            }
            return JsonParser.parseString(new String(in.readNBytes(len), java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
        }

        synchronized void send(JsonObject m) {
            m.addProperty("seq", ++seq);
            byte[] b = J.GSON.toJson(m).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            try {
                out.write(("Content-Length: " + b.length + "\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                out.write(b);
                out.flush();
            } catch (IOException ignored) { }
        }
    }

    private DebugServer(Engine e) throws IOException {
        engine = e;
        server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    }

    /** Starts listening and returns the port; the session ends with its connection. */
    public static int start(Engine e) throws IOException {
        DebugServer d = new DebugServer(e);
        d.server.setSoTimeout(60_000);
        Thread.ofPlatform().daemon().name("dap").start(d::run);
        return d.server.getLocalPort();
    }

    private void run() {
        try (server; Socket s = server.accept()) {
            io = new Rpcish(s);
            for (JsonObject m; (m = io.read()) != null; ) {
                String c = J.str(m, "command");
                JsonObject r = J.obj("type", "response", "request_seq", m.get("seq"), "command", c, "success", true);
                try {
                    JsonObject body = handle(c, J.sub(m, "arguments"));
                    if (body != null) r.add("body", body);
                } catch (Exception e) {
                    if (!(e instanceof Evaluator.Failed)) Log.info("dap " + c + ": " + e);
                    r.addProperty("success", false);
                    r.addProperty("message", e instanceof VMDisconnectedException ? "The program has ended" : String.valueOf(e.getMessage()));
                }
                io.send(r);
                if (c.equals("initialize")) event("initialized", null);
                if (c.equals("disconnect")) break;
            }
        } catch (IOException e) {
            Log.info("dap: " + e);
        } finally {
            try { if (vm != null) vm.dispose(); } catch (RuntimeException ignored) { }
        }
    }

    private void event(String n, JsonObject body) { io.send(J.obj("type", "event", "event", n, "body", body)); }

    private JsonObject handle(String c, JsonObject a) throws Exception {
        switch (c) {
            case "initialize":
                return J.obj("supportsConfigurationDoneRequest", true, "supportsConditionalBreakpoints", true, "supportsHitConditionalBreakpoints", true, "supportsLogPoints", true, "supportsEvaluateForHovers", true,
                        "supportsSetVariable", true, "supportsRestartFrame", true, "supportsTerminateRequest", true, "supportTerminateDebuggee", true, "supportsExceptionInfoRequest", true,
                        "exceptionBreakpointFilters", List.of(J.obj("filter", "uncaught", "label", "Uncaught exceptions", "default", true), J.obj("filter", "caught", "label", "Caught exceptions", "default", false)));
            case "attach", "launch":
                showInternal = J.bool(a, "showInternalFrames", false);
                attach(J.str(a, "hostName", "127.0.0.1"), J.num(a, "port", 5005), J.num(a, "timeout", 15_000));
                return null;
            case "setBreakpoints":
                return setBreakpoints(a);
            case "setExceptionBreakpoints":
                caught = J.strs(a, "filters").contains("caught");
                uncaught = J.strs(a, "filters").contains("uncaught");
                exceptions();
                return null;
            case "configurationDone":
                events();
                return null;
            case "threads":
                return J.obj("threads", J.arr(vm.allThreads(), t -> J.obj("id", t.uniqueID(), "name", t.name())));
            case "stackTrace":
                return stack(thread(a), J.num(a, "startFrame", 0), J.num(a, "levels", 0));
            case "scopes":
                return scopes(J.num(a, "frameId", 0));
            case "variables":
                return J.obj("variables", variables(handles.get(J.num(a, "variablesReference", 1) - 1), J.num(a, "start", 0), J.num(a, "count", 0)));
            case "setVariable": {
                Object h = handles.get(J.num(a, "variablesReference", 1) - 1);
                Object[] f = h instanceof Object[] x ? x : frames.get(frames.size() - 1);
                Evaluator e = evaluator(f);
                String n = J.str(a, "name");
                Value v = guarded(() -> e.eval(J.str(a, "value")));
                if (h instanceof Object[]) guarded(() -> e.eval(n + " = " + J.str(a, "value")));
                else if (h instanceof ArrayReference r) r.setValue(Integer.parseInt(n.replaceAll("\\D", "")), v);
                else if (h instanceof ObjectReference o) o.setValue(o.referenceType().fieldByName(n), v);
                return J.obj("value", show(v, f), "variablesReference", ref(v));
            }
            case "evaluate": {
                Object[] f = a.has("frameId") ? frames.get(J.num(a, "frameId", 1) - 1) : frames.isEmpty() ? null : frames.get(0);
                if (f == null) throw new Evaluator.Failed("The program is running; pause it to evaluate expressions");
                Value v = guarded(() -> evaluator(f).eval(J.str(a, "expression")));
                return J.obj("result", show(v, f), "type", v == null ? "null" : v.type().name(), "variablesReference", ref(v));
            }
            case "exceptionInfo": {
                if (exception == null) return J.obj("exceptionId", "none", "breakMode", "always");
                Object[] f = frames.isEmpty() ? null : frames.get(0);
                String d = f == null ? "" : guarded(() -> { Value m = evaluator(f).call(exception, exception.referenceType(), "getMessage", List.of()); return m instanceof StringReference s ? s.value() : ""; });
                return J.obj("exceptionId", exception.referenceType().name(), "description", d, "breakMode", "always");
            }
            case "continue":
                resume();
                return J.obj("allThreadsContinued", true);
            case "next":
                step(thread(a), StepRequest.STEP_OVER);
                return null;
            case "stepIn":
                step(thread(a), StepRequest.STEP_INTO);
                return null;
            case "stepOut":
                step(thread(a), StepRequest.STEP_OUT);
                return null;
            case "pause": {
                vm.suspend();
                suspended = true;
                clear();
                ThreadReference t = vm.allThreads().stream().filter(x -> x.name().equals("main")).findFirst().orElse(vm.allThreads().get(0));
                event("stopped", J.obj("reason", "pause", "threadId", t.uniqueID(), "allThreadsStopped", true));
                return null;
            }
            case "restartFrame": {
                Object[] f = frames.get(J.num(a, "frameId", 1) - 1);
                ThreadReference t = (ThreadReference) f[0];
                t.popFrames(t.frame((int) f[1]));
                step(t, StepRequest.STEP_INTO);
                return null;
            }
            case "redefineClasses":
                return redefine(J.strs(a, "classes"));
            case "terminate":
                vm.exit(143);
                return null;
            case "disconnect":
                if (vm != null && J.bool(a, "terminateDebuggee", false)) try { vm.exit(143); } catch (VMDisconnectedException ignored) { }
                return null;
            default:
                throw new UnsupportedOperationException("Unsupported request: " + c);
        }
    }

    private void attach(String host, int port, int timeout) throws Exception {
        AttachingConnector k = Bootstrap.virtualMachineManager().attachingConnectors().stream().filter(x -> x.transport().name().equals("dt_socket") && x.name().contains("SocketAttach")).findFirst().orElseThrow();
        Map<String, Connector.Argument> args = k.defaultArguments();
        args.get("hostname").setValue(host);
        args.get("port").setValue("" + port);
        long end = System.currentTimeMillis() + timeout;
        while (true) {
            try {
                vm = k.attach(args);
                break;
            } catch (IOException e) { // the JVM may still be starting
                if (System.currentTimeMillis() > end) throw new IOException("Cannot attach to " + host + ":" + port + " (" + e.getMessage() + ")");
                Thread.sleep(100);
            }
        }
        suspended = true;
    }

    private ThreadReference thread(JsonObject a) {
        long id = a.get("threadId").getAsLong();
        return vm.allThreads().stream().filter(t -> t.uniqueID() == id).findFirst().orElseThrow(() -> new IllegalStateException("The thread has ended"));
    }

    private void clear() {
        handles.clear();
        frames.clear();
    }

    private void resume() {
        clear();
        exception = null;
        suspended = false;
        vm.resume();
    }

    // ---- breakpoints

    private List<String> classes(Path p) {
        Source s = engine.sources.get(p);
        if (s != null) return s.topLevel();
        // Library sources: the path mirrors the package.
        try {
            Lexer.Outline o = Lexer.outline(Files.readString(p), p.toString().endsWith(".groovy"));
            return o.types().stream().filter(t -> t.depth() == 0).map(t -> o.pkg().isEmpty() ? t.name() : o.pkg() + "." + t.name()).toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private JsonObject setBreakpoints(JsonObject a) {
        String path = J.str(J.sub(a, "source"), "path");
        for (EventRequest r : installed.getOrDefault(path, List.of())) vm.eventRequestManager().deleteEventRequest(r);
        installed.put(path, new ArrayList<>());
        List<JsonObject> bs = J.objs(a, "breakpoints");
        for (JsonObject b : bs) b.addProperty("line", codeLine(Path.of(path), J.num(b, "line", 1)));
        breakpoints.put(path, bs);
        JsonArray out = new JsonArray();
        for (String c : classes(Path.of(path))) {
            for (String filter : new String[] {c, c + "$*"}) {
                ClassPrepareRequest r = vm.eventRequestManager().createClassPrepareRequest();
                r.addClassFilter(filter);
                r.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
                r.enable();
                installed.get(path).add(r);
            }
            for (ReferenceType t : loaded(c)) for (JsonObject b : bs) install(path, t, b);
        }
        for (JsonObject b : bs) {
            boolean set = installed.get(path).stream().anyMatch(r -> r instanceof BreakpointRequest q && q.getProperty("bp") == b);
            out.add(J.obj("verified", true, "line", b.get("line"), "message", set ? null : "Waiting for the class to load"));
        }
        return J.obj("breakpoints", out);
    }

    private static final java.util.regex.Pattern NO_CODE = java.util.regex.Pattern.compile("\\s*(//.*|/?\\*.*|@\\w+|\\w+:(\\s*[\"'].*)?)?\\s*");

    /** Nothing executes on blank lines, comments and Spock labels: use the next line that does something. */
    private int codeLine(Path p, int line) {
        Source s = engine.sources.get(p);
        if (s == null) return line;
        for (int l = line - 1; l < s.text.lineCount(); l++) if (!NO_CODE.matcher(s.text.lineText(l)).matches()) return l + 1;
        return line;
    }

    private List<ReferenceType> loaded(String c) {
        List<ReferenceType> out = new ArrayList<>(vm.classesByName(c));
        for (ReferenceType t : vm.allClasses()) if (t.name().startsWith(c + "$")) out.add(t);
        return out;
    }

    private void install(String path, ReferenceType t, JsonObject b) {
        if (!t.isPrepared()) return;
        try {
            Set<Method> seen = new HashSet<>();
            for (Location l : t.locationsOfLine(J.num(b, "line", 0))) {
                // One line can map to several code ranges of a method; the first is enough.
                if (!seen.add(l.method())) continue;
                BreakpointRequest r = vm.eventRequestManager().createBreakpointRequest(l);
                r.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
                r.putProperty("bp", b);
                r.enable();
                installed.get(path).add(r);
            }
        } catch (AbsentInformationException | ClassNotPreparedException ignored) { }
    }

    private void exceptions() {
        if (vm == null) return;
        vm.eventRequestManager().deleteEventRequests(new ArrayList<>(vm.eventRequestManager().exceptionRequests()));
        if (!caught && !uncaught) return;
        ExceptionRequest r = vm.eventRequestManager().createExceptionRequest(null, caught, uncaught);
        r.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        if (caught) for (String x : INTERNAL) r.addClassExclusionFilter(x);
        if (caught) for (String x : NO_STEP) r.addClassExclusionFilter(x);
        r.enable();
    }

    private void step(ThreadReference t, int depth) {
        vm.eventRequestManager().deleteEventRequests(vm.eventRequestManager().stepRequests().stream().filter(s -> s.thread().equals(t)).toList());
        StepRequest r = vm.eventRequestManager().createStepRequest(t, StepRequest.STEP_LINE, depth);
        // With exclusions, stepping into a dynamic Groovy call runs through the dispatch code to the real target.
        for (String x : INTERNAL) r.addClassExclusionFilter(x);
        for (String x : NO_STEP) r.addClassExclusionFilter(x);
        r.addCountFilter(1);
        r.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        r.enable();
        resume();
    }

    private void events() {
        Thread.ofPlatform().daemon().name("jdi-events").start(() -> {
            try {
                while (true) {
                    EventSet set = vm.eventQueue().remove();
                    Stop stop = null;
                    for (Event e : set) { Stop x = event(e); if (stop == null || x != null && x.reason.equals("breakpoint")) stop = x; }
                    // Requests suspend only their own thread: after a SUSPEND_ALL event the JVM's debug agent holds back
                    // further events until everything resumes, which deadlocks evaluations that load many classes.
                    if (stop != null) vm.suspend();
                    set.resume();
                    if (stop != null) stopped(stop);
                }
            } catch (InterruptedException | VMDisconnectedException e) {
                event("terminated", null);
            } catch (RuntimeException e) {
                Log.warn("jdi", e);
                event("terminated", null);
            }
        });
        suspended = false;
        vm.resume();
    }

    private record Stop(String reason, ThreadReference thread, String text) { }

    /** Non-null when the program should stop here. */
    private Stop event(Event e) {
        switch (e) {
            case ClassPrepareEvent c -> breakpoints.forEach((p, bs) -> {
                for (String n : classes(Path.of(p))) if (c.referenceType().name().equals(n) || c.referenceType().name().startsWith(n + "$")) for (JsonObject b : bs) install(p, c.referenceType(), b);
            });
            case BreakpointEvent b -> {
                if (evaluating) return null;
                JsonObject q = (JsonObject) b.request().getProperty("bp");
                Object[] f = {b.thread(), 0};
                String cond = J.str(q, "condition"), hit = J.str(q, "hitCondition"), log = J.str(q, "logMessage");
                try {
                    if (cond != null && !cond.isBlank() && !Evaluator.truth(guarded(() -> evaluator(f).eval(cond)))) return null;
                } catch (Exception x) {
                    event("output", J.obj("category", "console", "output", "Breakpoint condition failed: " + x.getMessage() + "\n"));
                }
                int n = hits.merge(b.request(), 1, Integer::sum);
                if (hit != null && !hit.isBlank()) {
                    String h = hit.strip();
                    int k = Integer.parseInt(h.replaceAll("\\D", "0"));
                    if (h.startsWith("%") ? n % k != 0 : h.startsWith(">") ? n <= k : n < k) return null;
                }
                if (log != null && !log.isBlank()) {
                    String text = java.util.regex.Pattern.compile("\\{([^}]*)}").matcher(log).replaceAll(m -> {
                        try {
                            return java.util.regex.Matcher.quoteReplacement(guarded(() -> { Evaluator ev = evaluator(f); return ev.string(ev.eval(m.group(1))); }));
                        } catch (Exception x) {
                            return java.util.regex.Matcher.quoteReplacement("<" + x.getMessage() + ">");
                        }
                    });
                    event("output", J.obj("category", "console", "output", text + "\n"));
                    return null;
                }
                return new Stop("breakpoint", b.thread(), null);
            }
            case StepEvent s -> {
                vm.eventRequestManager().deleteEventRequest(s.request());
                return new Stop("step", s.thread(), null);
            }
            case ExceptionEvent x -> {
                if (evaluating) return null;
                exception = x.exception();
                return new Stop("exception", x.thread(), x.exception().referenceType().name());
            }
            case VMDeathEvent d -> event("terminated", null);
            default -> { }
        }
        return null;
    }

    private void stopped(Stop s) {
        clear();
        suspended = true;
        event("stopped", J.obj("reason", s.reason, "threadId", s.thread.uniqueID(), "allThreadsStopped", true, "text", s.text));
    }

    // ---- inspection

    private static boolean internal(String cls) {
        for (String p : INTERNAL) if (cls.startsWith(p.substring(0, p.length() - 1))) return true;
        return false;
    }

    private JsonObject stack(ThreadReference t, int start, int levels) throws IncompatibleThreadStateException {
        List<StackFrame> all = t.frames();
        JsonArray out = new JsonArray();
        int total = 0;
        for (int i = 0; i < all.size(); i++) {
            Location l = all.get(i).location();
            String cls = l.declaringType().name();
            if (!showInternal && i > 0 && internal(cls)) continue;
            if (!showInternal && l.lineNumber() < 0 && i > 0) continue; // synthetic bridge
            if (total++ < start || levels > 0 && out.size() >= levels) continue;
            frames.add(new Object[] {t, i});
            Path p = path(cls);
            String m = l.method().name();
            out.add(J.obj("id", frames.size(), "name", frameName(l.declaringType(), m), "line", Math.max(0, l.lineNumber()), "column", 1,
                    "source", p == null ? J.obj("name", cls) : J.obj("name", p.getFileName().toString(), "path", p.toString()), "presentationHint", p == null || engine.library.contains(p) ? "subtle" : "normal"));
        }
        return J.obj("stackFrames", out, "totalFrames", total);
    }

    /** Readable names for Spock features and closures. */
    private static String frameName(ReferenceType t, String m) {
        String cls = t.name().substring(t.name().lastIndexOf('.') + 1);
        if (m.startsWith("$spock_feature_")) {
            return cls + "." + m.replaceFirst("^\\$spock_feature_(\\d+)_(\\d+).*", "feature #$2") ;
        }
        if (m.equals("doCall") && cls.contains("closure")) return cls.replaceAll("\\$_.*", "") + ".{closure}";
        return cls.replaceAll("\\$_.*_closure.*", "") + "." + m;
    }

    private Path path(String cls) {
        Source s = engine.sources.type(null, cls);
        if (s != null) return s.path;
        for (Project.Module m : engine.project.modules) {
            int d = cls.indexOf('$');
            String top = d > 0 ? cls.substring(0, d) : cls;
            if (top.startsWith("java.") || m.test.jars().stream().anyMatch(j -> engine.library.classes(j).contains(top))) return engine.library.source(m.test, cls);
        }
        return null;
    }

    private Evaluator evaluator(Object[] f) {
        ThreadReference t = (ThreadReference) f[0];
        List<String> pk = new ArrayList<>();
        try {
            String cls = t.frame((int) f[1]).location().declaringType().name();
            if (cls.contains(".")) pk.add(cls.substring(0, cls.lastIndexOf('.')));
            Source s = engine.sources.type(null, cls);
            if (s != null) for (Imports.Import i : new Imports(s.text, s.groovy, s.pkg()).list) if (!i.isStatic()) pk.add(i.name());
        } catch (IncompatibleThreadStateException ignored) { }
        return new Evaluator(t, (int) f[1], pk);
    }

    private interface Work<T> { T run() throws Exception; }

    /** Breakpoints hit by evaluated code must not stop the session. */
    private synchronized <T> T guarded(Work<T> w) throws Exception {
        evaluating = true;
        try { return w.run(); } finally { evaluating = false; }
    }

    private int ref(Object v) {
        if (v instanceof ObjectReference o && !(v instanceof StringReference) && !simple(o)) { handles.add(v); return handles.size(); }
        return 0;
    }

    private static final Set<String> SIMPLE = Set.of("java.lang.Integer", "java.lang.Long", "java.lang.Boolean", "java.lang.Double", "java.lang.Float", "java.lang.Character", "java.lang.Byte", "java.lang.Short", "java.math.BigDecimal", "java.math.BigInteger", "java.util.UUID", "java.util.Optional", "java.net.URI", "java.io.File");

    private static boolean simple(ObjectReference o) { return SIMPLE.contains(o.referenceType().name()) || o.referenceType().name().startsWith("java.time."); }

    private static boolean is(ObjectReference o, String iface) { return o.referenceType() instanceof ClassType c && c.allInterfaces().stream().anyMatch(i -> i.name().equals(iface)); }

    private String show(Value v, Object[] f) {
        try {
            if (v == null) return "null";
            if (v instanceof StringReference s) { String x = s.value(); return "\"" + (x.length() > 2000 ? x.substring(0, 2000) + "…" : x) + "\""; }
            if (v instanceof CharValue c) return "'" + c.value() + "'";
            if (v instanceof ArrayReference a) return a.type().name().replaceFirst("\\[]", "[" + a.length() + "]");
            if (!(v instanceof ObjectReference o)) return v.toString();
            String n = o.referenceType().name(), sn = n.substring(n.lastIndexOf('.') + 1);
            boolean en = o.referenceType() instanceof ClassType c && c.isEnum();
            if (f == null) return sn + "@" + o.uniqueID();
            if (simple(o) || en || n.equals("org.codehaus.groovy.runtime.GStringImpl")) return guarded(() -> evaluator(f).string(o));
            if (is(o, "java.util.Collection") || is(o, "java.util.Map")) return sn + " size=" + guarded(() -> evaluator(f).call(o, o.referenceType(), "size", List.of()));
            // A custom toString() says more than an identity.
            Method ts = o.referenceType() instanceof ClassType c ? c.concreteMethodByName("toString", "()Ljava/lang/String;") : null;
            if (ts != null && !ts.declaringType().name().equals("java.lang.Object") && !n.startsWith("java.lang.Thread")) { String x = guarded(() -> evaluator(f).string(o)); return x.length() > 300 ? x.substring(0, 300) + "…" : x; }
            return sn + "@" + o.uniqueID();
        } catch (Exception e) {
            return v.type().name() + " (" + e.getMessage() + ")";
        }
    }

    private JsonObject scopes(int id) {
        Object[] f = frames.get(id - 1);
        handles.add(f);
        JsonArray out = new JsonArray();
        out.add(J.obj("name", "Locals", "presentationHint", "locals", "variablesReference", handles.size(), "expensive", false));
        return J.obj("scopes", out);
    }

    private JsonObject variable(String n, Value v, Object[] f, String type) {
        Value u = Evaluator.unwrap(v);
        return J.obj("name", n, "value", show(u, f), "type", u == null ? type : u.type().name(), "variablesReference", ref(u), "evaluateName", n.matches("[\\w$]+") ? n : null);
    }

    private JsonArray variables(Object h, int start, int count) throws Exception {
        JsonArray out = new JsonArray();
        Object[] f = h instanceof Object[] x ? x : frames.isEmpty() ? null : frames.get(0);
        if (h instanceof Object[]) {
            ThreadReference t = (ThreadReference) f[0];
            StackFrame fr = t.frame((int) f[1]);
            if (exception != null && (int) f[1] == 0) out.add(variable("exception", exception, f, ""));
            ObjectReference self = fr.thisObject();
            Map<String, Value> vals = new LinkedHashMap<>();
            Map<String, String> types = new HashMap<>();
            if (self != null && !Evaluator.isClosure(self.referenceType())) vals.put("this", self);
            if (self != null && Evaluator.isClosure(self.referenceType())) { // captured variables are fields of the closure
                for (Field x : self.referenceType().fields()) if (!x.isStatic() && !x.name().contains("$")) vals.put(x.name(), self.getValue(x));
                ObjectReference o = self;
                while (o != null && Evaluator.isClosure(o.referenceType())) o = Evaluator.outer(o);
                if (o != null) vals.put("this", o);
            }
            try {
                for (LocalVariable v : fr.visibleVariables()) if (!v.name().contains("$")) { vals.put(v.name(), fr.getValue(v)); types.put(v.name(), v.typeName()); }
            } catch (AbsentInformationException e) {
                List<Value> as = fr.getArgumentValues();
                for (int i = 0; i < as.size(); i++) vals.put("arg" + i, as.get(i));
            }
            vals.forEach((k, v) -> out.add(variable(k, v, f, types.getOrDefault(k, ""))));
            return out;
        }
        if (h instanceof ArrayReference a) {
            int n = Math.min(count > 0 ? count : 200, a.length() - start);
            if (n > 0) { int i = start; for (Value v : a.getValues(start, n)) out.add(variable("[" + i++ + "]", v, f, "")); }
            return out;
        }
        ObjectReference o = (ObjectReference) h;
        if (f != null && is(o, "java.util.Map") && guarded(() -> { Evaluator ev = evaluator(f); return ev.call((ObjectReference) ev.call(o, o.referenceType(), "entrySet", List.of()), ((ObjectReference) ev.call(o, o.referenceType(), "entrySet", List.of())).referenceType(), "toArray", List.of()); }) instanceof ArrayReference es) {
            for (Value e : es.getValues(0, Math.min(200, es.length()))) {
                ObjectReference en = (ObjectReference) e;
                Value k = guarded(() -> evaluator(f).call(en, en.referenceType(), "getKey", List.of())), v = guarded(() -> evaluator(f).call(en, en.referenceType(), "getValue", List.of()));
                JsonObject j = variable(show(k, f), v, f, "");
                j.remove("evaluateName");
                out.add(j);
            }
            return out;
        }
        if (f != null && is(o, "java.util.Collection") && guarded(() -> evaluator(f).call(o, o.referenceType(), "toArray", List.of())) instanceof ArrayReference es) {
            for (int i = 0; i < Math.min(200, es.length()); i++) out.add(variable("[" + i + "]", es.getValue(i), f, ""));
            return out;
        }
        for (Field x : o.referenceType().allFields()) {
            if (x.name().contains("$") || x.name().equals("metaClass") || x.isSynthetic()) continue;
            if (x.isStatic() && x.isFinal()) continue;
            out.add(variable(x.name(), o.getValue(x), f, x.typeName()));
        }
        return out;
    }

    /** Hot swap from the output directories. */
    private JsonObject redefine(List<String> tops) throws IOException {
        Map<ReferenceType, byte[]> m = new HashMap<>();
        for (String c : tops) for (ReferenceType t : loaded(c)) {
            String rel = t.name().replace('.', '/') + ".class";
            for (Project.Module x : engine.project.modules) for (Path d : List.of(x.classes, x.testClasses)) if (Files.exists(d.resolve(rel))) m.put(t, Files.readAllBytes(d.resolve(rel)));
        }
        if (m.isEmpty()) return J.obj("redefined", 0);
        try {
            vm.redefineClasses(m);
        } catch (UnsupportedOperationException | LinkageError e) {
            throw new IOException("The JVM can only swap changed method bodies: " + e.getMessage());
        }
        for (String p : new ArrayList<>(breakpoints.keySet())) setBreakpoints(J.obj("source", J.obj("path", p), "breakpoints", breakpoints.get(p)));
        return J.obj("redefined", m.size());
    }
}
