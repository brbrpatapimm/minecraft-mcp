package dev.mcmcp.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.Map;

public final class JsonUtil {
    public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();
    public static final Gson COMPACT_GSON = new GsonBuilder().disableHtmlEscaping().create();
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

    public static long getLong(JsonObject obj, String key, long def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsLong();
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

    public static JsonObject vec3(Vec3 v) {
        JsonObject o = new JsonObject();
        o.addProperty("x", round3(v.x));
        o.addProperty("y", round3(v.y));
        o.addProperty("z", round3(v.z));
        return o;
    }

    public static JsonObject blockPos(BlockPos pos) {
        JsonObject o = new JsonObject();
        o.addProperty("x", pos.getX());
        o.addProperty("y", pos.getY());
        o.addProperty("z", pos.getZ());
        return o;
    }

    public static JsonObject aabb(AABB box) {
        JsonObject o = new JsonObject();
        o.addProperty("minX", round3(box.minX));
        o.addProperty("minY", round3(box.minY));
        o.addProperty("minZ", round3(box.minZ));
        o.addProperty("maxX", round3(box.maxX));
        o.addProperty("maxY", round3(box.maxY));
        o.addProperty("maxZ", round3(box.maxZ));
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

    public static JsonObject enumProp(String description, String... values) {
        JsonObject p = new JsonObject();
        p.addProperty("type", "string");
        p.addProperty("description", description);
        JsonArray arr = new JsonArray();
        for (String v : values) arr.add(v);
        p.add("enum", arr);
        return p;
    }

    public static JsonObject arrayProp(String description, JsonObject itemsSchema) {
        JsonObject p = new JsonObject();
        p.addProperty("type", "array");
        p.addProperty("description", description);
        p.add("items", itemsSchema);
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

    public static JsonObject error(String message, String hint) {
        JsonObject o = error(message);
        if (hint != null && !hint.isBlank()) o.addProperty("hint", hint);
        return o;
    }

    public static JsonObject errorWithCode(String errorCode, String message) {
        return errorWithCode(errorCode, message, null);
    }

    public static JsonObject errorWithCode(String errorCode, String message, String hint) {
        JsonObject o = error(message, hint);
        if (errorCode != null && !errorCode.isBlank()) {
            o.addProperty("errorCode", errorCode);
        }
        return o;
    }

    public static String truncate(String s, int maxLen) {
        if (s == null) return "";
        if (s.length() <= maxLen) return s;
        return s.substring(0, maxLen) + "...(truncated " + (s.length() - maxLen) + " chars)";
    }
}