package dev.mcmcp.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import dev.mcmcp.core.BufferIntegrity;
import net.minecraft.network.protocol.Packet;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

public final class PacketInspector {
    public record PacketRecord(
            long id,
            long timestampMs,
            String direction,
            String packetId,
            String className,
            JsonObject fields
    ) {
        public JsonObject toJson(boolean includeFields) {
            return toJson(includeFields, false);
        }

        public JsonObject toJson(boolean includeFields, boolean compact) {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("direction", direction);
            o.addProperty("packetId", packetId);
            if (!compact) {
                o.addProperty("timestampMs", timestampMs);
                o.addProperty("className", className);
                if (includeFields && fields != null) {
                    o.add("fields", fields);
                }
            }
            return o;
        }
    }

    private static final ConcurrentHashMap<Class<?>, Field[]> FIELD_CACHE = new ConcurrentHashMap<>();

    @FunctionalInterface
    public interface PacketListener {
        void onPacket(PacketRecord record);
    }

    public record PacketScanResult(PacketRecord matched, BufferIntegrity.BufferSnapshot snapshot, BufferIntegrity.GapReport gap) {}

    private final int maxEntries;
    private final Deque<PacketRecord> buffer = new ArrayDeque<>();
    private long nextId = 1L;
    private long bufferEpoch = 1L;
    private long evictedCount = 0L;
    private final AtomicBoolean captureEnabled = new AtomicBoolean(true);
    private final AtomicBoolean captureFields;
    private final ConcurrentHashMap<String, AtomicLong> countsByPacket = new ConcurrentHashMap<>();
    private final AtomicLong totalInbound = new AtomicLong(0);
    private final AtomicLong totalOutbound = new AtomicLong(0);
    private final java.util.concurrent.CopyOnWriteArrayList<PacketListener> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    public PacketInspector(int maxEntries) {
        this(maxEntries, false);
    }

    public PacketInspector(int maxEntries, boolean captureFieldsDefault) {
        this.maxEntries = Math.max(200, maxEntries);
        this.captureFields = new AtomicBoolean(captureFieldsDefault);
    }

    public void addListener(PacketListener listener) {
        if (listener != null) listeners.add(listener);
    }

    public void removeListener(PacketListener listener) {
        listeners.remove(listener);
    }

        public JsonArray getRecentCompact(int limit) {
        int safe = Math.max(1, Math.min(limit <= 0 ? 5 : limit, 20));
        JsonArray arr = new JsonArray();
        synchronized (buffer) {
            int skip = Math.max(0, buffer.size() - safe);
            int idx = 0;
            for (PacketRecord rec : buffer) {
                if (idx++ < skip) continue;
                arr.add(rec.toJson(false, true));
            }
        }
        return arr;
    }

    public long getLatestId() {
        synchronized (buffer) {
            return Math.max(0L, nextId - 1L);
        }
    }

    public BufferIntegrity.BufferSnapshot getBufferSnapshot() {
        synchronized (buffer) {
            return snapshotLocked();
        }
    }

    private BufferIntegrity.BufferSnapshot snapshotLocked() {
        Long oldest = buffer.isEmpty() ? null : buffer.peekFirst().id();
        return new BufferIntegrity.BufferSnapshot(Math.max(0L, nextId - 1L), oldest, bufferEpoch, evictedCount, maxEntries, buffer.size());
    }

    public PacketScanResult scanFirstSince(long sinceId, Long expectedEpoch, String dirUpper, String filterLower) {
        synchronized (buffer) {
            BufferIntegrity.BufferSnapshot snap = snapshotLocked();
            BufferIntegrity.GapReport gap = BufferIntegrity.evaluateGap(snap, sinceId, expectedEpoch);
            PacketRecord found = null;
            if (sinceId >= 0) {
                for (PacketRecord rec : buffer) {
                    if (rec.id() <= sinceId) continue;
                    if (dirUpper != null && !dirUpper.isEmpty() && !"ALL".equals(dirUpper)
                            && !rec.direction().equalsIgnoreCase(dirUpper)) {
                        continue;
                    }
                    if (filterLower != null && !filterLower.isEmpty()
                            && !rec.packetId().toLowerCase(Locale.ROOT).contains(filterLower)
                            && !rec.className().toLowerCase(Locale.ROOT).contains(filterLower)) {
                        continue;
                    }
                    found = rec;
                    break;
                }
            }
            return new PacketScanResult(found, snap, gap);
        }
    }

