package dev.mcmcp.scan;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.MainThreadDispatcher;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.class_1293;
import net.minecraft.class_1297;
import net.minecraft.class_1309;
import net.minecraft.class_1542;
import net.minecraft.class_1657;
import net.minecraft.class_1661;
import net.minecraft.class_1675;
import net.minecraft.class_1799;
import net.minecraft.class_1944;
import net.minecraft.class_1959;
import net.minecraft.class_2338;
import net.minecraft.class_238;
import net.minecraft.class_239;
import net.minecraft.class_243;
import net.minecraft.class_2487;
import net.minecraft.class_2586;
import net.minecraft.class_2680;
import net.minecraft.class_2769;
import net.minecraft.class_2818;
import net.minecraft.class_310;
import net.minecraft.class_3959;
import net.minecraft.class_3965;
import net.minecraft.class_3966;
import net.minecraft.class_634;
import net.minecraft.class_638;
import net.minecraft.class_640;
import net.minecraft.class_642;
import net.minecraft.class_6880;
import net.minecraft.class_746;
import net.minecraft.class_7923;

public final class WorldScanner {
    private final MainThreadDispatcher dispatcher;

    public WorldScanner(MainThreadDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    public JsonObject scanEntities(JsonObject args) {
        double radius = Math.min(256.0, Math.max(1.0, JsonUtil.getDouble(args, "radius", 32.0)));
        String typeFilter = JsonUtil.getString(args, "type", "").toLowerCase(Locale.ROOT);
        String nameFilter = JsonUtil.getString(args, "name", "").toLowerCase(Locale.ROOT);
        int maxResults = Math.min(500, Math.max(1, JsonUtil.getInt(args, "maxResults", 100)));
        boolean includePlayer = JsonUtil.getBool(args, "includeSelf", false);

        return dispatcher.call(() -> {
            class_310 mc = class_310.method_1551();
            class_638 level = mc.field_1687;
            class_746 player = mc.field_1724;
            if (level == null || player == null) {
                return JsonUtil.error("Not in a world (level or player is null).");
            }

            class_243 origin = player.method_73189();
            double radiusSq = radius * radius;

            List<EntityDist> matches = new ArrayList<>();
            for (class_1297 entity : level.method_18112()) {
                if (!includePlayer && entity == player) continue;
                double distSq = entity.method_73189().method_1025(origin);
                if (distSq > radiusSq) continue;

                String typeId = String.valueOf(class_7923.field_41177.method_10221(entity.method_5864()));
                if (!typeFilter.isEmpty() && !typeId.toLowerCase(Locale.ROOT).contains(typeFilter)) continue;

                String displayName = entity.method_5476() != null ? entity.method_5476().getString() : entity.method_5477().getString();
                if (!nameFilter.isEmpty() && !displayName.toLowerCase(Locale.ROOT).contains(nameFilter)) continue;

                matches.add(new EntityDist(entity, Math.sqrt(distSq), typeId, displayName));
            }

            matches.sort(Comparator.comparingDouble(EntityDist::distance));
            int totalMatched = matches.size();
            int limit = Math.min(totalMatched, maxResults);

            JsonArray arr = new JsonArray();
            for (int i = 0; i < limit; i++) {
                EntityDist ed = matches.get(i);
                arr.add(serializeEntity(ed.entity(), ed.distance(), ed.typeId(), ed.displayName()));
            }

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("radius", radius);
            res.addProperty("totalMatched", totalMatched);
            res.addProperty("returned", limit);
            res.add("entities", arr);
            return res;
        });
    }

    public JsonObject scanBlocks(JsonObject args) {
        int radius = Math.min(48, Math.max(1, JsonUtil.getInt(args, "radius", 12)));
        String blockFilter = JsonUtil.getString(args, "block", "").toLowerCase(Locale.ROOT);
        boolean onlyBlockEntities = JsonUtil.getBool(args, "onlyBlockEntities", false);
        boolean includeAir = JsonUtil.getBool(args, "includeAir", false);
        int maxResults = Math.min(1000, Math.max(1, JsonUtil.getInt(args, "maxResults", 150)));
        boolean hasCenter = args.has("x") && args.has("y") && args.has("z");

        return dispatcher.call(() -> {
            class_310 mc = class_310.method_1551();
            class_638 level = mc.field_1687;
            class_746 player = mc.field_1724;
            if (level == null || player == null) {
                return JsonUtil.error("Not in a world.");
            }

            class_2338 center = hasCenter
                    ? new class_2338(JsonUtil.getInt(args, "x", 0), JsonUtil.getInt(args, "y", 0), JsonUtil.getInt(args, "z", 0))
                    : player.method_24515();

            JsonArray blocks = new JsonArray();
            Map<String, Integer> counts = new HashMap<>();
            int scanned = 0;
            int matched = 0;

            if (onlyBlockEntities) {
                int minChunkX = (center.method_10263() - radius) >> 4;
                int maxChunkX = (center.method_10263() + radius) >> 4;
                int minChunkZ = (center.method_10260() - radius) >> 4;
                int maxChunkZ = (center.method_10260() + radius) >> 4;
                double radiusSq = (double) radius * radius;

                for (int cx = minChunkX; cx <= maxChunkX; cx++) {
                    for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                        class_2818 chunk = level.method_2935().method_21730(cx, cz);
                        if (chunk == null) continue;
                        for (Map.Entry<class_2338, class_2586> entry : chunk.method_12214().entrySet()) {
                            class_2338 pos = entry.getKey();
                            if (pos.method_10262(center) > radiusSq) continue;
                            scanned++;
                            class_2680 state = level.method_8320(pos);
                            String blockId = String.valueOf(class_7923.field_41175.method_10221(state.method_26204()));
                            if (!blockFilter.isEmpty() && !blockId.toLowerCase(Locale.ROOT).contains(blockFilter)) continue;

                            matched++;
                            counts.merge(blockId, 1, Integer::sum);
                            if (blocks.size() < maxResults) {
                                blocks.add(serializeBlock(level, pos, state, entry.getValue(), true));
                            }
                        }
                    }
                }
            } else {
                class_2338.class_2339 cursor = new class_2338.class_2339();
                int minY = Math.max(level.method_31607(), center.method_10264() - radius);
                int maxY = Math.min(level.method_31600() - 1, center.method_10264() + radius);

                for (int dx = -radius; dx <= radius; dx++) {
                    for (int dz = -radius; dz <= radius; dz++) {
                        int x = center.method_10263() + dx;
                        int z = center.method_10260() + dz;
                        if (level.method_2935().method_21730(x >> 4, z >> 4) == null) continue;
                        for (int y = minY; y <= maxY; y++) {
                            cursor.method_10103(x, y, z);
                            class_2680 state = level.method_8320(cursor);
                            scanned++;
                            if (!includeAir && state.method_26215()) continue;
                            String blockId = String.valueOf(class_7923.field_41175.method_10221(state.method_26204()));
                            if (!blockFilter.isEmpty() && !blockId.toLowerCase(Locale.ROOT).contains(blockFilter)) continue;

                            matched++;
                            counts.merge(blockId, 1, Integer::sum);
                            if (blocks.size() < maxResults) {
                                class_2338 imm = cursor.method_10062();
                                class_2586 be = state.method_31709() ? level.method_8321(imm) : null;
                                blocks.add(serializeBlock(level, imm, state, be, be != null));
                            }
                        }
                    }
                }
            }

            JsonObject summary = new JsonObject();
            counts.entrySet().stream()
                    .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                    .limit(30)
                    .forEach(e -> summary.addProperty(e.getKey(), e.getValue()));

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.add("center", JsonUtil.blockPos(center));
            res.addProperty("radius", radius);
            res.addProperty("scanned", scanned);
            res.addProperty("totalMatched", matched);
            res.addProperty("returned", blocks.size());
            res.add("blockCounts", summary);
            res.add("blocks", blocks);
            return res;
        });
    }

