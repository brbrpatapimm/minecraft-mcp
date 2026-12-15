package dev.mcmcp.action;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.NativeImage;
import dev.mcmcp.config.McpConfig;
import dev.mcmcp.core.MainThreadDispatcher;
import dev.mcmcp.core.SafetyGuard;
import dev.mcmcp.mixin.MinecraftMixin;
import dev.mcmcp.scan.HudContextScanner;
import dev.mcmcp.scan.WorldScanner;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class ActionSimulator {
    private static final ConcurrentHashMap<String, AtomicInteger> VIRTUAL_HELD_KEYS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, AtomicInteger> VIRTUAL_CLICKS = new ConcurrentHashMap<>();

    private static final float MAX_YAW_TURN_PER_TICK = 25.0f;

    private record MoveGoal(
            double x, double y, double z,
            double tolerance, int remainingTicks,
            boolean sprint, boolean autoJump,
            List<LocalPathfinder.NodePos> waypoints,
            int waypointIndex
    ) {}

    private final McpConfig config;
    private final MainThreadDispatcher dispatcher;
    private final SafetyGuard safetyGuard;
    private volatile HudContextScanner hudScanner = null;
    private volatile MoveGoal activeMoveGoal = null;
    private volatile String lastMoveStatus = "idle";

    public void setHudScanner(HudContextScanner hudScanner) {
        this.hudScanner = hudScanner;
    }

    public static float stepAngleToward(float currentDeg, float targetDeg, float maxStepDeg) {
        float delta = Mth.wrapDegrees(targetDeg - currentDeg);
        if (Math.abs(delta) <= maxStepDeg) return currentDeg + delta;
        return currentDeg + Math.copySign(maxStepDeg, delta);
    }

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

    private void onClientTick(Minecraft mc) {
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

    private void tickMoveGoal(Minecraft mc, MoveGoal goal) {
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null) {
            stopMoveGoal("aborted_no_player");
            return;
        }
        int wpIdx = goal.waypointIndex();
        List<LocalPathfinder.NodePos> wps = goal.waypoints();
        double targetX = goal.x();
        double targetY = goal.y();
        double targetZ = goal.z();
        if (wps != null && wpIdx < wps.size()) {
            LocalPathfinder.NodePos wp = wps.get(wpIdx);
            double wdx = (wp.x() + 0.5) - player.getX();
            double wdz = (wp.z() + 0.5) - player.getZ();
            if (Math.hypot(wdx, wdz) <= 0.75 && wpIdx < wps.size() - 1) {
                wpIdx++;
                wp = wps.get(wpIdx);
            }
            targetX = wp.x() + 0.5;
            targetY = wp.y();
            targetZ = wp.z() + 0.5;
        }

        double finalDist = Math.hypot(goal.x() - player.getX(), goal.z() - player.getZ());
        if (finalDist <= goal.tolerance() && (wps == null || wpIdx >= wps.size() - 1)) {
            stopMoveGoal("arrived");
            return;
        }
        if (goal.remainingTicks() <= 1) {
            stopMoveGoal("timeout");
            return;
        }

        double dx = targetX - player.getX();
        double dz = targetZ - player.getZ();
        float desiredYaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float smoothYaw = stepAngleToward(player.getYRot(), desiredYaw, MAX_YAW_TURN_PER_TICK);
        player.setYRot(smoothYaw);
        player.setYHeadRot(smoothYaw);

        VIRTUAL_HELD_KEYS.put("key.forward", new AtomicInteger(2));
        if (goal.sprint()) {
            VIRTUAL_HELD_KEYS.put("key.sprint", new AtomicInteger(2));
        }
        boolean needStepUp = targetY > player.getY() + 0.45;
        if (goal.autoJump() && (player.horizontalCollision || needStepUp) && player.onGround()) {
            VIRTUAL_HELD_KEYS.put("key.jump", new AtomicInteger(2));
        }

        activeMoveGoal = new MoveGoal(
                goal.x(), goal.y(), goal.z(),
                goal.tolerance(),
                goal.remainingTicks() - 1,
                goal.sprint(),
                goal.autoJump(),
                wps,
                wpIdx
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
            Minecraft mc = Minecraft.getInstance();
            LocalPlayer player = requirePlayer(mc);
            float newYaw;
            float newPitch;

            if (entityId != null) {
                ClientLevel level = requireLevel(mc);
                Entity target = level.getEntity(entityId);
                if (target == null) {
                    throw new IllegalArgumentException("Entity not found: " + entityId);
                }
                Vec3 aim = target.getEyePosition();
                float[] rot = computeLookAngles(player.getEyePosition(), aim);
                newYaw = rot[0];
                newPitch = rot[1];
            } else if (x != null && y != null && z != null) {
                float[] rot = computeLookAngles(player.getEyePosition(), new Vec3(x, y, z));
                newYaw = rot[0];
                newPitch = rot[1];
            } else if (yaw != null || pitch != null) {
                newYaw = yaw != null ? yaw.floatValue() : player.getYRot();
                newPitch = pitch != null ? Mth.clamp(pitch.floatValue(), -90f, 90f) : player.getXRot();
            } else {
                throw new IllegalArgumentException("Provide (yaw/pitch), (x,y,z), or entityId.");
            }

            player.setYRot(newYaw);
            player.setYHeadRot(newYaw);
            player.setXRot(newPitch);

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
        return moveTo(x, y, z, tolerance, maxTicks, sprint, autoJump, cancel, false);
    }

    public JsonObject moveTo(double x, double y, double z, double tolerance, int maxTicks, boolean sprint, boolean autoJump, boolean cancel, boolean pathfind) {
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

        List<LocalPathfinder.NodePos> waypoints = null;
        LocalPathfinder.PathResult pathRes = null;
        if (pathfind) {
            pathRes = dispatcher.call(() -> {
                Minecraft mc = Minecraft.getInstance();
                if (mc.level == null || mc.player == null) {
                    return new LocalPathfinder.PathResult(false, List.of(), 0, "not_in_world");
                }
                BlockPos startBp = mc.player.blockPosition();
                LocalPathfinder.NodePos start = new LocalPathfinder.NodePos(startBp.getX(), startBp.getY(), startBp.getZ());
                LocalPathfinder.NodePos goal = new LocalPathfinder.NodePos((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
                return LocalPathfinder.findPath(WorldScanner.createLevelGrid(mc.level), start, goal, 32, 2000);
            });
            if (pathRes.waypoints() != null && !pathRes.waypoints().isEmpty()) {
                waypoints = new ArrayList<>(pathRes.waypoints());
            }
        }

        activeMoveGoal = new MoveGoal(x, y, z, safeTol, safeTicks, sprint, autoJump, waypoints, 0);
        lastMoveStatus = "moving";

        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("status", "moving");
        res.addProperty("targetX", x);
        res.addProperty("targetY", y);
        res.addProperty("targetZ", z);
        res.addProperty("tolerance", safeTol);
        res.addProperty("maxTicks", safeTicks);
        res.addProperty("pathfind", pathfind);
        if (pathRes != null) {
            res.addProperty("pathFound", pathRes.found());
            res.addProperty("pathReason", pathRes.reason());
            res.addProperty("waypointCount", pathRes.waypoints().size());
            res.addProperty("expandedNodes", pathRes.expandedNodes());
        }
        return res;
    }

    public JsonObject interactWorld(String action, Integer entityId, Integer x, Integer y, Integer z, String face, String handName, Integer hotbarSlot) {
        assertAllowed();
        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            LocalPlayer player = requirePlayer(mc);
            ClientLevel level = requireLevel(mc);
            MultiPlayerGameMode gameMode = mc.gameMode;
            if (gameMode == null) {
                throw new IllegalStateException("GameMode is null (not in a world).");
            }
            InteractionHand hand = "OFF_HAND".equalsIgnoreCase(handName) || "off".equalsIgnoreCase(handName)
                    ? InteractionHand.OFF_HAND
                    : InteractionHand.MAIN_HAND;
            String beforeScreen = mc.screen != null ? mc.screen.getClass().getSimpleName() : "none";
            String beforeTitle = mc.screen != null ? HudContextScanner.sanitizeText(mc.screen.getTitle().getString()) : "";
            int beforeSlot = player.getInventory().getSelectedSlot();

            JsonObject res = new JsonObject();
            String act = action == null ? "" : action.toLowerCase(Locale.ROOT);
            switch (act) {
                case "select_hotbar", "select_slot" -> {
                    if (hotbarSlot == null || hotbarSlot < 0 || hotbarSlot > 8) {
                        throw new IllegalArgumentException("hotbarSlot must be 0..8");
                    }
                    player.getInventory().setSelectedSlot(hotbarSlot);
                    res.addProperty("ok", true);
                    res.addProperty("selectedSlot", hotbarSlot);
                    res.addProperty("selectedItem", player.getInventory().getSelectedItem().getDisplayName().getString());
                }
                case "attack", "attack_entity" -> {
                    if (entityId != null) {
                        Entity target = level.getEntity(entityId);
                        if (target == null) throw new IllegalArgumentException("Entity not found: " + entityId);
                        gameMode.attack(player, target);
                        player.swing(InteractionHand.MAIN_HAND);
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
                    BlockPos pos = new BlockPos(x, y, z);
                    Direction dir = parseDirection(face);
                    Vec3 hitVec = Vec3.atCenterOf(pos).add(dir.getStepX() * 0.5, dir.getStepY() * 0.5, dir.getStepZ() * 0.5);
                    BlockHitResult bhr = new BlockHitResult(hitVec, dir, pos, false);
                    InteractionResult ir = gameMode.useItemOn(player, hand, bhr);
                    player.swing(hand);
                    res.addProperty("ok", true);
                    res.addProperty("result", String.valueOf(ir));
                }
                case "break_block_start", "break_block" -> {
                    if (x == null || y == null || z == null) {
                        throw new IllegalArgumentException("x, y, z are required for break_block.");
                    }
                    BlockPos pos = new BlockPos(x, y, z);
                    Direction dir = parseDirection(face);
                    boolean started = gameMode.startDestroyBlock(pos, dir);
                    player.swing(InteractionHand.MAIN_HAND);
                    res.addProperty("ok", true);
                    res.addProperty("started", started);
                }
                case "break_block_stop" -> {
                    gameMode.stopDestroyBlock();
                    res.addProperty("ok", true);
                }
                case "interact_entity", "use_entity" -> {
                    if (entityId == null) {
                        throw new IllegalArgumentException("entityId is required for interact_entity.");
                    }
                    Entity target = level.getEntity(entityId);
                    if (target == null) throw new IllegalArgumentException("Entity not found: " + entityId);
                    InteractionResult ir = gameMode.interact(player, target, hand);
                    player.swing(hand);
                    res.addProperty("ok", true);
                    res.addProperty("result", String.valueOf(ir));
                }
                case "use_item" -> {
                    InteractionResult ir = gameMode.useItem(player, hand);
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
            String afterScreen = mc.screen != null ? mc.screen.getClass().getSimpleName() : "none";
            String afterTitle = mc.screen != null ? HudContextScanner.sanitizeText(mc.screen.getTitle().getString()) : "";
            JsonObject receipt = new JsonObject();
            receipt.addProperty("beforeScreen", beforeScreen);
            receipt.addProperty("afterScreen", afterScreen);
            receipt.addProperty("screenChanged", !beforeScreen.equals(afterScreen) || !beforeTitle.equals(afterTitle));
            if (!afterTitle.isEmpty()) receipt.addProperty("afterTitle", afterTitle);
            receipt.addProperty("slotChanged", beforeSlot != player.getInventory().getSelectedSlot());
            res.add("receipt", receipt);
            return res;
        });
    }

    public JsonObject interactGui(String action, Double x, Double y, Integer button, Integer slotIndex, String clickTypeName, Integer keyCode, Integer modifiers, String text) {
        assertAllowed();
        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            Screen screen = mc.screen;
            String beforeScreen = screen != null ? screen.getClass().getSimpleName() : "none";
            String beforeTitle = screen != null && screen.getTitle() != null ? HudContextScanner.sanitizeText(screen.getTitle().getString()) : "";
            int beforeContainerId = (mc.player != null && mc.player.containerMenu != null) ? mc.player.containerMenu.containerId : -1;
            long chatSeqBefore = hudScanner != null ? hudScanner.getLatestChatSeq() : 0L;
            JsonObject res = new JsonObject();
            String act = action == null ? "" : action.toLowerCase(Locale.ROOT);

            switch (act) {
                case "close" -> {
                    if (screen != null) {
                        screen.onClose();
                    }
                    mc.setScreen(null);
                    res.addProperty("ok", true);
                    res.addProperty("closed", screen != null ? screen.getClass().getName() : "none");
                }
                case "click", "click_pos" -> {
                    if (screen == null) throw new IllegalStateException("No GUI screen is currently open.");
                    if (x == null || y == null) throw new IllegalArgumentException("x and y are required for gui click.");
                    int btn = button != null ? button : 0;
                    int mods = modifiers != null ? modifiers : 0;
                    MouseButtonEvent ev = new MouseButtonEvent(x, y, new MouseButtonInfo(btn, mods));
                    boolean clicked = screen.mouseClicked(ev, false);
                    boolean released = screen.mouseReleased(ev);
                    res.addProperty("ok", true);
                    res.addProperty("mouseClickedHandled", clicked);
                    res.addProperty("mouseReleasedHandled", released);
                }
                case "click_slot" -> {
                    LocalPlayer player = requirePlayer(mc);
                    if (mc.gameMode == null) throw new IllegalStateException("GameMode is null.");
                    if (slotIndex == null) throw new IllegalArgumentException("slotIndex is required for click_slot.");
                    AbstractContainerMenu menu = player.containerMenu;
                    int btn = button != null ? button : 0;
                    ClickType ct = parseClickType(clickTypeName);
                    mc.gameMode.handleInventoryMouseClick(menu.containerId, slotIndex, btn, ct, player);
                    res.addProperty("ok", true);
                    res.addProperty("containerId", menu.containerId);
                    res.addProperty("slotIndex", slotIndex);
                    res.addProperty("clickType", ct.name());
                }
                case "key_press", "press_key" -> {
                    if (screen == null) throw new IllegalStateException("No GUI screen is currently open.");
                    if (keyCode == null) throw new IllegalArgumentException("keyCode (GLFW key code, e.g. 256=ESC, 257=ENTER) is required.");
                    int mods = modifiers != null ? modifiers : 0;
                    KeyEvent ev = new KeyEvent(keyCode, 0, mods);
                    boolean pressed = screen.keyPressed(ev);
                    boolean released = screen.keyReleased(ev);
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
                        if (screen.charTyped(new CharacterEvent(cp, mods))) {
                            accepted++;
                        }
                    }
                    res.addProperty("ok", true);
                    res.addProperty("length", text.length());
                    res.addProperty("acceptedChars", accepted);
                }
                default -> throw new IllegalArgumentException("Unknown GUI action '" + action + "'. Use: click, click_slot, key_press, type_text, close");
            }
            Screen afterScreenObj = mc.screen;
            String afterScreen = afterScreenObj != null ? afterScreenObj.getClass().getSimpleName() : "none";
            String afterTitle = afterScreenObj != null && afterScreenObj.getTitle() != null
                    ? HudContextScanner.sanitizeText(afterScreenObj.getTitle().getString())
                    : "";
            int afterContainerId = (mc.player != null && mc.player.containerMenu != null) ? mc.player.containerMenu.containerId : -1;
            JsonObject receipt = new JsonObject();
            receipt.addProperty("beforeScreen", beforeScreen);
            receipt.addProperty("afterScreen", afterScreen);
            receipt.addProperty("screenChanged", !beforeScreen.equals(afterScreen) || !beforeTitle.equals(afterTitle));
            if (!beforeTitle.isEmpty()) receipt.addProperty("beforeTitle", beforeTitle);
            if (!afterTitle.isEmpty()) receipt.addProperty("afterTitle", afterTitle);
            receipt.addProperty("beforeContainerId", beforeContainerId);
            receipt.addProperty("afterContainerId", afterContainerId);
            receipt.addProperty("containerChanged", beforeContainerId != afterContainerId);
            if (mc.player != null && mc.player.containerMenu != null && !mc.player.containerMenu.getCarried().isEmpty()) {
                receipt.add("carried", WorldScanner.serializeItemStack(mc.player.containerMenu.getCarried()));
            }
            if (chatSeqBefore > 0) {
                receipt.addProperty("chatSeqBefore", chatSeqBefore);
            }
            res.add("receipt", receipt);
            return res;
        });
    }

    public JsonObject sendChat(String message) {
        return sendChat(message, false, false);
    }

    public JsonObject sendChat(String message, boolean localOnly, boolean overlay) {
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("message cannot be empty.");
        }
        if (!localOnly) {
            safetyGuard.requireInputAllowed();
        }
        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            LocalPlayer player = requirePlayer(mc);
            String trimmed = message.trim();
            if (localOnly) {
                player.displayClientMessage(Component.literal(trimmed), overlay);
                JsonObject res = new JsonObject();
                res.addProperty("ok", true);
                res.addProperty("type", overlay ? "local_actionbar" : "local_chat");
                res.addProperty("localOnly", true);
                res.addProperty("displayed", trimmed);
                return res;
            }
            if (player.connection == null) {
                throw new IllegalStateException("Not connected to a server/world.");
            }
            long chatSeqBefore = hudScanner != null ? hudScanner.getLatestChatSeq() : 0L;
            String beforeScreen = mc.screen != null ? mc.screen.getClass().getSimpleName() : "none";
            String dimension = mc.level != null ? mc.level.dimension().identifier().toString() : "none";
            boolean isCommand = trimmed.startsWith("/");
            if (isCommand) {
                player.connection.sendCommand(trimmed.substring(1));
            } else {
                player.connection.sendChat(trimmed);
            }
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("type", isCommand ? "command" : "chat");
            res.addProperty("localOnly", false);
            res.addProperty("sent", trimmed);
            JsonObject receipt = new JsonObject();
            receipt.addProperty("chatSeqBefore", chatSeqBefore);
            receipt.addProperty("beforeScreen", beforeScreen);
            receipt.addProperty("dimension", dimension);
            receipt.addProperty("hint", "Pass chatSeqBefore as sinceSeq to wait_for(event='chat_match') to guarantee zero missed responses.");
            res.add("receipt", receipt);
            return res;
        });
    }

    public JsonObject captureScreenshot(boolean includeBase64) {
        return captureScreenshot(includeBase64, false);
    }

    private record MarkedEntity(int mark, int id, String uuid, String type, String name, double dist, int screenX, int screenY) {}

    public JsonObject captureScreenshot(boolean includeBase64, boolean marks) {
        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            try {
                final List<MarkedEntity> projectedMarks = new ArrayList<>();
                if (marks && mc.level != null && mc.player != null && mc.gameRenderer != null) {
                    int fbW = mc.getMainRenderTarget().width;
                    int fbH = mc.getMainRenderTarget().height;
                    collectVisibleMarks(mc, fbW, fbH, projectedMarks);
                }
                Screenshot.takeScreenshot(mc.getMainRenderTarget(), (NativeImage image) -> {
                    try (image) {
                        if (marks && !projectedMarks.isEmpty()) {
                            for (MarkedEntity m : projectedMarks) {
                                drawEntityMarkBadge(image, m.screenX(), m.screenY(), m.mark());
                            }
                        }
                        Path dir = FabricLoader.getInstance().getGameDir().resolve("screenshots").resolve("mcmcp");
                        Files.createDirectories(dir);
                        Path outFile = dir.resolve("mcp_" + System.currentTimeMillis() + ".png");
                        image.writeToFile(outFile);

                        JsonObject res = new JsonObject();
                        res.addProperty("ok", true);
                        res.addProperty("path", outFile.toAbsolutePath().toString());
                        res.addProperty("width", image.getWidth());
                        res.addProperty("height", image.getHeight());
                        if (marks) {
                            JsonArray arr = new JsonArray();
                            for (MarkedEntity m : projectedMarks) {
                                JsonObject o = new JsonObject();
                                o.addProperty("mark", m.mark());
                                o.addProperty("id", m.id());
                                o.addProperty("uuid", m.uuid());
                                o.addProperty("type", m.type());
                                o.addProperty("name", m.name());
                                o.addProperty("dist", Math.round(m.dist() * 100.0) / 100.0);
                                o.addProperty("screenX", m.screenX());
                                o.addProperty("screenY", m.screenY());
                                arr.add(o);
                            }
                            res.add("markedEntities", arr);
                            res.addProperty("markCount", arr.size());
                        }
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

    private static void collectVisibleMarks(Minecraft mc, int fbW, int fbH, List<MarkedEntity> out) {
        var cam = mc.gameRenderer.getMainCamera();
        Vec3 camPos = cam.position();
        double yawRad = Math.toRadians(cam.yRot());
        double pitchRad = Math.toRadians(cam.xRot());
        // Camera basis vectors in Minecraft world space (+Z south at yaw=0, -X east, +Y up)
        Vec3 forward = new Vec3(-Math.sin(yawRad) * Math.cos(pitchRad), -Math.sin(pitchRad), Math.cos(yawRad) * Math.cos(pitchRad));
        Vec3 right = new Vec3(-Math.cos(yawRad), 0.0, -Math.sin(yawRad));
        Vec3 up = right.cross(forward).normalize();
        double fovDeg = mc.options.fov().get();
        double tanHalfFovY = Math.tan(Math.toRadians(fovDeg) * 0.5);
        double aspect = (double) Math.max(1, fbW) / (double) Math.max(1, fbH);
        double tanHalfFovX = tanHalfFovY * aspect;

        List<Entity> candidates = new ArrayList<>();
        for (Entity e : mc.level.entitiesForRendering()) {
            if (e == mc.player || !e.isAlive()) continue;
            if (!(e instanceof LivingEntity)) continue;
            double dist = e.position().distanceTo(camPos);
            if (dist <= 32.0) candidates.add(e);
        }
        candidates.sort((a, b) -> Double.compare(a.position().distanceToSqr(camPos), b.position().distanceToSqr(camPos)));

        int markNum = 1;
        for (Entity e : candidates) {
            if (markNum > 20) break;
            Vec3 target = e.position().add(0, e.getBbHeight() * 0.65, 0);
            Vec3 rel = target.subtract(camPos);
            double depth = rel.dot(forward);
            if (depth <= 0.4) continue;
            double rx = rel.dot(right) / (depth * tanHalfFovX);
            double ry = rel.dot(up) / (depth * tanHalfFovY);
            if (Math.abs(rx) > 0.96 || Math.abs(ry) > 0.96) continue;
            int px = (int) Math.round((rx * 0.5 + 0.5) * fbW);
            int py = (int) Math.round((0.5 - ry * 0.5) * fbH);
            String typeId = net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString();
            String name = HudContextScanner.sanitizeText(e.getDisplayName().getString());
            out.add(new MarkedEntity(markNum++, e.getId(), e.getStringUUID(), typeId, name, rel.length(), px, py));
        }
    }

    private static final String[] DIGIT_FONT_3X5 = {
            "111101101101111", // 0
            "010110010010111", // 1
            "111001111100111", // 2
            "111001111001111", // 3
            "101101111001001", // 4
            "111100111001111", // 5
            "111100111101111", // 6
            "111001001001001", // 7
            "111101111101111", // 8
            "111101111001111"  // 9
    };

    private static void drawEntityMarkBadge(NativeImage img, int cx, int cy, int num) {
        String text = Integer.toString(num);
        int scale = Math.max(2, img.getHeight() / 360);
        int charW = 3 * scale;
        int charH = 5 * scale;
        int gap = scale;
        int pad = 2 * scale;
        int boxW = text.length() * charW + Math.max(0, text.length() - 1) * gap + pad * 2;
        int boxH = charH + pad * 2;
        int x0 = Math.max(1, Math.min(img.getWidth() - boxW - 2, cx - boxW / 2));
        int y0 = Math.max(1, Math.min(img.getHeight() - boxH - 2, cy - boxH / 2));

        int bg = 0xE610141C;      // dark badge (ARGB)
        int border = 0xFFFFD43B;  // bright amber border
        int fg = 0xFFFFFFFF;      // white digits
        for (int y = y0; y < y0 + boxH; y++) {
            for (int x = x0; x < x0 + boxW; x++) {
                boolean isBorder = (x == x0 || x == x0 + boxW - 1 || y == y0 || y == y0 + boxH - 1);
                img.setPixel(x, y, isBorder ? border : bg);
            }
        }
        int cursorX = x0 + pad;
        int cursorY = y0 + pad;
        for (int i = 0; i < text.length(); i++) {
            int d = text.charAt(i) - '0';
            if (d >= 0 && d <= 9) {
                String bits = DIGIT_FONT_3X5[d];
                for (int gy = 0; gy < 5; gy++) {
                    for (int gx = 0; gx < 3; gx++) {
                        if (bits.charAt(gy * 3 + gx) == '1') {
                            for (int sy = 0; sy < scale; sy++) {
                                for (int sx = 0; sx < scale; sx++) {
                                    int px = cursorX + gx * scale + sx;
                                    int py = cursorY + gy * scale + sy;
                                    if (px >= 0 && px < img.getWidth() && py >= 0 && py < img.getHeight()) {
                                        img.setPixel(px, py, fg);
                                    }
                                }
                            }
                        }
                    }
                }
            }
            cursorX += charW + gap;
        }
    }

    private static float[] computeLookAngles(Vec3 from, Vec3 to) {
        double dx = to.x - from.x;
        double dy = to.y - from.y;
        double dz = to.z - from.z;
        double horiz = Math.hypot(dx, dz);
        float yaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float pitch = (float) -(Mth.atan2(dy, horiz) * (180.0 / Math.PI));
        return new float[]{Mth.wrapDegrees(yaw), Mth.clamp(pitch, -90.0f, 90.0f)};
    }

    private static Direction parseDirection(String face) {
        if (face == null || face.isBlank()) return Direction.UP;
        return switch (face.toLowerCase(Locale.ROOT)) {
            case "down", "bottom" -> Direction.DOWN;
            case "north" -> Direction.NORTH;
            case "south" -> Direction.SOUTH;
            case "west" -> Direction.WEST;
            case "east" -> Direction.EAST;
            default -> Direction.UP;
        };
    }

    private static ClickType parseClickType(String name) {
        if (name == null || name.isBlank()) return ClickType.PICKUP;
        try {
            return ClickType.valueOf(name.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return ClickType.PICKUP;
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

    private static LocalPlayer requirePlayer(Minecraft mc) {
        if (mc.player == null) throw new IllegalStateException("Player is null (not in a world).");
        return mc.player;
    }

    private static ClientLevel requireLevel(Minecraft mc) {
        if (mc.level == null) throw new IllegalStateException("Level is null (not in a world).");
        return mc.level;
    }
}