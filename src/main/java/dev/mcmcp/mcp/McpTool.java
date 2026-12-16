package dev.mcmcp.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.mcmcp.core.SafetyGuard;

import java.util.function.Function;

public record McpTool(
        String name,
        String description,
        JsonObject inputSchema,
        Function<JsonObject, JsonElement> handler,
        Annotations annotations,
        Function<JsonObject, SafetyGuard.AccessLevel> accessClassifier
) {
    public record Annotations(
            boolean readOnlyHint,
            boolean destructiveHint,
            boolean idempotentHint,
            boolean openWorldHint
    ) {
        public static final Annotations READ_ONLY = new Annotations(true, false, true, false);
        public static final Annotations LOCAL_STATE = new Annotations(false, false, true, false);
        public static final Annotations WORLD_ACTION = new Annotations(false, true, false, true);
        public static final Annotations SCRIPT_ACTION = new Annotations(false, true, false, false);

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("readOnlyHint", readOnlyHint);
            o.addProperty("destructiveHint", destructiveHint);
            o.addProperty("idempotentHint", idempotentHint);
            o.addProperty("openWorldHint", openWorldHint);
            return o;
        }
    }

    public McpTool(
            String name,
            String description,
            JsonObject inputSchema,
            Function<JsonObject, JsonElement> handler
    ) {
        this(name, description, inputSchema, handler, Annotations.READ_ONLY, defaultClassifier(Annotations.READ_ONLY));
    }

    public McpTool(
            String name,
            String description,
            JsonObject inputSchema,
            Function<JsonObject, JsonElement> handler,
            Annotations annotations
    ) {
        this(name, description, inputSchema, handler, annotations, defaultClassifier(annotations));
    }

    public SafetyGuard.AccessLevel classifyAccess(JsonObject args) {
        if (accessClassifier != null) {
            SafetyGuard.AccessLevel level = accessClassifier.apply(args != null ? args : new JsonObject());
            if (level != null) return level;
        }
        return (annotations == null || annotations.readOnlyHint())
                ? SafetyGuard.AccessLevel.READ_ONLY
                : SafetyGuard.AccessLevel.MUTATING;
    }

    private static Function<JsonObject, SafetyGuard.AccessLevel> defaultClassifier(Annotations annotations) {
        SafetyGuard.AccessLevel fixed = (annotations == null || annotations.readOnlyHint())
                ? SafetyGuard.AccessLevel.READ_ONLY
                : SafetyGuard.AccessLevel.MUTATING;
        return args -> fixed;
    }

    public JsonObject toDescriptor() {
        JsonObject obj = new JsonObject();
        obj.addProperty("name", name);
        obj.addProperty("description", description);
        obj.add("inputSchema", inputSchema);
        if (annotations != null) {
            obj.add("annotations", annotations.toJson());
        }
        return obj;
    }
}