    public JsonObject getBlockAt(JsonObject args) {
        int x = JsonUtil.getInt(args, "x", 0);
        int y = JsonUtil.getInt(args, "y", 64);
        int z = JsonUtil.getInt(args, "z", 0);

        return dispatcher.call(() -> {
            class_310 mc = class_310.method_1551();
            class_638 level = mc.field_1687;
            if (level == null) return JsonUtil.error("Not in a world.");

            class_2338 pos = new class_2338(x, y, z);
            class_2680 state = level.method_8320(pos);
            class_2586 be = level.method_8321(pos);
            JsonObject out = serializeBlock(level, pos, state, be, true);
            out.addProperty("ok", true);
            out.addProperty("skyLight", level.method_8314(class_1944.field_9284, pos));
            out.addProperty("blockLight", level.method_8314(class_1944.field_9282, pos));
            out.addProperty("isSolid", state.method_26216());
            out.addProperty("fluid", String.valueOf(class_7923.field_41173.method_10221(state.method_26227().method_15772())));
            class_6880<class_1959> biome = level.method_23753(pos);
            out.addProperty("biome", biome.method_40230().map(k -> k.method_29177().toString()).orElse("unknown"));
            return out;
        });
    }

    public JsonObject raycast(JsonObject args) {
        double maxDist = Math.min(128.0, Math.max(1.0, JsonUtil.getDouble(args, "maxDistance", 20.0)));
        boolean includeFluids = JsonUtil.getBool(args, "includeFluids", false);
        boolean includeEntities = JsonUtil.getBool(args, "includeEntities", true);

        return dispatcher.call(() -> {
            class_310 mc = class_310.method_1551();
            class_638 level = mc.field_1687;
            class_746 player = mc.field_1724;
            if (level == null || player == null) return JsonUtil.error("Not in a world.");

            class_243 eye = player.method_5836(1.0f);
            class_243 look = player.method_5828(1.0f);
            class_243 end = eye.method_1019(look.method_1021(maxDist));

            class_3965 blockHit = level.method_17742(new class_3959(
                    eye, end,
                    class_3959.class_3960.field_17559,
                    includeFluids ? class_3959.class_242.field_1347 : class_3959.class_242.field_1348,
                    player
            ));

            double bestDistSq = blockHit.method_17783() != class_239.class_240.field_1333
                    ? blockHit.method_17784().method_1025(eye)
                    : maxDist * maxDist;

            class_3966 entityHit = null;
            if (includeEntities) {
                class_238 searchBox = player.method_5829().method_18804(look.method_1021(maxDist)).method_1014(1.0);
                entityHit = class_1675.method_18075(
                        player, eye, end, searchBox,
                        e -> !e.method_7325() && e.method_5863(),
                        bestDistSq
                );
            }

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.add("origin", JsonUtil.vec3(eye));
            res.add("direction", JsonUtil.vec3(look));

            if (entityHit != null) {
                class_1297 e = entityHit.method_17782();
                res.addProperty("hitType", "ENTITY");
                res.add("hitLocation", JsonUtil.vec3(entityHit.method_17784()));
                res.addProperty("distance", JsonUtil.round3(entityHit.method_17784().method_1022(eye)));
                String typeId = String.valueOf(class_7923.field_41177.method_10221(e.method_5864()));
                res.add("entity", serializeEntity(e, entityHit.method_17784().method_1022(eye), typeId, e.method_5476().getString()));
            } else if (blockHit.method_17783() == class_239.class_240.field_1332) {
                class_2338 pos = blockHit.method_17777();
                class_2680 state = level.method_8320(pos);
                res.addProperty("hitType", "BLOCK");
                res.add("hitLocation", JsonUtil.vec3(blockHit.method_17784()));
                res.addProperty("distance", JsonUtil.round3(blockHit.method_17784().method_1022(eye)));
                res.addProperty("face", blockHit.method_17780().method_10151());
                res.add("block", serializeBlock(level, pos, state, level.method_8321(pos), true));
            } else {
                res.addProperty("hitType", "MISS");
            }

            if (mc.field_1765 != null) {
                JsonObject vanillaHit = new JsonObject();
                vanillaHit.addProperty("type", mc.field_1765.method_17783().name());
                vanillaHit.add("location", JsonUtil.vec3(mc.field_1765.method_17784()));
                res.add("vanillaCrosshairHit", vanillaHit);
            }
            return res;
        });
    }