    /**
     * Finds the earliest buffered packet strictly newer than sinceId matching direction and filter.
     * Used by EventWaiter to avoid race conditions when a packet arrives between two tool turns.
     */
    public PacketRecord findFirstSince(long sinceId, String dirUpper, String filterLower) {
        return scanFirstSince(sinceId, null, dirUpper, filterLower).matched();
    }

    public void setCaptureEnabled(boolean enabled) {
        captureEnabled.set(enabled);
    }

    public boolean isCaptureEnabled() {
        return captureEnabled.get();
    }

    public void setCaptureFields(boolean enabled) {
        captureFields.set(enabled);
    }

    public boolean isCaptureFieldsEnabled() {
        return captureFields.get();
    }

    public void record(String direction, Packet<?> packet) {
        if (!captureEnabled.get() || packet == null) return;

        if ("S2C".equals(direction)) {
            totalInbound.incrementAndGet();
        } else {
            totalOutbound.incrementAndGet();
        }

        String packetTypeId;
        try {
            packetTypeId = String.valueOf(packet.type().id());
        } catch (Throwable t) {
            packetTypeId = packet.getClass().getSimpleName();
        }

        String className = packet.getClass().getName();
        String statKey = direction + ":" + packetTypeId;
        countsByPacket.computeIfAbsent(statKey, k -> new AtomicLong(0)).incrementAndGet();

        JsonObject fields = captureFields.get() ? extractShallowFields(packet) : null;
        recordRaw(direction, packetTypeId, className, fields);
    }

    public PacketRecord recordRaw(String direction, String packetTypeId, String className, JsonObject fields) {
        long now = System.currentTimeMillis();
        PacketRecord rec;
        synchronized (buffer) {
            long id = nextId++;
            rec = new PacketRecord(id, now, direction, packetTypeId, className, fields);
            while (buffer.size() >= maxEntries) {
                buffer.removeFirst();
                evictedCount++;
            }
            buffer.addLast(rec);
        }
        for (PacketListener listener : listeners) {
            try {
                listener.onPacket(rec);
            } catch (Throwable ignored) {
            }
        }
        return rec;
    }

    public JsonObject query(String directionFilter, String nameFilter, String regexFilter, long sinceId, int limit, boolean includeFields) {
        return query(directionFilter, nameFilter, regexFilter, sinceId, limit, includeFields, null);
    }

    public JsonObject query(String directionFilter, String nameFilter, String regexFilter, long sinceId, int limit, boolean includeFields, Long expectedEpoch) {
        return query(directionFilter, nameFilter, regexFilter, sinceId, limit, includeFields, expectedEpoch, false);
    }

    public JsonObject query(String directionFilter, String nameFilter, String regexFilter, long sinceId, int limit, boolean includeFields, Long expectedEpoch, boolean compact) {
        int safeLimit = Math.max(1, Math.min(limit <= 0 ? 50 : limit, 300));
        String dirUpper = (directionFilter == null || directionFilter.isBlank()) ? null : directionFilter.toUpperCase(Locale.ROOT);
        String nameLower = (nameFilter == null || nameFilter.isBlank()) ? null : nameFilter.toLowerCase(Locale.ROOT);
        Pattern pattern = (regexFilter == null || regexFilter.isBlank()) ? null : Pattern.compile(regexFilter, Pattern.CASE_INSENSITIVE);

        JsonArray items = new JsonArray();
        int matchedCount = 0;
        BufferIntegrity.BufferSnapshot snap;
        BufferIntegrity.GapReport gap;

        synchronized (buffer) {
            snap = snapshotLocked();
            gap = BufferIntegrity.evaluateGap(snap, sinceId, expectedEpoch);
            Deque<PacketRecord> matched = new ArrayDeque<>();
            for (PacketRecord rec : buffer) {
                if (rec.id() <= sinceId) continue;
                if (dirUpper != null && !dirUpper.equals("ALL") && !rec.direction().equals(dirUpper)) continue;
                if (nameLower != null
                        && !rec.packetId().toLowerCase(Locale.ROOT).contains(nameLower)
                        && !rec.className().toLowerCase(Locale.ROOT).contains(nameLower)) {
                    continue;
                }
                if (pattern != null) {
                    boolean hit = pattern.matcher(rec.packetId()).find()
                            || pattern.matcher(rec.className()).find()
                            || (rec.fields() != null && pattern.matcher(rec.fields().toString()).find());
                    if (!hit) continue;
                }
                matchedCount++;
                if (matched.size() >= safeLimit) {
                    matched.removeFirst();
                }
                matched.addLast(rec);
            }
            for (PacketRecord rec : matched) {
                items.add(rec.toJson(includeFields, compact));
            }
        }

        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("captureEnabled", captureEnabled.get());
        res.addProperty("captureFieldsEnabled", captureFields.get());
        BufferIntegrity.attachMetadata(res, snap, gap);
        res.addProperty("totalInbound", totalInbound.get());
        res.addProperty("totalOutbound", totalOutbound.get());
        res.addProperty("matched", matchedCount);
        res.addProperty("returned", items.size());
        res.add("packets", items);
        return res;
    }

