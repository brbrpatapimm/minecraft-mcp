package dev.mcmcp.scan;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.MainThreadDispatcher;
import dev.mcmcp.core.SafetyGuard;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * Tick-by-tick client-side block change watcher for a bounded 3D region.
 * Zero per-tick overhead when idle; blocks only the caller's Virtual Thread.
 */
public final class BlockWatcher {
    public static final int MAX_VOLUME = 4096;
    public static final int MAX_DURATION_MS = 10_000;
    public static final int MAX_EVENTS = 500;

    public record BlockChange(int tick, long elapsedMs, int x, int y, int z, String from, String to) {
        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("tick", tick);
            o.addProperty("elapsedMs", elapsedMs);
            o.addProperty("x", x);
            o.addProperty("y", y);
            o.addProperty("z", z);
            o.addProperty("from", from);
            o.addProperty("to", to);
            return o;
        }
    }

    private static final class ActiveWatch {
        final int minX, minY, minZ, maxX, maxY, maxZ;
        final long startMs;
        final long deadlineMs;
        final int maxEvents;
        final Map<Long, String> lastState = new HashMap<>();
        final List<BlockChange> changes = new ArrayList<>();
        final CompletableFuture<JsonObject> future = new CompletableFuture<>();
        int ticksSampled = 0;
        boolean initialized = false;

        ActiveWatch(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, long startMs, int durationMs, int maxEvents) {
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
            this.startMs = startMs;
            this.deadlineMs = startMs + durationMs;
            this.maxEvents = maxEvents;
        }

        JsonObject buildResult(boolean aborted) {
            JsonObject res = new JsonObject();
            res.addProperty("ok", !aborted);
            if (aborted) res.addProperty("aborted", true);
            res.addProperty("elapsedMs", System.currentTimeMillis() - startMs);
            res.addProperty("ticksSampled", ticksSampled);
            res.addProperty("volume", (long) (maxX - minX + 1) * (maxY - minY + 1) * (maxZ - minZ + 1));
            res.addProperty("changeCount", changes.size());
            JsonArray arr = new JsonArray();
            for (BlockChange c : changes) {
                arr.add(c.toJson());
            }
            res.add("changes", arr);
            return res;
        }
    }

    private final MainThreadDispatcher dispatcher;
    private final SafetyGuard safetyGuard;
    private final List<ActiveWatch> activeWatches = new CopyOnWriteArrayList<>();

    public BlockWatcher(MainThreadDispatcher dispatcher, SafetyGuard safetyGuard) {
        this.dispatcher = dispatcher;
        this.safetyGuard = safetyGuard;
    }

    public void registerHooks() {
        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
        safetyGuard.registerStopHook(this::abortAll);
    }

    public void abortAll() {
        for (ActiveWatch w : activeWatches) {
            w.future.complete(w.buildResult(true));
        }
        activeWatches.clear();
    }

    public JsonObject watchBlocks(JsonObject args) {
        if (safetyGuard.isKillSwitchActive()) {
            return JsonUtil.error("watch_blocks aborted: MCP Kill Switch is active.");
        }
        int durationMs = Math.max(100, Math.min(JsonUtil.getInt(args, "durationMs", 3000), MAX_DURATION_MS));
        int maxEvents = Math.max(1, Math.min(JsonUtil.getInt(args, "maxEvents", 100), MAX_EVENTS));

        int[] bounds = resolveBounds(args);
        int minX = bounds[0], minY = bounds[1], minZ = bounds[2];
        int maxX = bounds[3], maxY = bounds[4], maxZ = bounds[5];
        long vol = (long) (maxX - minX + 1) * (maxY - minY + 1) * (maxZ - minZ + 1);
        if (vol > MAX_VOLUME) {
            return JsonUtil.error(
                    "watch_blocks region too large (" + vol + " blocks; max " + MAX_VOLUME + ").",
                    "Use a smaller radius (<= 7) or tighter bounding box."
            );
        }

        ActiveWatch watch = new ActiveWatch(minX, minY, minZ, maxX, maxY, maxZ, System.currentTimeMillis(), durationMs, maxEvents);
        activeWatches.add(watch);
        try {
            return watch.future.get(durationMs + 2500L, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            activeWatches.remove(watch);
            return watch.buildResult(false);
        }
    }

    private int[] resolveBounds(JsonObject args) {
        if (args.has("x1") && args.has("x2")) {
            int x1 = JsonUtil.getInt(args, "x1", 0);
            int y1 = JsonUtil.getInt(args, "y1", 0);
            int z1 = JsonUtil.getInt(args, "z1", 0);
            int x2 = JsonUtil.getInt(args, "x2", x1);
            int y2 = JsonUtil.getInt(args, "y2", y1);
            int z2 = JsonUtil.getInt(args, "z2", z1);
            return new int[]{
                    Math.min(x1, x2), Math.min(y1, y2), Math.min(z1, z2),
                    Math.max(x1, x2), Math.max(y1, y2), Math.max(z1, z2)
            };
        }
        int radius = Math.max(0, Math.min(JsonUtil.getInt(args, "radius", 4), 7));
        int[] center = dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null) throw new IllegalStateException("Player is null (not in a world).");
            BlockPos bp = mc.player.blockPosition();
            return new int[]{
                    args.has("x") ? JsonUtil.getInt(args, "x", bp.getX()) : bp.getX(),
                    args.has("y") ? JsonUtil.getInt(args, "y", bp.getY()) : bp.getY(),
                    args.has("z") ? JsonUtil.getInt(args, "z", bp.getZ()) : bp.getZ()
            };
        });
        return new int[]{
                center[0] - radius, center[1] - Math.min(radius, 3), center[2] - radius,
                center[0] + radius, center[1] + Math.min(radius, 3), center[2] + radius
        };
    }

    private void onClientTick(Minecraft mc) {
        if (activeWatches.isEmpty()) return;
        ClientLevel level = mc.level;
        long now = System.currentTimeMillis();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        for (ActiveWatch w : activeWatches) {
            if (safetyGuard.isKillSwitchActive()) {
                w.future.complete(w.buildResult(true));
                activeWatches.remove(w);
                continue;
            }
            if (level == null) {
                w.future.complete(w.buildResult(false));
                activeWatches.remove(w);
                continue;
            }

            if (!w.initialized) {
                for (int x = w.minX; x <= w.maxX; x++) {
                    for (int y = w.minY; y <= w.maxY; y++) {
                        for (int z = w.minZ; z <= w.maxZ; z++) {
                            cursor.set(x, y, z);
                            w.lastState.put(cursor.asLong(), formatBlockState(level.getBlockState(cursor)));
                        }
                    }
                }
                w.initialized = true;
            } else {
                w.ticksSampled++;
                long elapsed = now - w.startMs;
                for (int x = w.minX; x <= w.maxX; x++) {
                    for (int y = w.minY; y <= w.maxY; y++) {
                        for (int z = w.minZ; z <= w.maxZ; z++) {
                            cursor.set(x, y, z);
                            long key = cursor.asLong();
                            String curr = formatBlockState(level.getBlockState(cursor));
                            String prev = w.lastState.put(key, curr);
                            if (prev != null && !prev.equals(curr)) {
                                w.changes.add(new BlockChange(w.ticksSampled, elapsed, x, y, z, prev, curr));
                                if (w.changes.size() >= w.maxEvents) {
                                    w.future.complete(w.buildResult(false));
                                    activeWatches.remove(w);
                                    return;
                                }
                            }
                        }
                    }
                }
            }

            if (now >= w.deadlineMs) {
                w.future.complete(w.buildResult(false));
                activeWatches.remove(w);
            }
        }
    }

    private static String formatBlockState(BlockState state) {
        if (state == null) return "minecraft:air";
        String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        if (state.getValues().isEmpty()) return id;
        return state.toString();
    }

    /**
     * Pure testable diff helper used by unit tests to verify state-transition detection logic.
     */
    public static List<BlockChange> diffMaps(Map<String, String> before, Map<String, String> after, int tick, long elapsedMs) {
        List<BlockChange> out = new ArrayList<>();
        for (Map.Entry<String, String> e : after.entrySet()) {
            String prev = before.get(e.getKey());
            if (prev != null && !prev.equals(e.getValue())) {
                String[] parts = e.getKey().split(",");
                int x = parts.length > 0 ? Integer.parseInt(parts[0]) : 0;
                int y = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
                int z = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;
                out.add(new BlockChange(tick, elapsedMs, x, y, z, prev, e.getValue()));
            }
        }
        return out;
    }
}