package dev.mcmcp.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.function.Function;

public record McpTool(
        String name,
        String description,
        JsonObject inputSchema,
        Function<JsonObject, JsonElement> handler
) {
    public JsonObject toDescriptor() {
        JsonObject obj = new JsonObject();
        obj.addProperty("name", name);
        obj.addProperty("description", description);
        obj.add("inputSchema", inputSchema);
        return obj;
    }
}