package dev.mcmcp.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.MainThreadDispatcher;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

public final class MetricsProfiler {
    private static final int FRAME_HISTORY = 240;
    private final double[] frameTimesMs = new double[FRAME_HISTORY];
    private int frameIndex = 0;
    private int frameCount = 0;
    private long lastFrameNano = 0L;

    private final MainThreadDispatcher dispatcher;

    public MetricsProfiler(MainThreadDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    public synchronized void recordFrame() {
        long now = System.nanoTime();
        if (lastFrameNano != 0L) {
            double ms = (now - lastFrameNano) / 1_000_000.0;
            if (ms > 0.0 && ms < 10_000.0) {
                frameTimesMs[frameIndex] = ms;
                frameIndex = (frameIndex + 1) % FRAME_HISTORY;
                if (frameCount < FRAME_HISTORY) frameCount++;
            }
        }
        lastFrameNano = now;
    }

    public JsonObject getMetrics(JsonObject args) {
        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("fps", mc.getFps());

            // Frame-time percentiles
            JsonObject ft = new JsonObject();
            double[] sample;
            synchronized (this) {
                sample = Arrays.copyOf(frameTimesMs, frameCount);
            }
            if (sample.length > 0) {
                Arrays.sort(sample);
                double sum = 0;
                for (double v : sample) sum += v;
                ft.addProperty("samples", sample.length);
                ft.addProperty("avgMs", JsonUtil.round3(sum / sample.length));
                ft.addProperty("minMs", JsonUtil.round3(sample[0]));
                ft.addProperty("p50Ms", JsonUtil.round3(sample[sample.length / 2]));
                ft.addProperty("p95Ms", JsonUtil.round3(sample[(int) Math.min(sample.length - 1, sample.length * 0.95)]));
                ft.addProperty("p99Ms", JsonUtil.round3(sample[(int) Math.min(sample.length - 1, sample.length * 0.99)]));
                ft.addProperty("maxMs", JsonUtil.round3(sample[sample.length - 1]));
            } else {
                ft.addProperty("samples", 0);
            }
            res.add("frameTimes", ft);

            // JVM Memory & GC
            MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
            MemoryUsage heap = mem.getHeapMemoryUsage();
            JsonObject jvm = new JsonObject();
            jvm.addProperty("heapUsedMB", Math.round(heap.getUsed() / (1024.0 * 1024.0) * 10.0) / 10.0);
            jvm.addProperty("heapCommittedMB", Math.round(heap.getCommitted() / (1024.0 * 1024.0) * 10.0) / 10.0);
            jvm.addProperty("heapMaxMB", Math.round(heap.getMax() / (1024.0 * 1024.0) * 10.0) / 10.0);
            jvm.addProperty("activeThreads", Thread.activeCount());
            jvm.addProperty("processors", Runtime.getRuntime().availableProcessors());
            JsonArray gcs = new JsonArray();
            for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                JsonObject g = new JsonObject();
                g.addProperty("name", gc.getName());
                g.addProperty("collections", gc.getCollectionCount());
                g.addProperty("timeMs", gc.getCollectionTime());
                gcs.add(g);
            }
            jvm.add("gc", gcs);
            res.add("jvm", jvm);

            // World entity breakdown
            ClientLevel level = mc.level;
            if (level != null) {
                JsonObject world = new JsonObject();
                world.addProperty("loadedChunks", level.getChunkSource().getLoadedChunksCount());
                world.addProperty("entityCount", level.getEntityCount());
                Map<String, Integer> byType = new HashMap<>();
                for (Entity e : level.entitiesForRendering()) {
                    String id = String.valueOf(BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()));
                    byType.merge(id, 1, Integer::sum);
                }
                JsonObject topEntities = new JsonObject();
                byType.entrySet().stream()
                        .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                        .limit(20)
                        .forEach(e -> topEntities.addProperty(e.getKey(), e.getValue()));
                world.add("topEntityTypes", topEntities);
                res.add("world", world);
            }
            return res;
        });
    }
}