    public JsonObject getPlayerState(JsonObject args) {
        boolean includeInventory = JsonUtil.getBool(args, "includeInventory", true);

        return dispatcher.call(() -> {
            class_310 mc = class_310.method_1551();
            class_746 player = mc.field_1724;
            class_638 level = mc.field_1687;
            if (player == null || level == null) return JsonUtil.error("Not in a world.");

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("name", player.method_5477().getString());
            res.addProperty("uuid", player.method_5845());
            res.addProperty("entityId", player.method_5628());
            res.addProperty("dimension", level.method_27983().method_29177().toString());
            res.add("pos", JsonUtil.vec3(player.method_73189()));
            res.add("eyePos", JsonUtil.vec3(player.method_5836(1.0f)));
            res.add("blockPos", JsonUtil.blockPos(player.method_24515()));
            res.add("velocity", JsonUtil.vec3(player.method_18798()));
            res.addProperty("yaw", JsonUtil.round3(player.method_36454()));
            res.addProperty("pitch", JsonUtil.round3(player.method_36455()));
            res.addProperty("health", player.method_6032());
            res.addProperty("maxHealth", player.method_6063());
            res.addProperty("absorption", player.method_6067());
            res.addProperty("armor", player.method_6096());
            res.addProperty("food", player.method_7344().method_7586());
            res.addProperty("saturation", JsonUtil.round3(player.method_7344().method_7589()));
            res.addProperty("xpLevel", player.field_7520);
            res.addProperty("xpProgress", JsonUtil.round3(player.field_7510));
            res.addProperty("airSupply", player.method_5669());
            res.addProperty("onGround", player.method_24828());
            res.addProperty("sprinting", player.method_5624());
            res.addProperty("sneaking", player.method_5715());
            res.addProperty("swimming", player.method_5681());
            res.addProperty("flying", player.method_31549().field_7479);
            res.addProperty("creative", player.method_68878());
            res.addProperty("spectator", player.method_7325());
            res.addProperty("pose", player.method_18376().name());
            if (mc.field_1761 != null) {
                res.addProperty("gameMode", mc.field_1761.method_2920().method_8381());
            }

            JsonArray effects = new JsonArray();
            for (class_1293 eff : player.method_6026()) {
                JsonObject eo = new JsonObject();
                eo.addProperty("effect", eff.method_5586());
                eo.addProperty("amplifier", eff.method_5578());
                eo.addProperty("durationTicks", eff.method_5584());
                effects.add(eo);
            }
            res.add("effects", effects);

            class_1661 inv = player.method_31548();
            res.addProperty("selectedSlot", inv.method_67532());
            res.add("mainHand", serializeItemStack(player.method_6047()));
            res.add("offHand", serializeItemStack(player.method_6079()));

            if (includeInventory) {
                JsonArray slots = new JsonArray();
                for (int i = 0; i < inv.method_5439(); i++) {
                    class_1799 stack = inv.method_5438(i);
                    if (!stack.method_7960()) {
                        JsonObject sObj = serializeItemStack(stack);
                        sObj.addProperty("slot", i);
                        slots.add(sObj);
                    }
                }
                res.add("inventory", slots);
            }

            res.addProperty("activeScreen", mc.field_1755 != null ? mc.field_1755.getClass().getName() : null);
            return res;
        });
    }

