package dev.mcmcp.scan;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.core.BufferIntegrity;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.MainThreadDispatcher;
import dev.mcmcp.mixin.BossHealthOverlayAccessor;
import dev.mcmcp.mixin.GuiAccessor;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.components.BossHealthOverlay;
import net.minecraft.client.gui.components.LerpingBossEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerScoreEntry;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Structured multiplayer HUD & chat reader:
 * - Captures incoming chat/game messages in a bounded ring buffer (zero per-tick overhead).
 * - Reads Scoreboard sidebar, Bossbars, Actionbar/Overlay, and Title/Subtitle on-demand.
 * - Strips Minecraft legacy formatting codes (§x) and normalizes whitespace to save LLM tokens.
 */
public final class HudContextScanner {
        // Strip both standard Minecraft (§0-9a-fk-orx) and non-standard Bukkit scoreboard dedup codes (§G..§Z)
    private static final Pattern LEGACY_FORMATTING = Pattern.compile("§.");
    private static final int DEFAULT_CHAT_CAPACITY = 120;

    public record ChatEntry(long seq, long timestampMs, String type, String text) {
        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("seq", seq);
            o.addProperty("timestampMs", timestampMs);
            o.addProperty("type", type);
            o.addProperty("text", text);
            return o;
        }
    }

    public record ChatScanResult(ChatEntry matched, BufferIntegrity.BufferSnapshot snapshot, BufferIntegrity.GapReport gap) {}

    private final MainThreadDispatcher dispatcher;
    private final int chatCapacity;
    private final Deque<ChatEntry> chatBuffer = new ArrayDeque<>();
    private long nextChatSeq = 1L;
    private long bufferEpoch = 1L;
    private long evictedCount = 0L;
    private final List<Consumer<ChatEntry>> chatListeners = new CopyOnWriteArrayList<>();

    private volatile String lastOverlayText = "";
    private volatile long lastOverlayTimestampMs = 0;

    public HudContextScanner(MainThreadDispatcher dispatcher) {
        this(dispatcher, DEFAULT_CHAT_CAPACITY);
    }

    public HudContextScanner(MainThreadDispatcher dispatcher, int chatCapacity) {
        this.dispatcher = dispatcher;
        this.chatCapacity = Math.max(20, chatCapacity);
    }

    public void registerFabricHooks() {
        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            String clean = sanitizeText(message != null ? message.getString() : "");
            if (clean.isEmpty()) return;
            if (overlay) {
                lastOverlayText = clean;
                lastOverlayTimestampMs = System.currentTimeMillis();
            } else {
                recordChat("game", clean);
            }
        });

        ClientReceiveMessageEvents.CHAT.register((message, signedMessage, sender, params, receptionTimestamp) -> {
            String clean = sanitizeText(message != null ? message.getString() : "");
            if (!clean.isEmpty()) {
                recordChat("chat", clean);
            }
        });
    }

    public void recordChat(String type, String rawText) {
        String clean = sanitizeText(rawText);
        if (clean.isEmpty()) return;
        long now = System.currentTimeMillis();
        String safeType = type == null ? "chat" : type;
        String truncated = JsonUtil.truncate(clean, 320);
        ChatEntry entry;
        synchronized (chatBuffer) {
            long seq = nextChatSeq++;
            entry = new ChatEntry(seq, now, safeType, truncated);
            while (chatBuffer.size() >= chatCapacity) {
                chatBuffer.removeFirst();
                evictedCount++;
            }
            chatBuffer.addLast(entry);
        }
        for (Consumer<ChatEntry> listener : chatListeners) {
            try {
                listener.accept(entry);
            } catch (Throwable ignored) {
            }
        }
    }

    public void clearChat() {
        synchronized (chatBuffer) {
            chatBuffer.clear();
            bufferEpoch++;
        }
    }

    public void addChatListener(Consumer<ChatEntry> listener) {
        if (listener != null) chatListeners.add(listener);
    }

    public void removeChatListener(Consumer<ChatEntry> listener) {
        if (listener != null) chatListeners.remove(listener);
    }

    public long getLatestChatSeq() {
        synchronized (chatBuffer) { return Math.max(0L, nextChatSeq - 1L); }
    }

    public BufferIntegrity.BufferSnapshot getBufferSnapshot() {
        synchronized (chatBuffer) { return snapshotLocked(); }
    }

    private BufferIntegrity.BufferSnapshot snapshotLocked() {
        Long oldest = chatBuffer.isEmpty() ? null : chatBuffer.peekFirst().seq();
        return new BufferIntegrity.BufferSnapshot(Math.max(0L, nextChatSeq - 1L), oldest, bufferEpoch, evictedCount, chatCapacity, chatBuffer.size());
    }

    public ChatScanResult scanFirstChatSince(long sinceSeq, Long expectedEpoch, String filter, boolean useRegex) {
        String cleanFilter = filter == null ? "" : filter.trim();
        Pattern pat = (useRegex && !cleanFilter.isEmpty()) ? Pattern.compile(cleanFilter, Pattern.CASE_INSENSITIVE) : null;
        String filterLower = cleanFilter.toLowerCase(Locale.ROOT);
        synchronized (chatBuffer) {
            BufferIntegrity.BufferSnapshot snap = snapshotLocked();
            BufferIntegrity.GapReport gap = BufferIntegrity.evaluateGap(snap, sinceSeq, expectedEpoch);
            ChatEntry found = null;
            if (sinceSeq >= 0) {
                for (ChatEntry e : chatBuffer) {
                    if (e.seq() <= sinceSeq) continue;
                    boolean matches = cleanFilter.isEmpty()
                            || (pat != null ? pat.matcher(e.text()).find() : e.text().toLowerCase(Locale.ROOT).contains(filterLower));
                    if (matches) {
                        found = e;
                        break;
                    }
                }
            }
            return new ChatScanResult(found, snap, gap);
        }
    }

    /**
     * Finds the earliest buffered chat entry strictly newer than sinceSeq matching filter.
     * Eliminates race conditions between send_chat and wait_for(chat_match).
     */
    public ChatEntry findFirstChatSince(long sinceSeq, String filter, boolean useRegex) {
        return scanFirstChatSince(sinceSeq, null, filter, useRegex).matched();
    }

    public JsonArray getRecentChat(int limit, long sinceSeq, String containsFilter) {
        int safeLimit = Math.max(0, Math.min(limit, chatCapacity));
        String filterLower = containsFilter == null ? "" : containsFilter.trim().toLowerCase(Locale.ROOT);
        List<ChatEntry> matched = new ArrayList<>();
        synchronized (chatBuffer) {
            for (ChatEntry e : chatBuffer) {
                if (e.seq() <= sinceSeq) continue;
                if (!filterLower.isEmpty() && !e.text().toLowerCase(Locale.ROOT).contains(filterLower)) continue;
                matched.add(e);
            }
        }
        int start = Math.max(0, matched.size() - safeLimit);
        JsonArray arr = new JsonArray();
        for (int i = start; i < matched.size(); i++) {
            arr.add(matched.get(i).toJson());
        }
        return arr;
    }

    public JsonObject getHudContext(JsonObject args) {
        int chatLimit = Math.max(0, Math.min(JsonUtil.getInt(args, "chatLimit", 20), chatCapacity));
        long sinceSeq = args != null && args.has("sinceSeq") && !args.get("sinceSeq").isJsonNull()
                ? args.get("sinceSeq").getAsLong()
                : -1L;
        String chatFilter = JsonUtil.getString(args, "chatFilter", "");
        boolean includeScoreboard = JsonUtil.getBool(args, "includeScoreboard", true);
        boolean includeBossbars = JsonUtil.getBool(args, "includeBossbars", true);
        boolean includeTitles = JsonUtil.getBool(args, "includeTitles", true);

        Long expectedEpoch = (args != null && args.has("expectedEpoch") && !args.get("expectedEpoch").isJsonNull())
                ? JsonUtil.getLong(args, "expectedEpoch", 0L)
                : null;
        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            BufferIntegrity.BufferSnapshot snap = getBufferSnapshot();
            BufferIntegrity.GapReport gap = BufferIntegrity.evaluateGap(snap, sinceSeq, expectedEpoch);
            BufferIntegrity.attachChatMetadata(res, snap, gap);

            if (chatLimit > 0) {
                res.add("chat", getRecentChat(chatLimit, sinceSeq, chatFilter));
            }

            if (mc.level != null && includeScoreboard) {
                res.add("scoreboard", readScoreboardSidebar(mc.level.getScoreboard()));
            }

            if (mc.gui != null) {
                if (includeBossbars) {
                    res.add("bossbars", readBossbars(mc.gui));
                }
                if (includeTitles) {
                    res.add("overlayAndTitles", readTitlesAndActionbar(mc.gui));
                }
            }
            return res;
        });
    }

    /**
     * Compact HUD summary suitable for embedding inside get_snapshot without token bloat.
     */
    public JsonObject buildCompactHudSummaryOnClientThread(Minecraft mc, int maxChatLines) {
        JsonObject hud = new JsonObject();
        BufferIntegrity.BufferSnapshot chatSnap = getBufferSnapshot();
        hud.addProperty("latestChatSeq", chatSnap.latestId());
        hud.addProperty("chatBufferEpoch", chatSnap.bufferEpoch());
        if (mc.level != null) {
            JsonObject sb = readScoreboardSidebar(mc.level.getScoreboard());
            if (sb.has("title")) {
                hud.add("scoreboard", sb);
            }
        }
        if (mc.gui != null) {
            JsonArray bars = readBossbars(mc.gui);
            if (!bars.isEmpty()) {
                hud.add("bossbars", bars);
            }
            JsonObject titles = readTitlesAndActionbar(mc.gui);
            if (!titles.entrySet().isEmpty()) {
                hud.add("overlayAndTitles", titles);
            }
        }
        if (maxChatLines > 0) {
            JsonArray recent = getRecentChat(maxChatLines, 0L, "");
            if (!recent.isEmpty()) {
                hud.add("recentChat", recent);
            }
        }
        return hud;
    }

    private static JsonObject readScoreboardSidebar(Scoreboard scoreboard) {
        JsonObject out = new JsonObject();
        if (scoreboard == null) return out;
        Objective sidebar = scoreboard.getDisplayObjective(DisplaySlot.SIDEBAR);
        if (sidebar == null) return out;

        out.addProperty("objective", sidebar.getName());
        out.addProperty("title", sanitizeText(sidebar.getDisplayName().getString()));

        List<PlayerScoreEntry> entries = new ArrayList<>(scoreboard.listPlayerScores(sidebar));
        entries.sort(Comparator.comparingInt(PlayerScoreEntry::value).reversed()
                .thenComparing(PlayerScoreEntry::owner, String.CASE_INSENSITIVE_ORDER));

        JsonArray lines = new JsonArray();
        int count = 0;
        for (PlayerScoreEntry entry : entries) {
            if (count >= 20) break;
            if (entry.isHidden()) continue;
            PlayerTeam team = scoreboard.getPlayersTeam(entry.owner());
            Component formatted = PlayerTeam.formatNameForTeam(team, entry.display() != null ? entry.display() : Component.literal(entry.owner()));
            String line = sanitizeText(formatted.getString());
            if (!line.isEmpty()) {
                lines.add(line);
                count++;
            }
        }
        out.add("lines", lines);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static JsonArray readBossbars(Gui gui) {
        JsonArray arr = new JsonArray();
        try {
            BossHealthOverlay bossOverlay = gui.getBossOverlay();
            if (bossOverlay == null) return arr;
            Map<UUID, LerpingBossEvent> events = null;
            if (bossOverlay instanceof BossHealthOverlayAccessor acc) {
                events = acc.mcmcp$getEvents();
            } else {
                events = findBossEventsMap(bossOverlay);
            }
            if (events == null || events.isEmpty()) return arr;
            int count = 0;
            for (LerpingBossEvent ev : events.values()) {
                if (count >= 8) break;
                JsonObject o = new JsonObject();
                o.addProperty("name", sanitizeText(ev.getName().getString()));
                o.addProperty("progress", JsonUtil.round3(ev.getProgress()));
                o.addProperty("color", ev.getColor().getName());
                arr.add(o);
                count++;
            }
        } catch (Throwable ignored) {
        }
        return arr;
    }

    @SuppressWarnings("unchecked")
    private static Map<UUID, LerpingBossEvent> findBossEventsMap(BossHealthOverlay overlay) {
        // Prefer exact Mojang/Intermediary 1.21.11 field names before generic fallback
        for (String fieldName : new String[]{"events", "field_2060"}) {
            try {
                Field f = BossHealthOverlay.class.getDeclaredField(fieldName);
                f.setAccessible(true);
                Object val = f.get(overlay);
                if (val instanceof Map<?, ?> m) {
                    return (Map<UUID, LerpingBossEvent>) m;
                }
            } catch (Throwable ignored) {
            }
        }
        for (Field f : BossHealthOverlay.class.getDeclaredFields()) {
            if (Map.class.isAssignableFrom(f.getType())) {
                try {
                    f.setAccessible(true);
                    Object val = f.get(overlay);
                    if (val instanceof Map<?, ?> m && !m.isEmpty()) {
                        Object firstVal = m.values().iterator().next();
                        if (firstVal instanceof LerpingBossEvent) {
                            return (Map<UUID, LerpingBossEvent>) m;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private JsonObject readTitlesAndActionbar(Gui gui) {
        JsonObject out = new JsonObject();
        String actionbar = "";
        int titleTicks = 0;
        String title = null;
        String subtitle = null;

        if (gui instanceof GuiAccessor acc) {
            try {
                int overlayTicks = acc.mcmcp$getOverlayMessageTime();
                Component overlayComp = acc.mcmcp$getOverlayMessageString();
                if (overlayTicks > 0 && overlayComp != null) {
                    actionbar = sanitizeText(overlayComp.getString());
                }
                titleTicks = acc.mcmcp$getTitleTime();
                if (titleTicks > 0) {
                    Component t = acc.mcmcp$getTitle();
                    Component st = acc.mcmcp$getSubtitle();
                    if (t != null) title = sanitizeText(t.getString());
                    if (st != null) subtitle = sanitizeText(st.getString());
                }
            } catch (Throwable ignored) {
            }
        } else {
            // Fallback with verified 1.21.11 Intermediary field names
            try {
                int overlayTicks = readIntFieldByHint(gui, "overlayMessageTime", "field_2041");
                if (overlayTicks > 0) {
                    String ov = readComponentFieldByHint(gui, "overlayMessageString", "field_2018");
                    if (ov != null) actionbar = ov;
                }
                titleTicks = readIntFieldByHint(gui, "titleTime", "field_2023");
                if (titleTicks > 0) {
                    title = readComponentFieldByHint(gui, "title", "field_2016");
                    subtitle = readComponentFieldByHint(gui, "subtitle", "field_2039");
                }
            } catch (Throwable ignored) {
            }
        }

        if (actionbar.isEmpty() && !lastOverlayText.isEmpty() && (System.currentTimeMillis() - lastOverlayTimestampMs) <= 15_000L) {
            actionbar = lastOverlayText;
        }
        if (!actionbar.isEmpty()) out.addProperty("actionbar", actionbar);
        if (titleTicks > 0) {
            out.addProperty("titleTicksRemaining", titleTicks);
            if (title != null && !title.isEmpty()) out.addProperty("title", title);
            if (subtitle != null && !subtitle.isEmpty()) out.addProperty("subtitle", subtitle);
        }
        return out;
    }

    private static int readIntFieldByHint(Object obj, String... names) {
        for (String name : names) {
            try {
                Field f = obj.getClass().getDeclaredField(name);
                f.setAccessible(true);
                if (f.getType() == int.class) return f.getInt(obj);
            } catch (Throwable ignored) {
            }
        }
        return 0;
    }

    private static String readComponentFieldByHint(Object obj, String... names) {
        for (String name : names) {
            try {
                Field f = obj.getClass().getDeclaredField(name);
                f.setAccessible(true);
                Object v = f.get(obj);
                if (v instanceof Component c) {
                    return sanitizeText(c.getString());
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /**
     * Removes legacy Minecraft formatting codes (§a, §l, etc.) and collapses repeated whitespace.
     */
    public static String sanitizeText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String stripped = LEGACY_FORMATTING.matcher(raw).replaceAll("");
        String collapsed = stripped.replace('\r', ' ').replace('\n', ' ').replaceAll("\\s{2,}", " ").trim();
        return collapsed;
    }
}