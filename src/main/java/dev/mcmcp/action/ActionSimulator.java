package dev.mcmcp.action;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.config.McpConfig;
import dev.mcmcp.core.MainThreadDispatcher;
import dev.mcmcp.core.SafetyGuard;
import dev.mcmcp.mixin.MinecraftMixin;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.class_1011;
import net.minecraft.class_11905;
import net.minecraft.class_11908;
import net.minecraft.class_11909;
import net.minecraft.class_11910;
import net.minecraft.class_1268;
import net.minecraft.class_1269;
import net.minecraft.class_1297;
import net.minecraft.class_1703;
import net.minecraft.class_1713;
import net.minecraft.class_2338;
import net.minecraft.class_2350;
import net.minecraft.class_243;
import net.minecraft.class_310;
import net.minecraft.class_318;
import net.minecraft.class_3532;
import net.minecraft.class_3965;
import net.minecraft.class_437;
import net.minecraft.class_636;
import net.minecraft.class_638;
import net.minecraft.class_746;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class ActionSimulator {
    private static final ConcurrentHashMap<String, AtomicInteger> VIRTUAL_HELD_KEYS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, AtomicInteger> VIRTUAL_CLICKS = new ConcurrentHashMap<>();

    private record MoveGoal(double x, double y, double z, double tolerance, int remainingTicks, boolean sprint, boolean autoJump) {}

    private final McpConfig config;
    private final MainThreadDispatcher dispatcher;
    private final SafetyGuard safetyGuard;
    private volatile MoveGoal activeMoveGoal = null;
    private volatile String lastMoveStatus = "idle";

    public ActionSimulator(McpConfig config, MainThreadDispatcher dispatcher, SafetyGuard safetyGuard) {
        this.config = config;
        this.dispatcher = dispatcher;
        this.safetyGuard = safetyGuard;
        this.safetyGuard.registerStopHook(this::emergencyReleaseAll);
    }

    public void registerHooks() {
        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
    }

    public static boolean isVirtualKeyDown(String keyMappingName) {
        if (keyMappingName == null) return false;
        AtomicInteger ticks = VIRTUAL_HELD_KEYS.get(keyMappingName);
        return ticks != null && ticks.get() != 0;
    }

    public static boolean consumeVirtualClick(String keyMappingName) {
        if (keyMappingName == null) return false;
        AtomicInteger clicks = VIRTUAL_CLICKS.get(keyMappingName);
        if (clicks == null) return false;
        while (true) {
            int cur = clicks.get();
            if (cur <= 0) return false;
            if (clicks.compareAndSet(cur, cur - 1)) {
                return true;
            }
        }
    }

    public void emergencyReleaseAll() {
        VIRTUAL_HELD_KEYS.clear();
        VIRTUAL_CLICKS.clear();
        activeMoveGoal = null;
        lastMoveStatus = "stopped_by_kill_switch";
    }

    private void onClientTick(class_310 mc) {
        if (safetyGuard.isKillSwitchActive()) {
            if (!VIRTUAL_HELD_KEYS.isEmpty() || activeMoveGoal != null) {
                emergencyReleaseAll();
            }
            return;
        }

        // Decrement timed key holds (negative means indefinite until released)
        VIRTUAL_HELD_KEYS.forEach((key, counter) -> {
            int val = counter.get();
            if (val > 0) {
                int next = counter.decrementAndGet();
                if (next <= 0) {
                    VIRTUAL_HELD_KEYS.remove(key, counter);
                }
            }
        });

        // Tick moveTo goal if active
        MoveGoal goal = activeMoveGoal;
        if (goal != null) {
            tickMoveGoal(mc, goal);
        }
    }

    private void tickMoveGoal(class_310 mc, MoveGoal goal) {
        class_746 player = mc.field_1724;
        if (player == null || mc.field_1687 == null) {
            stopMoveGoal("aborted_no_player");
            return;
        }
        double dx = goal.x() - player.method_23317();
        double dz = goal.z() - player.method_23321();
        double horizDist = Math.hypot(dx, dz);

        if (horizDist <= goal.tolerance()) {
            stopMoveGoal("arrived");
            return;
        }
        if (goal.remainingTicks() <= 1) {
            stopMoveGoal("timeout");
            return;
        }

        float targetYaw = (float) (class_3532.method_15349(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        player.method_36456(targetYaw);
        player.method_5847(targetYaw);

        VIRTUAL_HELD_KEYS.put("key.forward", new AtomicInteger(2));
        if (goal.sprint()) {
            VIRTUAL_HELD_KEYS.put("key.sprint", new AtomicInteger(2));
        }
        if (goal.autoJump() && player.field_5976 && player.method_24828()) {
            VIRTUAL_HELD_KEYS.put("key.jump", new AtomicInteger(2));
        }

        activeMoveGoal = new MoveGoal(
                goal.x(), goal.y(), goal.z(),
                goal.tolerance(),
                goal.remainingTicks() - 1,
                goal.sprint(),
                goal.autoJump()
        );
    }

    private void stopMoveGoal(String status) {
        activeMoveGoal = null;
        lastMoveStatus = status;
        VIRTUAL_HELD_KEYS.remove("key.forward");
        VIRTUAL_HELD_KEYS.remove("key.sprint");
        VIRTUAL_HELD_KEYS.remove("key.jump");
    }

    private void assertAllowed() {
        if (!config.allowInputSimulation) {
            throw new IllegalStateException("Input simulation is disabled in config/mcmcp.json (allowInputSimulation=false)");
        }
        if (safetyGuard.isKillSwitchActive()) {
            throw new IllegalStateException("Action blocked: MCP Kill Switch is active. Resume via /mcmcp resume or emergency_stop tool.");
        }
    }

    public JsonObject getActiveState() {
        JsonObject o = new JsonObject();
        o.addProperty("allowInputSimulation", config.allowInputSimulation);
        o.addProperty("moveStatus", lastMoveStatus);
        if (activeMoveGoal != null) {
            JsonObject mg = new JsonObject();
            mg.addProperty("x", activeMoveGoal.x());
            mg.addProperty("y", activeMoveGoal.y());
            mg.addProperty("z", activeMoveGoal.z());
            mg.addProperty("remainingTicks", activeMoveGoal.remainingTicks());
            o.add("activeMoveGoal", mg);
        }
        JsonObject held = new JsonObject();
        VIRTUAL_HELD_KEYS.forEach((k, v) -> held.addProperty(k, v.get()));
        o.add("heldKeys", held);
        return o;
    }

    public JsonObject lookAt(Double yaw, Double pitch, Double x, Double y, Double z, Integer entityId) {
        assertAllowed();
        return dispatcher.call(() -> {
            class_310 mc = class_310.method_1551();
            class_746 player = requirePlayer(mc);
            float newYaw;
            float newPitch;

            if (entityId != null) {
                class_638 level = requireLevel(mc);
                class_1297 target = level.method_8469(entityId);
                if (target == null) {
                    throw new IllegalArgumentException("Entity not found: " + entityId);
                }
                class_243 aim = target.method_33571();
                float[] rot = computeLookAngles(player.method_33571(), aim);
                newYaw = rot[0];
                newPitch = rot[1];
            } else if (x != null && y != null && z != null) {
                float[] rot = computeLookAngles(player.method_33571(), new class_243(x, y, z));
                newYaw = rot[0];
                newPitch = rot[1];
            } else if (yaw != null || pitch != null) {
                newYaw = yaw != null ? yaw.floatValue() : player.method_36454();
                newPitch = pitch != null ? class_3532.method_15363(pitch.floatValue(), -90f, 90f) : player.method_36455();
            } else {
                throw new IllegalArgumentException("Provide (yaw/pitch), (x,y,z), or entityId.");
            }

            player.method_36456(newYaw);
            player.method_5847(newYaw);
            player.method_36457(newPitch);

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("yaw", newYaw);
            res.addProperty("pitch", newPitch);
            return res;
        });
    }

    public JsonObject controlKey(String action, String keyAlias, int durationTicks) {
        assertAllowed();
        String act = action == null ? "hold" : action.toLowerCase(Locale.ROOT);
        if ("release_all".equals(act)) {
            VIRTUAL_HELD_KEYS.clear();
            VIRTUAL_CLICKS.clear();
            activeMoveGoal = null;
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("action", "release_all");
            return res;
        }

        String mappingName = resolveKeyMappingName(keyAlias);
        switch (act) {
            case "hold" -> {
                int ticks = durationTicks == 0 ? 20 : durationTicks; // < 0 means indefinite
                VIRTUAL_HELD_KEYS.put(mappingName, new AtomicInteger(ticks));
            }
            case "tap", "click", "press" -> {
                VIRTUAL_CLICKS.computeIfAbsent(mappingName, k -> new AtomicInteger(0)).incrementAndGet();
                VIRTUAL_HELD_KEYS.put(mappingName, new AtomicInteger(Math.max(1, Math.min(durationTicks <= 0 ? 2 : durationTicks, 20))));
            }
            case "release" -> {
                VIRTUAL_HELD_KEYS.remove(mappingName);
                VIRTUAL_CLICKS.remove(mappingName);
            }
            default -> throw new IllegalArgumentException("Unknown key action '" + action + "'. Use: hold, tap, release, release_all");
        }

        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("action", act);
        res.addProperty("keyMapping", mappingName);
        res.addProperty("durationTicks", durationTicks);
        return res;
    }

    public JsonObject moveTo(double x, double y, double z, double tolerance, int maxTicks, boolean sprint, boolean autoJump, boolean cancel) {
        assertAllowed();
        if (cancel) {
            stopMoveGoal("cancelled");
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("status", "cancelled");
            return res;
        }
        int safeTicks = Math.max(10, Math.min(maxTicks <= 0 ? 200 : maxTicks, 2400));
        double safeTol = Math.max(0.25, tolerance <= 0 ? 1.0 : tolerance);
        activeMoveGoal = new MoveGoal(x, y, z, safeTol, safeTicks, sprint, autoJump);
        lastMoveStatus = "moving";

        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("status", "moving");
        res.addProperty("targetX", x);
        res.addProperty("targetY", y);
        res.addProperty("targetZ", z);
        res.addProperty("tolerance", safeTol);
        res.addProperty("maxTicks", safeTicks);
        return res;
    }

    public JsonObject interactWorld(String action, Integer entityId, Integer x, Integer y, Integer z, String face, String handName, Integer hotbarSlot) {
        assertAllowed();
        return dispatcher.call(() -> {
            class_310 mc = class_310.method_1551();
            class_746 player = requirePlayer(mc);
            class_638 level = requireLevel(mc);
            class_636 gameMode = mc.field_1761;
            if (gameMode == null) {
                throw new IllegalStateException("GameMode is null (not in a world).");
            }
            class_1268 hand = "OFF_HAND".equalsIgnoreCase(handName) || "off".equalsIgnoreCase(handName)
                    ? class_1268.field_5810
                    : class_1268.field_5808;

            JsonObject res = new JsonObject();
            String act = action == null ? "" : action.toLowerCase(Locale.ROOT);
            switch (act) {
                case "select_hotbar" -> {
                    if (hotbarSlot == null || hotbarSlot < 0 || hotbarSlot > 8) {
                        throw new IllegalArgumentException("hotbarSlot must be 0..8");
                    }
                    player.method_31548().method_61496(hotbarSlot);
                    res.addProperty("ok", true);
                    res.addProperty("selectedSlot", hotbarSlot);
                    res.addProperty("selectedItem", player.method_31548().method_7391().method_7954().getString());
                }
                case "attack" -> {
                    if (entityId != null) {
                        class_1297 target = level.method_8469(entityId);
                        if (target == null) throw new IllegalArgumentException("Entity not found: " + entityId);
                        gameMode.method_2918(player, target);
                        player.method_6104(class_1268.field_5808);
                        res.addProperty("ok", true);
                        res.addProperty("attackedEntityId", entityId);
                    } else {
                        boolean attacked = ((MinecraftMixin) mc).mcmcp$startAttack();
                        res.addProperty("ok", true);
                        res.addProperty("crosshairAttackTriggered", attacked);
                    }
                }
                case "interact_block", "use_block" -> {
                    if (x == null || y == null || z == null) {
                        throw new IllegalArgumentException("x, y, z are required for interact_block.");
                    }
                    class_2338 pos = new class_2338(x, y, z);
                    class_2350 dir = parseDirection(face);
                    class_243 hitVec = class_243.method_24953(pos).method_1031(dir.method_10148() * 0.5, dir.method_10164() * 0.5, dir.method_10165() * 0.5);
                    class_3965 bhr = new class_3965(hitVec, dir, pos, false);
                    class_1269 ir = gameMode.method_2896(player, hand, bhr);
                    player.method_6104(hand);
                    res.addProperty("ok", true);
                    res.addProperty("result", String.valueOf(ir));
                }
                case "break_block_start" -> {
                    if (x == null || y == null || z == null) {
                        throw new IllegalArgumentException("x, y, z are required for break_block_start.");
                    }
                    class_2338 pos = new class_2338(x, y, z);
                    class_2350 dir = parseDirection(face);
                    boolean started = gameMode.method_2910(pos, dir);
                    player.method_6104(class_1268.field_5808);
                    res.addProperty("ok", true);
                    res.addProperty("started", started);
                }
                case "break_block_stop" -> {
                    gameMode.method_2925();
                    res.addProperty("ok", true);
                }
                case "interact_entity" -> {
                    if (entityId == null) {
                        throw new IllegalArgumentException("entityId is required for interact_entity.");
                    }
                    class_1297 target = level.method_8469(entityId);
                    if (target == null) throw new IllegalArgumentException("Entity not found: " + entityId);
                    class_1269 ir = gameMode.method_2905(player, target, hand);
                    player.method_6104(hand);
                    res.addProperty("ok", true);
                    res.addProperty("result", String.valueOf(ir));
                }
                case "use_item" -> {
                    class_1269 ir = gameMode.method_2919(player, hand);
                    res.addProperty("ok", true);
                    res.addProperty("result", String.valueOf(ir));
                }
                case "start_use" -> {
                    ((MinecraftMixin) mc).mcmcp$startUseItem();
                    res.addProperty("ok", true);
                }
                case "pick_block" -> {
                    ((MinecraftMixin) mc).mcmcp$pickBlock();
                    res.addProperty("ok", true);
                }
                default -> throw new IllegalArgumentException(
                        "Unknown world action '" + action + "'. Use: select_hotbar, attack, interact_block, break_block_start, break_block_stop, interact_entity, use_item, start_use, pick_block");
            }
            return res;
        });
    }

    public JsonObject interactGui(String action, Double x, Double y, Integer button, Integer slotIndex, String clickTypeName, Integer keyCode, Integer modifiers, String text) {
        assertAllowed();
        return dispatcher.call(() -> {
            class_310 mc = class_310.method_1551();
            class_437 screen = mc.field_1755;
            JsonObject res = new JsonObject();
            String act = action == null ? "" : action.toLowerCase(Locale.ROOT);

            switch (act) {
                case "close" -> {
                    if (screen != null) {
                        screen.method_25419();
                    }
                    mc.method_1507(null);
                    res.addProperty("ok", true);
                    res.addProperty("closed", screen != null ? screen.getClass().getName() : "none");
                }
                case "click" -> {
                    if (screen == null) throw new IllegalStateException("No GUI screen is currently open.");
                    if (x == null || y == null) throw new IllegalArgumentException("x and y are required for gui click.");
                    int btn = button != null ? button : 0;
                    int mods = modifiers != null ? modifiers : 0;
                    class_11909 ev = new class_11909(x, y, new class_11910(btn, mods));
                    boolean clicked = screen.method_25402(ev, false);
                    boolean released = screen.method_25406(ev);
                    res.addProperty("ok", true);
                    res.addProperty("mouseClickedHandled", clicked);
                    res.addProperty("mouseReleasedHandled", released);
                }
                case "click_slot" -> {
                    class_746 player = requirePlayer(mc);
                    if (mc.field_1761 == null) throw new IllegalStateException("GameMode is null.");
                    if (slotIndex == null) throw new IllegalArgumentException("slotIndex is required for click_slot.");
                    class_1703 menu = player.field_7512;
                    int btn = button != null ? button : 0;
                    class_1713 ct = parseClickType(clickTypeName);
                    mc.field_1761.method_2906(menu.field_7763, slotIndex, btn, ct, player);
                    res.addProperty("ok", true);
                    res.addProperty("containerId", menu.field_7763);
                    res.addProperty("slotIndex", slotIndex);
                    res.addProperty("clickType", ct.name());
                }
                case "key_press" -> {
                    if (screen == null) throw new IllegalStateException("No GUI screen is currently open.");
                    if (keyCode == null) throw new IllegalArgumentException("keyCode (GLFW key code, e.g. 256=ESC, 257=ENTER) is required.");
                    int mods = modifiers != null ? modifiers : 0;
                    class_11908 ev = new class_11908(keyCode, 0, mods);
                    boolean pressed = screen.method_25404(ev);
                    boolean released = screen.method_16803(ev);
                    res.addProperty("ok", true);
                    res.addProperty("keyPressedHandled", pressed);
                    res.addProperty("keyReleasedHandled", released);
                }
                case "type_text" -> {
                    if (screen == null) throw new IllegalStateException("No GUI screen is currently open.");
                    if (text == null) throw new IllegalArgumentException("text is required for type_text.");
                    int mods = modifiers != null ? modifiers : 0;
                    int accepted = 0;
                    for (int i = 0; i < text.length(); i++) {
                        int cp = text.codePointAt(i);
                        if (Character.isSupplementaryCodePoint(cp)) i++;
                        if (screen.method_25400(new class_11905(cp, mods))) {
                            accepted++;
                        }
                    }
                    res.addProperty("ok", true);
                    res.addProperty("length", text.length());
                    res.addProperty("acceptedChars", accepted);
                }
                default -> throw new IllegalArgumentException("Unknown GUI action '" + action + "'. Use: click, click_slot, key_press, type_text, close");
            }
            return res;
        });
    }

    public JsonObject sendChat(String message) {
        assertAllowed();
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("message cannot be empty.");
        }
        return dispatcher.call(() -> {
            class_310 mc = class_310.method_1551();
            class_746 player = requirePlayer(mc);
            if (player.field_3944 == null) {
                throw new IllegalStateException("Not connected to a server/world.");
            }
            String trimmed = message.trim();
            boolean isCommand = trimmed.startsWith("/");
            if (isCommand) {
                player.field_3944.method_45730(trimmed.substring(1));
            } else {
                player.field_3944.method_45729(trimmed);
            }
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("type", isCommand ? "command" : "chat");
            res.addProperty("sent", trimmed);
            return res;
        });
    }

    public JsonObject captureScreenshot(boolean includeBase64) {
        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        class_310 mc = class_310.method_1551();
        mc.execute(() -> {
            try {
                class_318.method_1663(mc.method_1522(), (class_1011 image) -> {
                    try (image) {
                        Path dir = FabricLoader.getInstance().getGameDir().resolve("screenshots").resolve("mcmcp");
                        Files.createDirectories(dir);
                        Path outFile = dir.resolve("mcp_" + System.currentTimeMillis() + ".png");
                        image.method_4314(outFile);

                        JsonObject res = new JsonObject();
                        res.addProperty("ok", true);
                        res.addProperty("path", outFile.toAbsolutePath().toString());
                        res.addProperty("width", image.method_4307());
                        res.addProperty("height", image.method_4323());
                        if (includeBase64) {
                            byte[] pngBytes = Files.readAllBytes(outFile);
                            res.addProperty("mimeType", "image/png");
                            res.addProperty("base64", Base64.getEncoder().encodeToString(pngBytes));
                        }
                        future.complete(res);
                    } catch (Throwable t) {
                        future.completeExceptionally(t);
                    }
                });
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        try {
            return future.get(8, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new RuntimeException("Screenshot capture failed: " + e.getMessage(), e);
        }
    }

    private static float[] computeLookAngles(class_243 from, class_243 to) {
        double dx = to.field_1352 - from.field_1352;
        double dy = to.field_1351 - from.field_1351;
        double dz = to.field_1350 - from.field_1350;
        double horiz = Math.hypot(dx, dz);
        float yaw = (float) (class_3532.method_15349(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float pitch = (float) -(class_3532.method_15349(dy, horiz) * (180.0 / Math.PI));
        return new float[]{class_3532.method_15393(yaw), class_3532.method_15363(pitch, -90.0f, 90.0f)};
    }

    private static class_2350 parseDirection(String face) {
        if (face == null || face.isBlank()) return class_2350.field_11036;
        return switch (face.toLowerCase(Locale.ROOT)) {
            case "down", "bottom" -> class_2350.field_11033;
            case "north" -> class_2350.field_11043;
            case "south" -> class_2350.field_11035;
            case "west" -> class_2350.field_11039;
            case "east" -> class_2350.field_11034;
            default -> class_2350.field_11036;
        };
    }

    private static class_1713 parseClickType(String name) {
        if (name == null || name.isBlank()) return class_1713.field_7790;
        try {
            return class_1713.valueOf(name.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return class_1713.field_7790;
        }
    }

    private static String resolveKeyMappingName(String alias) {
        if (alias == null || alias.isBlank()) {
            throw new IllegalArgumentException("key cannot be empty.");
        }
        String norm = alias.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "w", "forward", "up" -> "key.forward";
            case "s", "back", "backward", "down" -> "key.back";
            case "a", "left" -> "key.left";
            case "d", "right" -> "key.right";
            case "space", "jump" -> "key.jump";
            case "shift", "sneak", "crouch" -> "key.sneak";
            case "ctrl", "sprint" -> "key.sprint";
            case "attack", "lmb", "left_click" -> "key.attack";
            case "use", "rmb", "right_click" -> "key.use";
            case "drop", "q" -> "key.drop";
            case "swap", "offhand", "f" -> "key.swapOffhand";
            case "inventory", "e" -> "key.inventory";
            case "pick", "mmb" -> "key.pickItem";
            default -> alias.trim();
        };
    }

    private static class_746 requirePlayer(class_310 mc) {
        if (mc.field_1724 == null) throw new IllegalStateException("Player is null (not in a world).");
        return mc.field_1724;
    }

    private static class_638 requireLevel(class_310 mc) {
        if (mc.field_1687 == null) throw new IllegalStateException("Level is null (not in a world).");
        return mc.field_1687;
    }
}