    public JsonObject getWorldInfo(JsonObject args) {
        return dispatcher.call(() -> {
            class_310 mc = class_310.method_1551();
            class_638 level = mc.field_1687;
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("inWorld", level != null);
            res.addProperty("activeScreen", mc.field_1755 != null ? mc.field_1755.getClass().getName() : null);
            res.addProperty("fps", mc.method_47599());
            res.addProperty("singleplayer", mc.method_47392());

            class_642 sd = mc.method_1558();
            if (sd != null) {
                JsonObject srv = new JsonObject();
                srv.addProperty("name", sd.field_3752);
                srv.addProperty("ip", sd.field_3761);
                srv.addProperty("ping", sd.field_3758);
                res.add("server", srv);
            }

            if (level != null) {
                res.addProperty("dimension", level.method_27983().method_29177().toString());
                res.addProperty("gameTime", level.method_75260());
                res.addProperty("dayTime", level.method_8532());
                res.addProperty("raining", level.method_8419());
                res.addProperty("thundering", level.method_8546());
                res.addProperty("difficulty", level.method_8407().method_5460());
                res.addProperty("minY", level.method_31607());
                res.addProperty("maxY", level.method_31600());
                res.addProperty("entityCount", level.method_18120());
                res.addProperty("loadedChunks", level.method_2935().method_14151());
            }

            class_634 conn = mc.method_1562();
            if (conn != null) {
                JsonArray online = new JsonArray();
                for (class_640 pi : conn.method_2880()) {
                    JsonObject po = new JsonObject();
                    po.addProperty("name", pi.method_2966().name());
                    po.addProperty("uuid", pi.method_2966().id().toString());
                    po.addProperty("latency", pi.method_2959());
                    po.addProperty("gameMode", pi.method_2958() != null ? pi.method_2958().method_8381() : "unknown");
                    online.add(po);
                }
                res.addProperty("onlinePlayerCount", online.size());
                res.add("onlinePlayers", online);
            }
            return res;
        });
    }

