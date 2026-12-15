package dev.mcmcp.core;

import com.google.gson.JsonObject;
import dev.mcmcp.action.ActionSimulator;
import dev.mcmcp.debug.PacketInspector;
import dev.mcmcp.scan.HudContextScanner;
import net.minecraft.client.Minecraft;

import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Event-driven wait_for service that blocks ONLY on the caller's Java 21 Virtual Thread
 * (never on the Minecraft client render thread). Supports instant wakeup on chat/packet events
 * and kill-switch abort.
 */
public final class EventWaiter {
    private static final int MIN_TIMEOUT_MS = 100;
    private static final int MAX_TIMEOUT_MS = 15_000;
    private static final long POLL_STEP_MS = 50L;

    private final MainThreadDispatcher dispatcher;
    private final SafetyGuard safetyGuard;
    private final HudContextScanner hudScanner;
    private final PacketInspector packetInspector;
    private final ActionSimulator actionSimulator;

    public EventWaiter(
            MainThreadDispatcher dispatcher,
            SafetyGuard safetyGuard,
            HudContextScanner hudScanner,
            PacketInspector packetInspector,
            ActionSimulator actionSimulator
    ) {
        this.dispatcher = dispatcher;
        this.safetyGuard = safetyGuard;
        this.hudScanner = hudScanner;
        this.packetInspector = packetInspector;
        this.actionSimulator = actionSimulator;
    }

    public JsonObject waitFor(JsonObject args) {
        String event = JsonUtil.getString(args, "event", "").trim().toLowerCase(Locale.ROOT);
        int timeoutMs = Math.max(MIN_TIMEOUT_MS, Math.min(JsonUtil.getInt(args, "timeoutMs", 5000), MAX_TIMEOUT_MS));
        String filter = JsonUtil.getString(args, "filter", "").trim();
        boolean useRegex = JsonUtil.getBool(args, "regex", false);
        long t0 = System.currentTimeMillis();

        if (event.isEmpty()) {
            return JsonUtil.error("Missing required parameter 'event'.", "Use one of: gui_open, gui_close, chat_match, packet_seen, move_done, world_change.");
        }
        if (safetyGuard.isKillSwitchActive()) {
            return JsonUtil.error("wait_for aborted: MCP Kill Switch is active.");
        }

        return switch (event) {
            case "chat_match" -> waitForChat(filter, useRegex, timeoutMs, t0);
            case "packet_seen" -> waitForPacket(filter, JsonUtil.getString(args, "direction", ""), timeoutMs, t0);
            case "gui_open" -> waitForGui(true, filter, timeoutMs, t0);
            case "gui_close" -> waitForGui(false, filter, timeoutMs, t0);
            case "move_done" -> waitForMoveDone(timeoutMs, t0);
            case "world_change" -> waitForWorldChange(timeoutMs, t0);
            default -> JsonUtil.error("Unknown wait_for event: '" + event + "'.", "Valid events: gui_open, gui_close, chat_match, packet_seen, move_done, world_change.");
        };
    }

