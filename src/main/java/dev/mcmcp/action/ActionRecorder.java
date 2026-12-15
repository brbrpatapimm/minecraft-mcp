package dev.mcmcp.action;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.scan.HudContextScanner;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Lightweight client-side action recorder for demonstrating tasks & generating runnable E2E test specs.
 * Zero per-tick overhead when recording is inactive.
 */
public final class ActionRecorder {
    private static final int MAX_STEPS = 250;

    public record RecordedStep(long elapsedMs, String kind, JsonObject detail) {
        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("elapsedMs", elapsedMs);
            o.addProperty("kind", kind);
            o.add("detail", detail);
            return o;
        }
    }

    private final HudContextScanner hudScanner;
    private final List<RecordedStep> steps = new ArrayList<>();
    private volatile boolean recording = false;
    private volatile long startedAtMs = 0L;
    private volatile String sessionName = "recorded_flow";

    private String lastScreen = "none";
    private int lastHotbarSlot = -1;
    private Vec3 lastWaypoint = null;

    public ActionRecorder(HudContextScanner hudScanner) {
        this.hudScanner = hudScanner;
    }

    public void registerHooks() {
        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
        if (hudScanner != null) {
            hudScanner.addChatListener(entry -> {
                if (!recording) return;
                JsonObject d = new JsonObject();
                d.addProperty("seq", entry.seq());
                d.addProperty("text", entry.text());
                addStep("chat_received", d);
            });
        }
    }

    public JsonObject handle(JsonObject args) {
        String action = JsonUtil.getString(args, "action", "status").toLowerCase(Locale.ROOT).trim();
        return switch (action) {
            case "start" -> start(JsonUtil.getString(args, "name", "recorded_flow"));
            case "stop" -> stop(JsonUtil.getBool(args, "export", true));
            case "status" -> status();
            case "export_e2e", "export" -> exportE2e(JsonUtil.getString(args, "name", sessionName));
            default -> JsonUtil.error(
                    "Unknown record_actions action: '" + action + "'.",
                    "Valid actions: start, stop, status, export_e2e."
            );
        };
    }

    public synchronized JsonObject start(String name) {
        steps.clear();
        sessionName = sanitizeFileName(name);
        startedAtMs = System.currentTimeMillis();
        lastScreen = "none";
        lastHotbarSlot = -1;
        lastWaypoint = null;
        recording = true;
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("recording", true);
        res.addProperty("name", sessionName);
        return res;
    }

    public synchronized JsonObject stop(boolean export) {
        boolean wasRecording = recording;
        recording = false;
        JsonObject res = buildSummaryJson();
        res.addProperty("wasRecording", wasRecording);
        if (export && !steps.isEmpty()) {
            Path saved = writeE2eSpec(sessionName);
            if (saved != null) {
                res.addProperty("exportedPath", saved.toAbsolutePath().toString());
            }
        }
        return res;
    }

    public synchronized JsonObject status() {
        return buildSummaryJson();
    }

    public synchronized JsonObject exportE2e(String name) {
        String clean = sanitizeFileName(name);
        JsonObject spec = buildE2eSpec(clean);
        Path saved = writeE2eSpec(clean);
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("name", clean);
        res.addProperty("stepCount", steps.size());
        if (saved != null) {
            res.addProperty("exportedPath", saved.toAbsolutePath().toString());
        }
        res.add("spec", spec);
        return res;
    }

    public void recordToolAction(String kind, JsonObject detail) {
        if (!recording) return;
        addStep(kind, detail);
    }

    private synchronized void addStep(String kind, JsonObject detail) {
        if (!recording || steps.size() >= MAX_STEPS) return;
        long elapsed = Math.max(0L, System.currentTimeMillis() - startedAtMs);
        steps.add(new RecordedStep(elapsed, kind, detail));
    }

    private void onClientTick(Minecraft mc) {
        if (!recording) return;
        String screenNow = mc.screen != null ? mc.screen.getClass().getSimpleName() : "none";
        if (!screenNow.equals(lastScreen)) {
            JsonObject d = new JsonObject();
            d.addProperty("from", lastScreen);
            d.addProperty("to", screenNow);
            if (mc.screen != null && mc.screen.getTitle() != null) {
                d.addProperty("title", HudContextScanner.sanitizeText(mc.screen.getTitle().getString()));
            }
            lastScreen = screenNow;
            addStep("screen_change", d);
        }

        if (mc.player != null) {
            int slotNow = mc.player.getInventory().getSelectedSlot();
            if (lastHotbarSlot != -1 && slotNow != lastHotbarSlot) {
                JsonObject d = new JsonObject();
                d.addProperty("fromSlot", lastHotbarSlot);
                d.addProperty("toSlot", slotNow);
                addStep("select_slot", d);
            }
            lastHotbarSlot = slotNow;

            Vec3 posNow = mc.player.position();
            if (lastWaypoint == null || posNow.distanceToSqr(lastWaypoint) >= 4.0) {
                JsonObject d = new JsonObject();
                d.addProperty("x", JsonUtil.round3(posNow.x));
                d.addProperty("y", JsonUtil.round3(posNow.y));
                d.addProperty("z", JsonUtil.round3(posNow.z));
                lastWaypoint = posNow;
                addStep("waypoint", d);
            }
        }
    }

    private JsonObject buildSummaryJson() {
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("recording", recording);
        res.addProperty("name", sessionName);
        res.addProperty("stepCount", steps.size());
        JsonArray arr = new JsonArray();
        for (RecordedStep s : steps) {
            arr.add(s.toJson());
        }
        res.add("steps", arr);
        return res;
    }

    public JsonObject buildE2eSpec(String name) {
        JsonObject spec = new JsonObject();
        spec.addProperty("name", name);
        spec.addProperty("schemaVersion", 1);
        spec.addProperty("screenshotOnFailure", true);
        JsonArray e2eSteps = new JsonArray();
        for (RecordedStep s : steps) {
            JsonObject step = new JsonObject();
            switch (s.kind()) {
                case "select_slot" -> {
                    step.addProperty("tool", "interact_world");
                    JsonObject a = new JsonObject();
                    a.addProperty("action", "select_slot");
                    a.addProperty("hotbarSlot", JsonUtil.getInt(s.detail(), "toSlot", 0));
                    step.add("arguments", a);
                    e2eSteps.add(step);
                }
                case "waypoint" -> {
                    step.addProperty("tool", "move_to");
                    JsonObject a = new JsonObject();
                    a.addProperty("x", JsonUtil.getDouble(s.detail(), "x", 0));
                    a.addProperty("y", JsonUtil.getDouble(s.detail(), "y", 0));
                    a.addProperty("z", JsonUtil.getDouble(s.detail(), "z", 0));
                    a.addProperty("pathfind", true);
                    step.add("arguments", a);
                    e2eSteps.add(step);
                }
                case "screen_change" -> {
                    String to = JsonUtil.getString(s.detail(), "to", "none");
                    if (!"none".equals(to)) {
                        step.addProperty("tool", "wait_for");
                        JsonObject a = new JsonObject();
                        a.addProperty("event", "gui_open");
                        a.addProperty("filter", to);
                        a.addProperty("timeoutMs", 4000);
                        step.add("arguments", a);
                        e2eSteps.add(step);
                    }
                }
                case "chat_received" -> {
                    String txt = JsonUtil.getString(s.detail(), "text", "");
                    if (!txt.isBlank()) {
                        step.addProperty("assertChatContains", txt.length() > 60 ? txt.substring(0, 60) : txt);
                        e2eSteps.add(step);
                    }
                }
                default -> {
                    step.addProperty("recordedKind", s.kind());
                    step.add("detail", s.detail());
                    e2eSteps.add(step);
                }
            }
        }
        spec.add("steps", e2eSteps);
        return spec;
    }

    private Path writeE2eSpec(String name) {
        try {
            Path dir = FabricLoader.getInstance().getConfigDir().resolve("mcmcp_tests");
            Files.createDirectories(dir);
            Path file = dir.resolve(name + ".json");
            Files.writeString(file, JsonUtil.PRETTY_GSON.toJson(buildE2eSpec(name)), StandardCharsets.UTF_8);
            return file;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String sanitizeFileName(String raw) {
        if (raw == null || raw.isBlank()) return "recorded_flow";
        String clean = raw.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
        return clean.isEmpty() ? "recorded_flow" : clean;
    }
}