    public JsonObject getChunkSummary(JsonObject args) {
        int chunkRadius = Math.min(16, Math.max(1, JsonUtil.getInt(args, "chunkRadius", 6)));
        int topN = Math.min(50, Math.max(1, JsonUtil.getInt(args, "topN", 15)));

        return dispatcher.call(() -> {
            class_310 mc = class_310.method_1551();
            class_638 level = mc.field_1687;
            class_746 player = mc.field_1724;
            if (level == null || player == null) return JsonUtil.error("Not in a world.");

            int pcx = player.method_24515().method_10263() >> 4;
            int pcz = player.method_24515().method_10260() >> 4;

            Map<Long, Integer> entityPerChunk = new HashMap<>();
            for (class_1297 e : level.method_18112()) {
                int cx = e.method_24515().method_10263() >> 4;
                int cz = e.method_24515().method_10260() >> 4;
                long key = (((long) cx) << 32) | (cz & 0xffffffffL);
                entityPerChunk.merge(key, 1, Integer::sum);
            }

            List<JsonObject> chunkInfos = new ArrayList<>();
            int loadedInArea = 0;
            int totalBlockEntities = 0;

            for (int dx = -chunkRadius; dx <= chunkRadius; dx++) {
                for (int dz = -chunkRadius; dz <= chunkRadius; dz++) {
                    int cx = pcx + dx;
                    int cz = pcz + dz;
                    class_2818 chunk = level.method_2935().method_21730(cx, cz);
                    if (chunk == null) continue;
                    loadedInArea++;
                    int beCount = chunk.method_12214().size();
                    totalBlockEntities += beCount;
                    long key = (((long) cx) << 32) | (cz & 0xffffffffL);
                    int entCount = entityPerChunk.getOrDefault(key, 0);
                    if (beCount > 0 || entCount > 0) {
                        JsonObject co = new JsonObject();
                        co.addProperty("chunkX", cx);
                        co.addProperty("chunkZ", cz);
                        co.addProperty("entities", entCount);
                        co.addProperty("blockEntities", beCount);
                        co.addProperty("score", entCount + beCount * 2);
                        chunkInfos.add(co);
                    }
                }
            }

            chunkInfos.sort((a, b) -> Integer.compare(b.get("score").getAsInt(), a.get("score").getAsInt()));
            JsonArray hotspots = new JsonArray();
            for (int i = 0; i < Math.min(topN, chunkInfos.size()); i++) {
                hotspots.add(chunkInfos.get(i));
            }

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("playerChunkX", pcx);
            res.addProperty("playerChunkZ", pcz);
            res.addProperty("chunkRadius", chunkRadius);
            res.addProperty("loadedChunksInArea", loadedInArea);
            res.addProperty("totalLoadedChunks", level.method_2935().method_14151());
            res.addProperty("totalBlockEntitiesInArea", totalBlockEntities);
            res.addProperty("totalEntities", level.method_18120());
            res.add("hotspots", hotspots);
            return res;
        });
    }

