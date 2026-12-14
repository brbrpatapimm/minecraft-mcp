package dev.mcmcp.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.Map;
import net.minecraft.class_2338;
import net.minecraft.class_238;
import net.minecraft.class_243;

public final class JsonUtil {
    public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();
    public static final Gson PRETTY_GSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();

    private JsonUtil() {}

    public static JsonObject parseObject(String json) {
        JsonElement el = JsonParser.parseString(json);
        return el != null && el.isJsonObject() ? el.getAsJsonObject() : new JsonObject();
    }

    public static String getString(JsonObject obj, String key, String def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsString();
        } catch (Exception e) {
            return def;
        }
    }

    public static int getInt(JsonObject obj, String key, int def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsInt();
        } catch (Exception e) {
            return def;
        }
    }

    public static double getDouble(JsonObject obj, String key, double def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsDouble();
        } catch (Exception e) {
            return def;
        }
    }

    public static float getFloat(JsonObject obj, String key, float def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsFloat();
        } catch (Exception e) {
            return def;
        }
    }

    public static boolean getBool(JsonObject obj, String key, boolean def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsBoolean();
        } catch (Exception e) {
            return def;
        }
    }

    public static JsonObject vec3(class_243 v) {
        JsonObject o = new JsonObject();
        o.addProperty("x", round3(v.field_1352));
        o.addProperty("y", round3(v.field_1351));
        o.addProperty("z", round3(v.field_1350));
        return o;
    }

    public static JsonObject blockPos(class_2338 pos) {
        JsonObject o = new JsonObject();
        o.addProperty("x", pos.method_10263());
        o.addProperty("y", pos.method_10264());
        o.addProperty("z", pos.method_10260());
        return o;
    }

    public static JsonObject aabb(class_238 box) {
        JsonObject o = new JsonObject();
        o.addProperty("minX", round3(box.field_1323));
        o.addProperty("minY", round3(box.field_1322));
        o.addProperty("minZ", round3(box.field_1321));
        o.addProperty("maxX", round3(box.field_1320));
        o.addProperty("maxY", round3(box.field_1325));
        o.addProperty("maxZ", round3(box.field_1324));
        return o;
    }

    public static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    public static JsonObject schema(Map<String, JsonObject> props, String... required) {
        JsonObject root = new JsonObject();
        root.addProperty("type", "object");
        JsonObject properties = new JsonObject();
        for (Map.Entry<String, JsonObject> e : props.entrySet()) {
            properties.add(e.getKey(), e.getValue());
        }
        root.add("properties", properties);
        if (required != null && required.length > 0) {
            JsonArray req = new JsonArray();
            for (String r : required) req.add(r);
            root.add("required", req);
        }
        return root;
    }

    public static JsonObject prop(String type, String description) {
        JsonObject p = new JsonObject();
        p.addProperty("type", type);
        p.addProperty("description", description);
        return p;
    }

    public static JsonObject ok(String message) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        o.addProperty("message", message);
        return o;
    }

    public static JsonObject error(String message) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("error", message);
        return o;
    }

    public static String truncate(String s, int maxLen) {
        if (s == null) return "";
        if (s.length() <= maxLen) return s;
        return s.substring(0, maxLen) + "...(truncated " + (s.length() - maxLen) + " chars)";
    }
}