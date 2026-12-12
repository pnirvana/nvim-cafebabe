package cafebabe;

import com.google.gson.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** JSON-RPC 2.0 over Content-Length framed streams. */
public final class Rpc {
    public static final class RpcError extends RuntimeException {
        final int code;
        public RpcError(int code, String message) { super(message); this.code = code; }
    }

    private final InputStream in;
    private final OutputStream out;
    private final AtomicInteger ids = new AtomicInteger();
    private final Map<Integer, CompletableFuture<JsonElement>> pending = new ConcurrentHashMap<>();

    public Rpc(InputStream in, OutputStream out) {
        this.in = new BufferedInputStream(in);
        this.out = new BufferedOutputStream(out);
    }

    /** Reads the next message, routing responses to their futures. Returns null at end of stream. */
    public JsonObject read() throws IOException {
        while (true) {
            int length = -1;
            for (String h; !(h = header()).isEmpty(); ) {
                if (h == END) return null;
                if (h.regionMatches(true, 0, "Content-Length:", 0, 15)) length = Integer.parseInt(h.substring(15).trim());
            }
            if (length < 0) continue;
            byte[] body = in.readNBytes(length);
            if (body.length < length) return null;
            JsonObject m = JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
            if (m.has("method") || !m.has("id")) return m;
            CompletableFuture<JsonElement> f = pending.remove(m.get("id").getAsInt());
            if (f == null) continue;
            if (m.has("error")) f.completeExceptionally(new IOException(m.get("error").toString()));
            else f.complete(m.get("result"));
        }
    }

    private static final String END = new String("eof");

    private String header() throws IOException {
        StringBuilder sb = new StringBuilder();
        for (int c; (c = in.read()) != '\n'; ) {
            if (c < 0) return END;
            if (c != '\r') sb.append((char) c);
        }
        return sb.toString();
    }

    public void send(JsonObject m) {
        m.addProperty("jsonrpc", "2.0");
        byte[] body = new GsonBuilder().serializeNulls().disableHtmlEscaping().create().toJson(m).getBytes(StandardCharsets.UTF_8);
        synchronized (out) {
            try {
                out.write(("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(body);
                out.flush();
            } catch (IOException e) {
                System.exit(0); // editor is gone
            }
        }
    }

    public void notify(String method, Object params) { send(J.obj("method", method, "params", params)); }

    public CompletableFuture<JsonElement> request(String method, Object params) {
        int id = ids.incrementAndGet();
        CompletableFuture<JsonElement> f = new CompletableFuture<>();
        pending.put(id, f);
        send(J.obj("id", id, "method", method, "params", params));
        return f;
    }

    public void reply(JsonElement id, Object result) {
        JsonObject m = new JsonObject();
        m.add("id", id);
        m.add("result", J.el(result));
        send(m);
    }

    public void fail(JsonElement id, int code, String message) {
        send(J.obj("id", id, "error", J.obj("code", code, "message", String.valueOf(message))));
    }
}