    public static JsonObject serializeItemStack(class_1799 stack) {
        JsonObject o = new JsonObject();
        if (stack == null || stack.method_7960()) {
            o.addProperty("empty", true);
            return o;
        }
        o.addProperty("empty", false);
        o.addProperty("id", String.valueOf(class_7923.field_41178.method_10221(stack.method_7909())));
        o.addProperty("count", stack.method_7947());
        o.addProperty("maxStackSize", stack.method_7914());
        o.addProperty("name", stack.method_7964().getString());
        if (stack.method_7963()) {
            o.addProperty("damage", stack.method_7919());
            o.addProperty("maxDamage", stack.method_7936());
        }
        if (!stack.method_57380().method_57848()) {
            o.addProperty("componentsPatch", JsonUtil.truncate(stack.method_57380().toString(), 400));
        }
        return o;
    }

    private static JsonObject serializeEntity(class_1297 e, double dist, String typeId, String displayName) {
        JsonObject o = new JsonObject();
        o.addProperty("id", e.method_5628());
        o.addProperty("uuid", e.method_5845());
        o.addProperty("type", typeId);
        o.addProperty("class", e.getClass().getName());
        o.addProperty("name", displayName);
        o.addProperty("distance", JsonUtil.round3(dist));
        o.add("pos", JsonUtil.vec3(e.method_73189()));
        o.add("velocity", JsonUtil.vec3(e.method_18798()));
        o.add("boundingBox", JsonUtil.aabb(e.method_5829()));
        o.addProperty("yaw", JsonUtil.round3(e.method_36454()));
        o.addProperty("pitch", JsonUtil.round3(e.method_36455()));
        o.addProperty("onGround", e.method_24828());
        o.addProperty("pose", e.method_18376().name());

        if (e instanceof class_1309 le) {
            o.addProperty("health", le.method_6032());
            o.addProperty("maxHealth", le.method_6063());
            o.addProperty("armor", le.method_6096());
            o.add("mainHand", serializeItemStack(le.method_6047()));
        }
        if (e instanceof class_1542 ie) {
            o.add("item", serializeItemStack(ie.method_6983()));
        }
        if (e instanceof class_1657 p) {
            o.addProperty("playerName", p.method_5477().getString());
        }
        return o;
    }

    private static JsonObject serializeBlock(class_638 level, class_2338 pos, class_2680 state, class_2586 be, boolean includeBeNbt) {
        JsonObject o = new JsonObject();
        o.add("pos", JsonUtil.blockPos(pos));
        o.addProperty("id", String.valueOf(class_7923.field_41175.method_10221(state.method_26204())));
        if (!state.method_28501().isEmpty()) {
            JsonObject props = new JsonObject();
            for (class_2769<?> p : state.method_28501()) {
                props.addProperty(p.method_11899(), String.valueOf(state.method_11654(p)));
            }
            o.add("properties", props);
        }
        if (be != null) {
            o.addProperty("hasBlockEntity", true);
            o.addProperty("blockEntityType", String.valueOf(class_7923.field_41181.method_10221(be.method_11017())));
            o.addProperty("blockEntityClass", be.getClass().getName());
            if (includeBeNbt) {
                try {
                    class_2487 tag = be.method_16887(level.method_30349());
                    if (tag != null && !tag.method_33133()) {
                        o.addProperty("nbt", JsonUtil.truncate(tag.toString(), 600));
                    }
                } catch (Throwable ignored) {}
            }
        }
        return o;
    }

    private record EntityDist(class_1297 entity, double distance, String typeId, String displayName) {}
}