    private JsonObject waitForChat(String filter, boolean useRegex, int timeoutMs, long t0) {
        Pattern pat = (useRegex && !filter.isEmpty()) ? Pattern.compile(filter, Pattern.CASE_INSENSITIVE) : null;
        String filterLower = filter.toLowerCase(Locale.ROOT);
        CompletableFuture<HudContextScanner.ChatEntry> future = new CompletableFuture<>();
        Consumer<HudContextScanner.ChatEntry> listener = entry -> {
            boolean matches = filter.isEmpty()
                    || (pat != null ? pat.matcher(entry.text()).find() : entry.text().toLowerCase(Locale.ROOT).contains(filterLower));
            if (matches) {
                future.complete(entry);
            }
        };
        hudScanner.addChatListener(listener);
        try {
            long deadline = t0 + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                if (safetyGuard.isKillSwitchActive()) {
                    return abortedResult("chat_match", t0);
                }
                long rem = Math.min(100L, Math.max(1L, deadline - System.currentTimeMillis()));
                try {
                    HudContextScanner.ChatEntry matched = future.get(rem, TimeUnit.MILLISECONDS);
                    return matchedResult("chat_match", t0, matched.toJson());
                } catch (TimeoutException ignored) {
                }
            }
            return timeoutResult("chat_match", timeoutMs, t0);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return timeoutResult("chat_match", timeoutMs, t0);
        } catch (Throwable t) {
            return JsonUtil.error("wait_for(chat_match) failed: " + t.getMessage());
        } finally {
            hudScanner.removeChatListener(listener);
        }
    }

    private JsonObject waitForPacket(String filter, String direction, int timeoutMs, long t0) {
        String filterLower = filter.toLowerCase(Locale.ROOT);
        String dirUpper = direction == null ? "" : direction.trim().toUpperCase(Locale.ROOT);
        CompletableFuture<PacketInspector.PacketRecord> future = new CompletableFuture<>();
        PacketInspector.PacketListener listener = rec -> {
            if (!dirUpper.isEmpty() && !rec.direction().equalsIgnoreCase(dirUpper)) return;
            if (!filterLower.isEmpty()
                    && !rec.packetId().toLowerCase(Locale.ROOT).contains(filterLower)
                    && !rec.className().toLowerCase(Locale.ROOT).contains(filterLower)) {
                return;
            }
            future.complete(rec);
        };
        packetInspector.addListener(listener);
        try {
            long deadline = t0 + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                if (safetyGuard.isKillSwitchActive()) {
                    return abortedResult("packet_seen", t0);
                }
                long rem = Math.min(100L, Math.max(1L, deadline - System.currentTimeMillis()));
                try {
                    PacketInspector.PacketRecord matched = future.get(rem, TimeUnit.MILLISECONDS);
                    return matchedResult("packet_seen", t0, matched.toJson(false));
                } catch (TimeoutException ignored) {
                }
            }
            return timeoutResult("packet_seen", timeoutMs, t0);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return timeoutResult("packet_seen", timeoutMs, t0);
        } catch (Throwable t) {
            return JsonUtil.error("wait_for(packet_seen) failed: " + t.getMessage());
        } finally {
            packetInspector.removeListener(listener);
        }
    }

    private JsonObject waitForGui(boolean wantOpen, String filter, int timeoutMs, long t0) {
        String filterLower = filter.toLowerCase(Locale.ROOT);
        long deadline = t0 + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (safetyGuard.isKillSwitchActive()) {
                return abortedResult(wantOpen ? "gui_open" : "gui_close", t0);
            }
            JsonObject state = dispatcher.call(() -> {
                Minecraft mc = Minecraft.getInstance();
                JsonObject o = new JsonObject();
                o.addProperty("hasScreen", mc.screen != null);
                if (mc.screen != null) {
                    o.addProperty("screenClass", mc.screen.getClass().getSimpleName());
                    o.addProperty("title", HudContextScanner.sanitizeText(mc.screen.getTitle().getString()));
                }
                return o;
            });
            boolean hasScreen = JsonUtil.getBool(state, "hasScreen", false);
            if (wantOpen && hasScreen) {
                String title = JsonUtil.getString(state, "title", "").toLowerCase(Locale.ROOT);
                String cls = JsonUtil.getString(state, "screenClass", "").toLowerCase(Locale.ROOT);
                if (filterLower.isEmpty() || title.contains(filterLower) || cls.contains(filterLower)) {
                    return matchedResult("gui_open", t0, state);
                }
            } else if (!wantOpen && !hasScreen) {
                return matchedResult("gui_close", t0, state);
            }
            if (!sleepStep(deadline)) break;
        }
        return timeoutResult(wantOpen ? "gui_open" : "gui_close", timeoutMs, t0);
    }

    private JsonObject waitForMoveDone(int timeoutMs, long t0) {
        long deadline = t0 + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (safetyGuard.isKillSwitchActive()) {
                return abortedResult("move_done", t0);
            }
            JsonObject st = actionSimulator.getActiveState();
            if (!st.has("activeMoveGoal")) {
                return matchedResult("move_done", t0, st);
            }
            if (!sleepStep(deadline)) break;
        }
        return timeoutResult("move_done", timeoutMs, t0);
    }

    private JsonObject waitForWorldChange(int timeoutMs, long t0) {
        String initialDim = readCurrentDimension();
        long deadline = t0 + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (safetyGuard.isKillSwitchActive()) {
                return abortedResult("world_change", t0);
            }
            String cur = readCurrentDimension();
            if (!cur.equals(initialDim)) {
                JsonObject data = new JsonObject();
                data.addProperty("previousDimension", initialDim);
                data.addProperty("currentDimension", cur);
                return matchedResult("world_change", t0, data);
            }
            if (!sleepStep(deadline)) break;
        }
        return timeoutResult("world_change", timeoutMs, t0);
    }

    private String readCurrentDimension() {
        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            return mc.level != null ? mc.level.dimension().identifier().toString() : "none";
        });
    }

    private static boolean sleepStep(long deadline) {
        long rem = deadline - System.currentTimeMillis();
        if (rem <= 0) return false;
        try {
            Thread.sleep(Math.min(POLL_STEP_MS, rem));
            return true;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static JsonObject matchedResult(String event, long t0, JsonObject data) {
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("matched", true);
        res.addProperty("event", event);
        res.addProperty("elapsedMs", System.currentTimeMillis() - t0);
        res.add("data", data);
        return res;
    }

    private static JsonObject timeoutResult(String event, int timeoutMs, long t0) {
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("matched", false);
        res.addProperty("timedOut", true);
        res.addProperty("event", event);
        res.addProperty("timeoutMs", timeoutMs);
        res.addProperty("elapsedMs", System.currentTimeMillis() - t0);
        return res;
    }

    private static JsonObject abortedResult(String event, long t0) {
        JsonObject res = new JsonObject();
        res.addProperty("ok", false);
        res.addProperty("matched", false);
        res.addProperty("aborted", true);
        res.addProperty("event", event);
        res.addProperty("elapsedMs", System.currentTimeMillis() - t0);
        res.addProperty("error", "Aborted: MCP Kill Switch is active.");
        return res;
    }
}