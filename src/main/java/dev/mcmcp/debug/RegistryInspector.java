package dev.mcmcp.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.core.JsonUtil;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Inspects Minecraft BuiltInRegistries (blocks, items, entities, effects, sounds, particles, menus, etc.)
 * with namespace and substring filtering for rapid modpack & server reverse engineering.
 */
public final class RegistryInspector {

    public JsonObject listRegistry(JsonObject args) {
                String registryName = JsonUtil.getString(args, "registry", "list").toLowerCase(Locale.ROOT).trim();
        if (registryName.startsWith("minecraft:")) {
            registryName = registryName.substring("minecraft:".length());
        }
        String namespace = JsonUtil.getString(args, "namespace", "").toLowerCase(Locale.ROOT).trim();
        String query = JsonUtil.getString(args, "query", "").toLowerCase(Locale.ROOT).trim();
        int limit = Math.max(1, Math.min(JsonUtil.getInt(args, "limit", 100), 500));

        Map<String, Registry<?>> map = new LinkedHashMap<>();
        map.put("block", BuiltInRegistries.BLOCK);
        map.put("item", BuiltInRegistries.ITEM);
        map.put("entity_type", BuiltInRegistries.ENTITY_TYPE);
        map.put("mob_effect", BuiltInRegistries.MOB_EFFECT);
        map.put("sound_event", BuiltInRegistries.SOUND_EVENT);
        map.put("particle_type", BuiltInRegistries.PARTICLE_TYPE);
        map.put("menu", BuiltInRegistries.MENU);
        map.put("block_entity_type", BuiltInRegistries.BLOCK_ENTITY_TYPE);
        map.put("fluid", BuiltInRegistries.FLUID);
        map.put("attribute", BuiltInRegistries.ATTRIBUTE);

        if ("list".equals(registryName) || registryName.isEmpty()) {
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            JsonObject counts = new JsonObject();
            for (Map.Entry<String, Registry<?>> e : map.entrySet()) {
                counts.addProperty(e.getKey(), e.getValue().size());
            }
            res.add("registries", counts);
            return res;
        }

        Registry<?> target = map.get(registryName);
        if (target == null) {
            return JsonUtil.error(
                    "Unknown registry: '" + registryName + "'.",
                    "Valid registries: list, " + String.join(", ", map.keySet())
            );
        }

        List<String> ids = new ArrayList<>();
        for (Identifier id : target.keySet()) {
            if (!namespace.isEmpty() && !id.getNamespace().toLowerCase(Locale.ROOT).equals(namespace)) continue;
            String full = id.toString();
            if (!query.isEmpty() && !full.toLowerCase(Locale.ROOT).contains(query)) continue;
            ids.add(full);
        }
        ids.sort(Comparator.naturalOrder());

        JsonArray arr = new JsonArray();
        int cap = Math.min(ids.size(), limit);
        for (int i = 0; i < cap; i++) {
            arr.add(ids.get(i));
        }

        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("registry", registryName);
        res.addProperty("totalInRegistry", target.size());
        res.addProperty("matched", ids.size());
        res.addProperty("returned", arr.size());
        res.add("ids", arr);
        return res;
    }
}