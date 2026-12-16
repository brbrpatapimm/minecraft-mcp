package dev.mcmcp.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.core.BufferIntegrity;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientEntityEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

public final class EventMonitor {
    public record ClientEvent(
            long id,
            long timestampMs,
            String type,
            JsonObject data
    ) {
        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("timestampMs", timestampMs);
            o.addProperty("type", type);
            o.add("data", data);
            return o;
        }
    }

    private final int maxEntries;
    private final Deque<ClientEvent> buffer = new ArrayDeque<>();
    private long nextId = 1L;
    private long bufferEpoch = 1L;
    private long evictedCount = 0L;

    private volatile String lastScreenClass = null;
    private volatile String lastScreenTitle = null;
    private String lastDimension = null;
    private float lastHealth = -1f;
    private boolean lastDead = false;

    public EventMonitor(int maxEntries) {
        this.maxEntries = Math.max(200, maxEntries);
    }

    public void registerFabricHooks() {
        ClientReceiveMessageEvents.CHAT.register((message, signedMessage, sender, params, receptionTimestamp) -> {
            JsonObject data = new JsonObject();
            data.addProperty("message", message.getString());
            if (sender != null) {
                data.addProperty("sender", sender.name());
                data.addProperty("senderUuid", sender.id().toString());
            }
            emit("chat_message", data);
        });

        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            JsonObject data = new JsonObject();
            data.addProperty("message", message.getString());
            data.addProperty("overlay", overlay);
            emit(overlay ? "actionbar_message" : "game_message", data);
        });

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            JsonObject data = new JsonObject();
            if (client.getCurrentServer() != null) {
                data.addProperty("server", client.getCurrentServer().ip);
                data.addProperty("serverName", client.getCurrentServer().name);
            } else {
                data.addProperty("singleplayer", true);
            }
            emit("world_join", data);
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            JsonObject data = new JsonObject();
            emit("world_disconnect", data);
            lastDimension = null;
            lastHealth = -1f;
            lastDead = false;
        });

        ClientEntityEvents.ENTITY_LOAD.register((entity, world) -> {
            if (entity == null) return;
            JsonObject data = new JsonObject();
            data.addProperty("entityId", entity.getId());
            data.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
            data.addProperty("name", entity.getName().getString());
            data.addProperty("x", Math.round(entity.getX() * 100.0) / 100.0);
            data.addProperty("y", Math.round(entity.getY() * 100.0) / 100.0);
            data.addProperty("z", Math.round(entity.getZ() * 100.0) / 100.0);
            emit("entity_load", data);
        });

        ClientEntityEvents.ENTITY_UNLOAD.register((entity, world) -> {
            if (entity == null) return;
            JsonObject data = new JsonObject();
            data.addProperty("entityId", entity.getId());
            data.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
            emit("entity_unload", data);
        });

        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
    }

    private void onClientTick(Minecraft mc) {
        Screen screen = mc.screen;
        String screenClass = screen != null ? screen.getClass().getName() : null;
        if (!Objects.equals(screenClass, lastScreenClass)) {
            JsonObject data = new JsonObject();
            data.addProperty("previous", lastScreenClass);
            data.addProperty("current", screenClass);
            String screenTitle = screen != null ? screen.getTitle().getString() : null;
            if (screenTitle != null) {
                data.addProperty("title", screenTitle);
            }
            emit("screen_change", data);
            lastScreenClass = screenClass;
            lastScreenTitle = screenTitle;
        }

        LocalPlayer player = mc.player;
        if (player != null && mc.level != null) {
            String dim = mc.level.dimension().identifier().toString();
            if (!Objects.equals(dim, lastDimension)) {
                JsonObject data = new JsonObject();
                data.addProperty("previous", lastDimension);
                data.addProperty("current", dim);
                emit("dimension_change", data);
                lastDimension = dim;
            }

            float health = player.getHealth();
            if (lastHealth >= 0f && Math.abs(health - lastHealth) >= 0.01f) {
                JsonObject data = new JsonObject();
                data.addProperty("previous", lastHealth);
                data.addProperty("current", health);
                data.addProperty("delta", health - lastHealth);
                emit(health < lastHealth ? "player_damage" : "player_heal", data);
            }
            lastHealth = health;

            boolean dead = player.isDeadOrDying();
            if (dead && !lastDead) {
                JsonObject data = new JsonObject();
                data.addProperty("x", player.getX());
                data.addProperty("y", player.getY());
                data.addProperty("z", player.getZ());
                emit("player_death", data);
            }
            lastDead = dead;
        }
    }

    public void emit(String type, JsonObject data) {
        long now = System.currentTimeMillis();
        JsonObject safeData = data != null ? data : new JsonObject();
        synchronized (buffer) {
            long id = nextId++;
            ClientEvent ev = new ClientEvent(id, now, type, safeData);
            while (buffer.size() >= maxEntries) {
                buffer.removeFirst();
                evictedCount++;
            }
            buffer.addLast(ev);
        }
    }

    private BufferIntegrity.BufferSnapshot snapshotLocked() {
        Long oldest = buffer.isEmpty() ? null : buffer.peekFirst().id();
        return new BufferIntegrity.BufferSnapshot(Math.max(0L, nextId - 1L), oldest, bufferEpoch, evictedCount, maxEntries, buffer.size());
    }

    public JsonObject query(String typeFilter, String regexFilter, long sinceId, int limit) {
        return query(typeFilter, regexFilter, sinceId, limit, null);
    }

    public JsonObject query(String typeFilter, String regexFilter, long sinceId, int limit, Long expectedEpoch) {
        int safeLimit = Math.max(1, Math.min(limit <= 0 ? 50 : limit, 300));
        String typeLower = (typeFilter == null || typeFilter.isBlank()) ? null : typeFilter.toLowerCase(Locale.ROOT);
        Pattern pattern = (regexFilter == null || regexFilter.isBlank()) ? null : Pattern.compile(regexFilter, Pattern.CASE_INSENSITIVE);

        JsonArray items = new JsonArray();
        int matchedCount = 0;
        BufferIntegrity.BufferSnapshot snap;
        BufferIntegrity.GapReport gap;

        synchronized (buffer) {
            snap = snapshotLocked();
            gap = BufferIntegrity.evaluateGap(snap, sinceId, expectedEpoch);
            Deque<ClientEvent> matched = new ArrayDeque<>();
            for (ClientEvent ev : buffer) {
                if (ev.id() <= sinceId) continue;
                if (typeLower != null && !ev.type().toLowerCase(Locale.ROOT).contains(typeLower)) continue;
                if (pattern != null && !pattern.matcher(ev.data().toString()).find() && !pattern.matcher(ev.type()).find()) continue;
                matchedCount++;
                if (matched.size() >= safeLimit) {
                    matched.removeFirst();
                }
                matched.addLast(ev);
            }
            for (ClientEvent ev : matched) {
                items.add(ev.toJson());
            }
        }

        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        BufferIntegrity.attachMetadata(res, snap, gap);
        res.addProperty("matched", matchedCount);
        res.addProperty("returned", items.size());
        res.add("events", items);
        return res;
    }

    public String getLastScreenClass() {
        return lastScreenClass;
    }

    public String getLastScreenTitle() {
        return lastScreenTitle;
    }

    public JsonArray getRecentCompact(int limit) {
        int safe = Math.max(1, Math.min(limit <= 0 ? 5 : limit, 20));
        JsonArray arr = new JsonArray();
        synchronized (buffer) {
            int skip = Math.max(0, buffer.size() - safe);
            int idx = 0;
            for (ClientEvent ev : buffer) {
                if (idx++ < skip) continue;
                JsonObject o = new JsonObject();
                o.addProperty("id", ev.id());
                o.addProperty("timestampMs", ev.timestampMs());
                o.addProperty("type", ev.type());
                arr.add(o);
            }
        }
        return arr;
    }

    public void clear() {
        synchronized (buffer) {
            buffer.clear();
            bufferEpoch++;
        }
    }
}