    public JsonObject getStats(int topN) {
        int safeTop = Math.max(1, Math.min(topN <= 0 ? 30 : topN, 200));
        JsonObject res = new JsonObject();
        res.addProperty("captureEnabled", captureEnabled.get());
        res.addProperty("captureFieldsEnabled", captureFields.get());
        res.addProperty("totalInbound", totalInbound.get());
        res.addProperty("totalOutbound", totalOutbound.get());
        res.addProperty("uniqueTypes", countsByPacket.size());

        JsonArray top = new JsonArray();
        countsByPacket.entrySet().stream()
                .sorted(Comparator.comparingLong((Map.Entry<String, AtomicLong> e) -> e.getValue().get()).reversed())
                .limit(safeTop)
                .forEach(e -> {
                    JsonObject row = new JsonObject();
                    row.addProperty("packet", e.getKey());
                    row.addProperty("count", e.getValue().get());
                    top.add(row);
                });
        res.add("topPackets", top);
        return res;
    }

    public void clear() {
        synchronized (buffer) {
            buffer.clear();
            bufferEpoch++;
        }
        countsByPacket.clear();
        totalInbound.set(0);
        totalOutbound.set(0);
    }

    private static Field[] getCachedInstanceFields(Class<?> root) {
        return FIELD_CACHE.computeIfAbsent(root, clazz -> {
            List<Field> result = new ArrayList<>(16);
            Class<?> cur = clazz;
            while (cur != null && cur != Object.class && result.size() < 16) {
                for (Field f : cur.getDeclaredFields()) {
                    if (result.size() >= 16) break;
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    try {
                        f.setAccessible(true);
                        result.add(f);
                    } catch (Throwable ignored) {
                    }
                }
                cur = cur.getSuperclass();
            }
            return result.toArray(new Field[0]);
        });
    }

    static JsonObject extractShallowFields(Object obj) {
        JsonObject out = new JsonObject();
        for (Field f : getCachedInstanceFields(obj.getClass())) {
            try {
                out.add(f.getName(), summarizeValue(f.get(obj)));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static JsonElement summarizeValue(Object val) {
        if (val == null) return JsonNull.INSTANCE;
        if (val instanceof Number n) return new JsonPrimitive(n);
        if (val instanceof Boolean b) return new JsonPrimitive(b);
        if (val instanceof Character c) return new JsonPrimitive(String.valueOf(c));
        if (val instanceof CharSequence s) {
            String str = s.toString();
            return new JsonPrimitive(str.length() > 160 ? str.substring(0, 160) + "..." : str);
        }
        if (val instanceof Enum<?> e) return new JsonPrimitive(e.name());
        if (val instanceof Collection<?> col) {
            return new JsonPrimitive(col.getClass().getSimpleName() + "[size=" + col.size() + "]");
        }
        if (val instanceof Map<?, ?> map) {
            return new JsonPrimitive(map.getClass().getSimpleName() + "[size=" + map.size() + "]");
        }
        if (val instanceof byte[] arr) {
            return new JsonPrimitive("byte[" + arr.length + "]");
        }
        if (val.getClass().isArray()) {
            return new JsonPrimitive(val.getClass().getComponentType().getSimpleName() + "[" + java.lang.reflect.Array.getLength(val) + "]");
        }
        try {
            String str = String.valueOf(val);
            if (str.length() > 160) str = str.substring(0, 160) + "...";
            return new JsonPrimitive(str);
        } catch (Throwable t) {
            return new JsonPrimitive(val.getClass().getSimpleName());
        }
    }
}