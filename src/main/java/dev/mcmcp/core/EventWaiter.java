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
            return JsonUtil.errorWithCode("KILL_SWITCH_ACTIVE", "wait_for aborted: MCP Kill Switch is active.");
        }

        long sinceSeq = (args != null && args.has("sinceSeq") && !args.get("sinceSeq").isJsonNull())
                ? JsonUtil.getLong(args, "sinceSeq", -1L)
                : ((args != null && args.has("sinceId") && !args.get("sinceId").isJsonNull())
                ? JsonUtil.getLong(args, "sinceId", -1L)
                : -1L);
        Long expectedEpoch = (args != null && args.has("expectedEpoch") && !args.get("expectedEpoch").isJsonNull())
                ? JsonUtil.getLong(args, "expectedEpoch", 0L)
                : null;
        Long moveId = (args != null && args.has("moveId") && !args.get("moveId").isJsonNull())
                ? JsonUtil.getLong(args, "moveId", 0L)
                : null;

        return switch (event) {
            case "chat_match" -> waitForChat(filter, useRegex, sinceSeq, expectedEpoch, timeoutMs, t0);
            case "packet_seen" -> waitForPacket(filter, JsonUtil.getString(args, "direction", ""), sinceSeq, expectedEpoch, timeoutMs, t0);
            case "gui_open" -> waitForGui(true, filter, timeoutMs, t0);
            case "gui_close" -> waitForGui(false, filter, timeoutMs, t0);
            case "move_done" -> waitForMoveDone(moveId, timeoutMs, t0);
            case "world_change" -> waitForWorldChange(timeoutMs, t0);
            default -> JsonUtil.error("Unknown wait_for event: '" + event + "'.", "Valid events: gui_open, gui_close, chat_match, packet_seen, move_done, world_change.");
        };
    }

    private JsonObject waitForChat(String filter, boolean useRegex, long sinceSeq, Long expectedEpoch, int timeoutMs, long t0) {
        Pattern pat;
        try {
            pat = (useRegex && !filter.isEmpty()) ? Pattern.compile(filter, Pattern.CASE_INSENSITIVE) : null;
        } catch (Exception badRegex) {
            return JsonUtil.error("Invalid regex filter: " + badRegex.getMessage());
        }
        String filterLower = filter.toLowerCase(Locale.ROOT);
        CompletableFuture<HudContextScanner.ChatEntry> future = new CompletableFuture<>();
        Consumer<HudContextScanner.ChatEntry> listener = entry -> {
            if (sinceSeq >= 0 && entry.seq() <= sinceSeq) return;
            boolean matches = filter.isEmpty()
                    || (pat != null ? pat.matcher(entry.text()).find() : entry.text().toLowerCase(Locale.ROOT).contains(filterLower));
            if (matches) {
                future.complete(entry);
            }
        };
        // Register listener BEFORE scanning buffer to eliminate race-condition window
        hudScanner.addChatListener(listener);
        try {
            HudContextScanner.ChatScanResult scan = hudScanner.scanFirstChatSince(sinceSeq, expectedEpoch, filter, useRegex);
            long watchEpoch = expectedEpoch != null ? expectedEpoch : scan.snapshot().bufferEpoch();

            if (scan.gap().bufferGap() && ("explicit_clear".equals(scan.gap().gapReason()) || scan.matched() == null)) {
                JsonObject res = bufferGapResult("chat_match", t0);
                BufferIntegrity.attachChatMetadata(res, scan.snapshot(), scan.gap());
                return res;
            }
            if (sinceSeq >= 0 && scan.matched() != null) {
                JsonObject res = matchedResult("chat_match", t0, scan.matched().toJson());
                res.addProperty("fromBuffer", true);
                BufferIntegrity.attachChatMetadata(res, scan.snapshot(), scan.gap());
                return res;
            }
            long deadline = t0 + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                if (safetyGuard.isKillSwitchActive()) {
                    return abortedResult("chat_match", t0);
                }
                BufferIntegrity.BufferSnapshot curSnap = hudScanner.getBufferSnapshot();
                if (curSnap.bufferEpoch() != watchEpoch) {
                    JsonObject res = bufferGapResult("chat_match", t0);
                    BufferIntegrity.attachChatMetadata(res, curSnap, new BufferIntegrity.GapReport(true, "explicit_clear", null, null));
                    return res;
                }
                long rem = Math.min(100L, Math.max(1L, deadline - System.currentTimeMillis()));
                try {
                    HudContextScanner.ChatEntry matched = future.get(rem, TimeUnit.MILLISECONDS);
                    JsonObject res = matchedResult("chat_match", t0, matched.toJson());
                    res.addProperty("fromBuffer", false);
                    BufferIntegrity.attachChatMetadata(res, hudScanner.getBufferSnapshot(), BufferIntegrity.GapReport.NONE);
                    return res;
                } catch (TimeoutException ignored) {
                }
            }
            BufferIntegrity.BufferSnapshot endSnap = hudScanner.getBufferSnapshot();
            BufferIntegrity.GapReport endGap = endSnap.bufferEpoch() != watchEpoch
                    ? new BufferIntegrity.GapReport(true, "explicit_clear", null, null)
                    : BufferIntegrity.GapReport.NONE;
            JsonObject to = endGap.bufferGap() ? bufferGapResult("chat_match", t0) : timeoutResult("chat_match", timeoutMs, t0);
            BufferIntegrity.attachChatMetadata(to, endSnap, endGap);
            return to;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            JsonObject to = timeoutResult("chat_match", timeoutMs, t0);
            BufferIntegrity.attachChatMetadata(to, hudScanner.getBufferSnapshot(), BufferIntegrity.GapReport.NONE);
            return to;
        } catch (Throwable t) {
            return JsonUtil.error("wait_for(chat_match) failed: " + t.getMessage());
        } finally {
            hudScanner.removeChatListener(listener);
        }
    }

    private JsonObject waitForPacket(String filter, String direction, long sinceId, Long expectedEpoch, int timeoutMs, long t0) {
        String filterLower = filter.toLowerCase(Locale.ROOT);
        String dirUpper = direction == null ? "" : direction.trim().toUpperCase(Locale.ROOT);
        CompletableFuture<PacketInspector.PacketRecord> future = new CompletableFuture<>();
        PacketInspector.PacketListener listener = rec -> {
            if (sinceId >= 0 && rec.id() <= sinceId) return;
            if (!dirUpper.isEmpty() && !"ALL".equals(dirUpper) && !rec.direction().equalsIgnoreCase(dirUpper)) return;
            if (!filterLower.isEmpty()
                    && !rec.packetId().toLowerCase(Locale.ROOT).contains(filterLower)
                    && !rec.className().toLowerCase(Locale.ROOT).contains(filterLower)) {
                return;
            }
            future.complete(rec);
        };
        // Register listener BEFORE scanning buffer to eliminate race-condition window
        packetInspector.addListener(listener);
        try {
            PacketInspector.PacketScanResult scan = packetInspector.scanFirstSince(sinceId, expectedEpoch, dirUpper, filterLower);
            long watchEpoch = expectedEpoch != null ? expectedEpoch : scan.snapshot().bufferEpoch();

            if (scan.gap().bufferGap() && ("explicit_clear".equals(scan.gap().gapReason()) || scan.matched() == null)) {
                JsonObject res = bufferGapResult("packet_seen", t0);
                res.addProperty("latestPacketId", scan.snapshot().latestId());
                BufferIntegrity.attachMetadata(res, scan.snapshot(), scan.gap());
                return res;
            }
            if (sinceId >= 0 && scan.matched() != null) {
                JsonObject res = matchedResult("packet_seen", t0, scan.matched().toJson(false));
                res.addProperty("fromBuffer", true);
                res.addProperty("latestPacketId", scan.snapshot().latestId());
                BufferIntegrity.attachMetadata(res, scan.snapshot(), scan.gap());
                return res;
            }
            long deadline = t0 + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                if (safetyGuard.isKillSwitchActive()) {
                    return abortedResult("packet_seen", t0);
                }
                BufferIntegrity.BufferSnapshot curSnap = packetInspector.getBufferSnapshot();
                if (curSnap.bufferEpoch() != watchEpoch) {
                    JsonObject res = bufferGapResult("packet_seen", t0);
                    res.addProperty("latestPacketId", curSnap.latestId());
                    BufferIntegrity.attachMetadata(res, curSnap, new BufferIntegrity.GapReport(true, "explicit_clear", null, null));
                    return res;
                }
                long rem = Math.min(100L, Math.max(1L, deadline - System.currentTimeMillis()));
                try {
                    PacketInspector.PacketRecord matched = future.get(rem, TimeUnit.MILLISECONDS);
                    BufferIntegrity.BufferSnapshot snap = packetInspector.getBufferSnapshot();
                    JsonObject res = matchedResult("packet_seen", t0, matched.toJson(false));
                    res.addProperty("fromBuffer", false);
                    res.addProperty("latestPacketId", snap.latestId());
                    BufferIntegrity.attachMetadata(res, snap, BufferIntegrity.GapReport.NONE);
                    return res;
                } catch (TimeoutException ignored) {
                }
            }
            BufferIntegrity.BufferSnapshot endSnap = packetInspector.getBufferSnapshot();
            BufferIntegrity.GapReport endGap = endSnap.bufferEpoch() != watchEpoch
                    ? new BufferIntegrity.GapReport(true, "explicit_clear", null, null)
                    : BufferIntegrity.GapReport.NONE;
            JsonObject to = endGap.bufferGap() ? bufferGapResult("packet_seen", t0) : timeoutResult("packet_seen", timeoutMs, t0);
            to.addProperty("latestPacketId", endSnap.latestId());
            BufferIntegrity.attachMetadata(to, endSnap, endGap);
            return to;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            BufferIntegrity.BufferSnapshot endSnap = packetInspector.getBufferSnapshot();
            JsonObject to = timeoutResult("packet_seen", timeoutMs, t0);
            to.addProperty("latestPacketId", endSnap.latestId());
            BufferIntegrity.attachMetadata(to, endSnap, BufferIntegrity.GapReport.NONE);
            return to;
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

    private JsonObject waitForMoveDone(Long moveId, int timeoutMs, long t0) {
        return actionSimulator.awaitMoveTerminal(moveId, timeoutMs, t0, safetyGuard::isKillSwitchActive);
    }

    private static JsonObject bufferGapResult(String event, long t0) {
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("matched", false);
        res.addProperty("timedOut", false);
        res.addProperty("event", event);
        res.addProperty("elapsedMs", System.currentTimeMillis() - t0);
        return res;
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
        res.addProperty("errorCode", "KILL_SWITCH_ACTIVE");
        res.addProperty("error", "Aborted: MCP Kill Switch is active.");
        return res;
    }
}