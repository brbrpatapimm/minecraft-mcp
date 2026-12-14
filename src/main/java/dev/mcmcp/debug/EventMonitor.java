package dev.mcmcp.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientEntityEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.class_310;
import net.minecraft.class_437;
import net.minecraft.class_746;
import net.minecraft.class_7923;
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
    private final AtomicLong nextId = new AtomicLong(1);

    private String lastScreenClass = null;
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
            if (client.method_1558() != null) {
                data.addProperty("server", client.method_1558().field_3761);
                data.addProperty("serverName", client.method_1558().field_3752);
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
            data.addProperty("entityId", entity.method_5628());
            data.addProperty("type", class_7923.field_41177.method_10221(entity.method_5864()).toString());
            data.addProperty("name", entity.method_5477().getString());
            data.addProperty("x", Math.round(entity.method_23317() * 100.0) / 100.0);
            data.addProperty("y", Math.round(entity.method_23318() * 100.0) / 100.0);
            data.addProperty("z", Math.round(entity.method_23321() * 100.0) / 100.0);
            emit("entity_load", data);
        });

        ClientEntityEvents.ENTITY_UNLOAD.register((entity, world) -> {
            if (entity == null) return;
            JsonObject data = new JsonObject();
            data.addProperty("entityId", entity.method_5628());
            data.addProperty("type", class_7923.field_41177.method_10221(entity.method_5864()).toString());
            emit("entity_unload", data);
        });

        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
    }

    private void onClientTick(class_310 mc) {
        class_437 screen = mc.field_1755;
        String screenClass = screen != null ? screen.getClass().getName() : null;
        if (!Objects.equals(screenClass, lastScreenClass)) {
            JsonObject data = new JsonObject();
            data.addProperty("previous", lastScreenClass);
            data.addProperty("current", screenClass);
            if (screen != null) {
                data.addProperty("title", screen.method_25440().getString());
            }
            emit("screen_change", data);
            lastScreenClass = screenClass;
        }

        class_746 player = mc.field_1724;
        if (player != null && mc.field_1687 != null) {
            String dim = mc.field_1687.method_27983().method_29177().toString();
            if (!Objects.equals(dim, lastDimension)) {
                JsonObject data = new JsonObject();
                data.addProperty("previous", lastDimension);
                data.addProperty("current", dim);
                emit("dimension_change", data);
                lastDimension = dim;
            }

            float health = player.method_6032();
            if (lastHealth >= 0f && Math.abs(health - lastHealth) >= 0.01f) {
                JsonObject data = new JsonObject();
                data.addProperty("previous", lastHealth);
                data.addProperty("current", health);
                data.addProperty("delta", health - lastHealth);
                emit(health < lastHealth ? "player_damage" : "player_heal", data);
            }
            lastHealth = health;

            boolean dead = player.method_29504();
            if (dead && !lastDead) {
                JsonObject data = new JsonObject();
                data.addProperty("x", player.method_23317());
                data.addProperty("y", player.method_23318());
                data.addProperty("z", player.method_23321());
                emit("player_death", data);
            }
            lastDead = dead;
        }
    }

    public void emit(String type, JsonObject data) {
        ClientEvent ev = new ClientEvent(
                nextId.getAndIncrement(),
                System.currentTimeMillis(),
                type,
                data != null ? data : new JsonObject()
        );
        synchronized (buffer) {
            while (buffer.size() >= maxEntries) {
                buffer.removeFirst();
            }
            buffer.addLast(ev);
        }
    }

    public JsonObject query(String typeFilter, String regexFilter, long sinceId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit <= 0 ? 50 : limit, 300));
        String typeLower = (typeFilter == null || typeFilter.isBlank()) ? null : typeFilter.toLowerCase(Locale.ROOT);
        Pattern pattern = (regexFilter == null || regexFilter.isBlank()) ? null : Pattern.compile(regexFilter, Pattern.CASE_INSENSITIVE);

        JsonArray items = new JsonArray();
        int matchedCount = 0;
        long latestId = 0;
        int buffered;

        synchronized (buffer) {
            buffered = buffer.size();
            if (!buffer.isEmpty()) {
                latestId = buffer.peekLast().id();
            }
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
        res.addProperty("buffered", buffered);
        res.addProperty("latestId", latestId);
        res.addProperty("matched", matchedCount);
        res.addProperty("returned", items.size());
        res.add("events", items);
        return res;
    }

    public void clear() {
        synchronized (buffer) {
            buffer.clear();
        }
    }
}