package cafebabe;

import com.google.gson.*;

import java.util.*;
import java.util.function.Function;

/** Small JSON helpers over Gson's tree model. */
public final class J {
    public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    public static JsonObject obj(Object... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < kv.length; i += 2) if (kv[i + 1] != null) o.add((String) kv[i], el(kv[i + 1]));
        return o;
    }

    public static JsonArray arr(Iterable<?> items) {
        JsonArray a = new JsonArray();
        for (Object o : items) a.add(el(o));
        return a;
    }

    public static <T> JsonArray arr(Iterable<T> items, Function<T, ?> f) {
        JsonArray a = new JsonArray();
        for (T o : items) a.add(el(f.apply(o)));
        return a;
    }

    public static JsonElement el(Object o) {
        return switch (o) {
            case null -> JsonNull.INSTANCE;
            case JsonElement e -> e;
            case String s -> new JsonPrimitive(s);
            case Number n -> new JsonPrimitive(n);
            case Boolean b -> new JsonPrimitive(b);
            case Map<?, ?> m -> {
                JsonObject r = new JsonObject();
                m.forEach((k, v) -> r.add(k.toString(), el(v)));
                yield r;
            }
            case Iterable<?> i -> arr(i);
            default -> new JsonPrimitive(o.toString());
        };
    }

    public static String str(JsonObject o, String k) {
        JsonElement e = o == null ? null : o.get(k);
        return e == null || e.isJsonNull() ? null : e.getAsString();
    }

    public static String str(JsonObject o, String k, String dflt) {
        String s = str(o, k);
        return s == null ? dflt : s;
    }

    public static int num(JsonObject o, String k, int dflt) {
        JsonElement e = o == null ? null : o.get(k);
        return e == null || e.isJsonNull() ? dflt : e.getAsInt();
    }

    public static boolean bool(JsonObject o, String k, boolean dflt) {
        JsonElement e = o == null ? null : o.get(k);
        return e == null || e.isJsonNull() ? dflt : e.getAsBoolean();
    }

    public static JsonObject sub(JsonObject o, String k) {
        JsonElement e = o == null ? null : o.get(k);
        return e != null && e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
    }

    public static List<JsonObject> objs(JsonObject o, String k) {
        List<JsonObject> out = new ArrayList<>();
        JsonElement e = o == null ? null : o.get(k);
        if (e != null && e.isJsonArray()) for (JsonElement x : e.getAsJsonArray()) if (x.isJsonObject()) out.add(x.getAsJsonObject());
        return out;
    }

    public static List<String> strs(JsonObject o, String k) {
        List<String> out = new ArrayList<>();
        JsonElement e = o == null ? null : o.get(k);
        if (e != null && e.isJsonArray()) for (JsonElement x : e.getAsJsonArray()) if (x.isJsonPrimitive()) out.add(x.getAsString());
        return out;
    }

    public static Map<String, String> map(JsonObject o, String k) {
        Map<String, String> out = new LinkedHashMap<>();
        for (var e : sub(o, k).entrySet()) if (e.getValue().isJsonPrimitive()) out.put(e.getKey(), e.getValue().getAsString());
        return out;
    }
}
