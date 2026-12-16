package dev.mcmcp.action;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.NativeImage;
import dev.mcmcp.config.McpConfig;
import dev.mcmcp.core.JsonUtil;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

public final class ActionSimulator {
    private static final int MOVE_HISTORY_CAPACITY = 16;
    private static final float MAX_YAW_TURN_PER_TICK = 25.0f;
    private static final int ROLLING_SEGMENT_STEP = 24;
    private static final int MAX_ROLLING_REPLANS = 16;
    private static final int STUCK_CHECK_TICKS = 40;
    private static final double STUCK_MIN_MOVEMENT = 0.25;

    private static final class HeldKeyEntry {
        final AtomicInteger remainingTicks;
        final long ownerLeaseId;

        HeldKeyEntry(int ticks, long ownerLeaseId) {
            this.remainingTicks = new AtomicInteger(ticks);
            this.ownerLeaseId = ownerLeaseId;
        }
    }

    private static final class ClickEntry {
        final AtomicInteger clicks;
        volatile long ownerLeaseId;

        ClickEntry(int initialClicks, long ownerLeaseId) {
            this.clicks = new AtomicInteger(initialClicks);
            this.ownerLeaseId = ownerLeaseId;
        }
    }

    public record MoveTerminal(
            long moveId,
            String state,
            long finishedAtMs,
            double targetX,
            double targetY,
            double targetZ,
            double finalX,
            double finalY,
            double finalZ,
            double distanceToTarget,
            int remainingTicks
    ) {
        public boolean arrived() {
            return "arrived".equals(state);
        }

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("moveId", moveId);
            o.addProperty("moveState", state);
            o.addProperty("arrived", arrived());
            o.addProperty("finishedAtMs", finishedAtMs);
            o.addProperty("targetX", JsonUtil.round3(targetX));
            o.addProperty("targetY", JsonUtil.round3(targetY));
            o.addProperty("targetZ", JsonUtil.round3(targetZ));
            if (!Double.isNaN(finalX)) {
                o.addProperty("finalX", JsonUtil.round3(finalX));
                o.addProperty("finalY", JsonUtil.round3(finalY));
                o.addProperty("finalZ", JsonUtil.round3(finalZ));
            }
            if (!Double.isNaN(distanceToTarget)) {
                o.addProperty("distanceToTarget", JsonUtil.round3(distanceToTarget));
            }
            o.addProperty("remainingTicks", remainingTicks);
            return o;
        }
    }

    private record MoveGoal(
            long moveId,
            long ownerLeaseId,
            double x, double y, double z,
            double tolerance, int remainingTicks,
            boolean sprint, boolean autoJump,
            boolean pathfind,
            int replanCount,
            int stuckTicks,
            double lastCheckX,
            double lastCheckZ,
            List<LocalPathfinder.NodePos> waypoints,
            int waypointIndex,
            CompletableFuture<MoveTerminal> terminalFuture
    ) {}

    private static final ConcurrentHashMap<String, HeldKeyEntry> VIRTUAL_HELD_KEYS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, ClickEntry> VIRTUAL_CLICKS = new ConcurrentHashMap<>();

    private final McpConfig config;
    private final MainThreadDispatcher dispatcher;
    private final SafetyGuard safetyGuard;
    private final Object moveLock = new Object();
    private final AtomicLong nextMoveId = new AtomicLong(1L);
    private final Map<Long, MoveTerminal> moveHistory = new LinkedHashMap<>(MOVE_HISTORY_CAPACITY + 1, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, MoveTerminal> eldest) {
            return size() > MOVE_HISTORY_CAPACITY;
        }
    };
    private volatile HudContextScanner hudScanner = null;
    private volatile MoveGoal activeMoveGoal = null;
    private volatile MoveTerminal lastMoveTerminal = null;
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
        this.safetyGuard.registerLeaseExpiryHook(this::releaseLeaseOwned);
    }

    public void registerHooks() {
        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
    }

    public static boolean isVirtualKeyDown(String keyMappingName) {
        if (keyMappingName == null) return false;
        HeldKeyEntry entry = VIRTUAL_HELD_KEYS.get(keyMappingName);
        return entry != null && entry.remainingTicks.get() != 0;
    }

    public static boolean consumeVirtualClick(String keyMappingName) {
        if (keyMappingName == null) return false;
        ClickEntry entry = VIRTUAL_CLICKS.get(keyMappingName);
        if (entry == null) return false;
        while (true) {
            int cur = entry.clicks.get();
            if (cur <= 0) return false;
            if (entry.clicks.compareAndSet(cur, cur - 1)) {
                return true;
            }
        }
    }

    public static void clearAllVirtualInputsForTest() {
        VIRTUAL_HELD_KEYS.clear();
        VIRTUAL_CLICKS.clear();
    }

    public void emergencyReleaseAll() {
        VIRTUAL_HELD_KEYS.clear();
        VIRTUAL_CLICKS.clear();
        synchronized (moveLock) {
            if (activeMoveGoal != null) {
                completeGoalLocked(activeMoveGoal, "stopped_by_kill_switch", Double.NaN, Double.NaN, Double.NaN, Double.NaN);
            } else {
                lastMoveStatus = "stopped_by_kill_switch";
            }
        }
    }

    /**
     * Releases ONLY virtual keys, pending clicks, and active movement owned by an expired/revoked lease.
     * Non-leased (ownerLeaseId == 0) or other-lease inputs are preserved.
     */
    public void releaseLeaseOwned(long expiredLeaseId) {
        if (expiredLeaseId <= 0L) return;
        VIRTUAL_HELD_KEYS.entrySet().removeIf(e -> e.getValue().ownerLeaseId == expiredLeaseId);
        VIRTUAL_CLICKS.entrySet().removeIf(e -> e.getValue().ownerLeaseId == expiredLeaseId);
        synchronized (moveLock) {
            if (activeMoveGoal != null && activeMoveGoal.ownerLeaseId() == expiredLeaseId) {
                completeGoalLocked(activeMoveGoal, "lease_expired", Double.NaN, Double.NaN, Double.NaN, Double.NaN);
                releaseMovementKeysForLease(expiredLeaseId);
            }
        }
    }

    private void releaseMovementKeysForLease(long leaseId) {
        for (String k : List.of("key.forward", "key.sprint", "key.jump")) {
            if (leaseId <= 0L) {
                VIRTUAL_HELD_KEYS.remove(k);
            } else {
                VIRTUAL_HELD_KEYS.computeIfPresent(k, (key, entry) -> entry.ownerLeaseId == leaseId ? null : entry);
            }
        }
    }

    private void onClientTick(Minecraft mc) {
        safetyGuard.checkLeaseExpiry();

        if (safetyGuard.isKillSwitchActive()) {
            if (!VIRTUAL_HELD_KEYS.isEmpty() || activeMoveGoal != null) {
                emergencyReleaseAll();
            }
            return;
        }

        tickKeyTimers();

        MoveGoal goal;
        synchronized (moveLock) {
            goal = activeMoveGoal;
        }
        if (goal != null) {
            tickMoveGoal(mc, goal);
        }
    }

    /**
     * Deterministic tick hook for unit tests without a live Minecraft client.
     */
    public void tickWatchdogAndKeysForTest() {
        safetyGuard.checkLeaseExpiry();
        if (safetyGuard.isKillSwitchActive()) {
            emergencyReleaseAll();
            return;
        }
        tickKeyTimers();
    }

    /**
     * Deterministic movement tick for unit tests without a live Minecraft client.
     */
    public void tickMoveStepForTest(double playerX, double playerY, double playerZ) {
        safetyGuard.checkLeaseExpiry();
        if (safetyGuard.isKillSwitchActive()) {
            emergencyReleaseAll();
            return;
        }
        MoveGoal goal;
        synchronized (moveLock) {
            goal = activeMoveGoal;
        }
        if (goal == null) return;
        double finalDist = Math.hypot(goal.x() - playerX, goal.z() - playerZ);
        synchronized (moveLock) {
            if (activeMoveGoal == null || activeMoveGoal.moveId() != goal.moveId()) {
                return;
            }
            if (finalDist <= goal.tolerance()) {
                completeGoalLocked(goal, "arrived", playerX, playerY, playerZ, finalDist);
                releaseMovementKeysForLease(goal.ownerLeaseId());
                return;
            }
            if (goal.remainingTicks() <= 1) {
                completeGoalLocked(goal, "timeout", playerX, playerY, playerZ, finalDist);
                releaseMovementKeysForLease(goal.ownerLeaseId());
                return;
            }
            VIRTUAL_HELD_KEYS.put("key.forward", new HeldKeyEntry(2, goal.ownerLeaseId()));
            if (goal.sprint()) {
                VIRTUAL_HELD_KEYS.put("key.sprint", new HeldKeyEntry(2, goal.ownerLeaseId()));
            }
            activeMoveGoal = new MoveGoal(
                    goal.moveId(), goal.ownerLeaseId(),
                    goal.x(), goal.y(), goal.z(),
                    goal.tolerance(), goal.remainingTicks() - 1,
                    goal.sprint(), goal.autoJump(),
                    goal.pathfind(), goal.replanCount(),
                    goal.stuckTicks(), goal.lastCheckX(), goal.lastCheckZ(),
                    goal.waypoints(), goal.waypointIndex(),
                    goal.terminalFuture()
            );
        }
    }

    private void tickKeyTimers() {
        VIRTUAL_HELD_KEYS.forEach((key, entry) -> {
            int val = entry.remainingTicks.get();
            if (val > 0) {
                int next = entry.remainingTicks.decrementAndGet();
                if (next <= 0) {
                    VIRTUAL_HELD_KEYS.remove(key, entry);
                }
            }
        });
    }

    private void tickMoveGoal(Minecraft mc, MoveGoal goal) {
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null) {
            synchronized (moveLock) {
                if (activeMoveGoal != null && activeMoveGoal.moveId() == goal.moveId()) {
                    completeGoalLocked(goal, "aborted_no_player", Double.NaN, Double.NaN, Double.NaN, Double.NaN);
                    releaseMovementKeysForLease(goal.ownerLeaseId());
                }
            }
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

        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();
        double finalDist = Math.hypot(goal.x() - px, goal.z() - pz);
        if (finalDist <= goal.tolerance() && (wps == null || wpIdx >= wps.size() - 1)) {
            synchronized (moveLock) {
                if (activeMoveGoal != null && activeMoveGoal.moveId() == goal.moveId()) {
                    completeGoalLocked(goal, "arrived", px, py, pz, finalDist);
                    releaseMovementKeysForLease(goal.ownerLeaseId());
                }
            }
            return;
        }
        if (goal.remainingTicks() <= 1) {
            synchronized (moveLock) {
                if (activeMoveGoal != null && activeMoveGoal.moveId() == goal.moveId()) {
                    completeGoalLocked(goal, "timeout", px, py, pz, finalDist);
                    releaseMovementKeysForLease(goal.ownerLeaseId());
                }
            }
            return;
        }

        int nextStuckTicks = goal.stuckTicks() + 1;
        double checkX = Double.isNaN(goal.lastCheckX()) ? px : goal.lastCheckX();
        double checkZ = Double.isNaN(goal.lastCheckZ()) ? pz : goal.lastCheckZ();
        if (nextStuckTicks >= STUCK_CHECK_TICKS) {
            double progress = Math.hypot(px - checkX, pz - checkZ);
            if (progress < STUCK_MIN_MOVEMENT && finalDist > goal.tolerance()) {
                synchronized (moveLock) {
                    if (activeMoveGoal != null && activeMoveGoal.moveId() == goal.moveId()) {
                        completeGoalLocked(goal, "stuck", px, py, pz, finalDist);
                        releaseMovementKeysForLease(goal.ownerLeaseId());
                    }
                }
                return;
            }
            nextStuckTicks = 0;
            checkX = px;
            checkZ = pz;
        }

        int nextReplanCount = goal.replanCount();
        if (goal.pathfind() && wps != null && wpIdx >= wps.size() - 1 && finalDist > goal.tolerance()) {
            double segEndDist = Math.hypot(targetX - px, targetZ - pz);
            if (segEndDist <= 1.5 && nextReplanCount < MAX_ROLLING_REPLANS) {
                int gx = (int) Math.floor(goal.x());
                int gy = (int) Math.floor(goal.y());
                int gz = (int) Math.floor(goal.z());
                LocalPathfinder.GridAccess grid = WorldScanner.createLevelGrid(mc.level);
                LocalPathfinder.NodePos finalNode = new LocalPathfinder.NodePos(gx, gy, gz);
                if (mc.level.hasChunk(gx >> 4, gz >> 4) && LocalPathfinder.isGoalBlocked(grid, finalNode)) {
                    synchronized (moveLock) {
                        if (activeMoveGoal != null && activeMoveGoal.moveId() == goal.moveId()) {
                            completeGoalLocked(goal, "goal_blocked", px, py, pz, finalDist);
                            releaseMovementKeysForLease(goal.ownerLeaseId());
                        }
                    }
                    return;
                }
                BlockPos curBp = player.blockPosition();
                LocalPathfinder.PathResult nextSeg = LocalPathfinder.findRollingSegment(
                        grid,
                        new LocalPathfinder.NodePos(curBp.getX(), curBp.getY(), curBp.getZ()),
                        finalNode,
                        ROLLING_SEGMENT_STEP,
                        32,
                        2000
                );
                if ("goal_blocked".equals(nextSeg.reason())) {
                    synchronized (moveLock) {
                        if (activeMoveGoal != null && activeMoveGoal.moveId() == goal.moveId()) {
                            completeGoalLocked(goal, "goal_blocked", px, py, pz, finalDist);
                            releaseMovementKeysForLease(goal.ownerLeaseId());
                        }
                    }
                    return;
                }
                if (!nextSeg.waypoints().isEmpty()) {
                    wps = new ArrayList<>(nextSeg.waypoints());
                    wpIdx = 0;
                    nextReplanCount++;
                    LocalPathfinder.NodePos wp = wps.get(0);
                    targetX = wp.x() + 0.5;
                    targetY = wp.y();
                    targetZ = wp.z() + 0.5;
                } else if (finalDist <= 32.0) {
                    synchronized (moveLock) {
                        if (activeMoveGoal != null && activeMoveGoal.moveId() == goal.moveId()) {
                            completeGoalLocked(goal, "path_blocked", px, py, pz, finalDist);
                            releaseMovementKeysForLease(goal.ownerLeaseId());
                        }
                    }
                    return;
                }
            }
        }

        double dx = targetX - px;
        double dz = targetZ - pz;
        float desiredYaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float smoothYaw = stepAngleToward(player.getYRot(), desiredYaw, MAX_YAW_TURN_PER_TICK);
        player.setYRot(smoothYaw);
        player.setYHeadRot(smoothYaw);

        synchronized (moveLock) {
            if (activeMoveGoal == null || activeMoveGoal.moveId() != goal.moveId()) {
                return;
            }
            long ownerLease = goal.ownerLeaseId();
            VIRTUAL_HELD_KEYS.put("key.forward", new HeldKeyEntry(2, ownerLease));
            if (goal.sprint()) {
                VIRTUAL_HELD_KEYS.put("key.sprint", new HeldKeyEntry(2, ownerLease));
            }
            boolean needStepUp = targetY > py + 0.45;
            if (goal.autoJump() && (player.horizontalCollision || needStepUp) && player.onGround()) {
                VIRTUAL_HELD_KEYS.put("key.jump", new HeldKeyEntry(2, ownerLease));
            }

            activeMoveGoal = new MoveGoal(
                    goal.moveId(),
                    ownerLease,
                    goal.x(), goal.y(), goal.z(),
                    goal.tolerance(),
                    goal.remainingTicks() - 1,
                    goal.sprint(),
                    goal.autoJump(),
                    goal.pathfind(),
                    nextReplanCount,
                    nextStuckTicks,
                    checkX,
                    checkZ,
                    wps,
                    wpIdx,
                    goal.terminalFuture()
            );
        }
    }

    private MoveTerminal completeGoalLocked(MoveGoal goal, String state, double fx, double fy, double fz, double dist) {
        activeMoveGoal = null;
        lastMoveStatus = state;
        MoveTerminal terminal = new MoveTerminal(
                goal.moveId(),
                state,
                System.currentTimeMillis(),
                goal.x(), goal.y(), goal.z(),
                fx, fy, fz,
                dist,
                Math.max(0, goal.remainingTicks())
        );
        lastMoveTerminal = terminal;
        moveHistory.put(goal.moveId(), terminal);
        goal.terminalFuture().complete(terminal);
        return terminal;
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
        MoveGoal goal;
        MoveTerminal lastTerm;
        String status;
        synchronized (moveLock) {
            goal = activeMoveGoal;
            lastTerm = lastMoveTerminal;
            status = lastMoveStatus;
        }
        o.addProperty("moveStatus", status);
        if (goal != null) {
            JsonObject mg = new JsonObject();
            mg.addProperty("moveId", goal.moveId());
            if (goal.ownerLeaseId() > 0L) {
                mg.addProperty("ownerLeaseId", goal.ownerLeaseId());
            }
            mg.addProperty("x", goal.x());
            mg.addProperty("y", goal.y());
            mg.addProperty("z", goal.z());
            mg.addProperty("remainingTicks", goal.remainingTicks());
            o.add("activeMoveGoal", mg);
        }
        if (lastTerm != null) {
            o.add("lastMoveTerminal", lastTerm.toJson());
        }
        JsonObject held = new JsonObject();
        VIRTUAL_HELD_KEYS.forEach((k, v) -> held.addProperty(k, v.remainingTicks.get()));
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
        long ownerLeaseId = SafetyGuard.getCurrentLeaseId();
        String act = action == null ? "hold" : action.toLowerCase(Locale.ROOT);
        if ("release_all".equals(act)) {
            VIRTUAL_HELD_KEYS.clear();
            VIRTUAL_CLICKS.clear();
            stopMoveGoal("cancelled");
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("action", "release_all");
            return res;
        }

        String mappingName = resolveKeyMappingName(keyAlias);
        switch (act) {
            case "hold" -> {
                int ticks = durationTicks == 0 ? 20 : durationTicks; // < 0 means indefinite
                VIRTUAL_HELD_KEYS.put(mappingName, new HeldKeyEntry(ticks, ownerLeaseId));
            }
            case "tap", "click", "press" -> {
                ClickEntry clickEntry = VIRTUAL_CLICKS.computeIfAbsent(mappingName, k -> new ClickEntry(0, ownerLeaseId));
                clickEntry.ownerLeaseId = ownerLeaseId;
                clickEntry.clicks.incrementAndGet();
                VIRTUAL_HELD_KEYS.put(mappingName, new HeldKeyEntry(Math.max(1, Math.min(durationTicks <= 0 ? 2 : durationTicks, 20)), ownerLeaseId));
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
        if (ownerLeaseId > 0L) {
            res.addProperty("ownerLeaseId", ownerLeaseId);
        }
        return res;
    }

    public JsonObject moveTo(double x, double y, double z, double tolerance, int maxTicks, boolean sprint, boolean autoJump, boolean cancel) {
        return moveTo(x, y, z, tolerance, maxTicks, sprint, autoJump, cancel, false);
    }

    public JsonObject moveTo(double x, double y, double z, double tolerance, int maxTicks, boolean sprint, boolean autoJump, boolean cancel, boolean pathfind) {
        assertAllowed();
        if (cancel) {
            MoveTerminal cancelled = stopMoveGoal("cancelled");
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("status", "cancelled");
            if (cancelled != null) {
                res.addProperty("moveId", cancelled.moveId());
                res.add("terminal", cancelled.toJson());
            }
            return res;
        }
        double safeTol = Math.max(0.25, tolerance <= 0 ? 1.0 : tolerance);

        record PlanSnapshot(LocalPathfinder.PathResult pathResult, double startDist, boolean goalBlocked, double startX, double startZ) {}
        List<LocalPathfinder.NodePos> waypoints = null;
        LocalPathfinder.PathResult pathRes = null;
        double startDist = 0.0;
        double initX = Double.NaN;
        double initZ = Double.NaN;

        if (pathfind) {
            PlanSnapshot snap = dispatcher.call(() -> {
                Minecraft mc = Minecraft.getInstance();
                if (mc.level == null || mc.player == null) {
                    return new PlanSnapshot(new LocalPathfinder.PathResult(false, List.of(), 0, "not_in_world"), 0.0, false, Double.NaN, Double.NaN);
                }
                double sx = mc.player.getX();
                double sz = mc.player.getZ();
                double dist = Math.hypot(x - sx, z - sz);
                BlockPos startBp = mc.player.blockPosition();
                int gx = (int) Math.floor(x);
                int gy = (int) Math.floor(y);
                int gz = (int) Math.floor(z);
                LocalPathfinder.GridAccess grid = WorldScanner.createLevelGrid(mc.level);
                LocalPathfinder.NodePos start = new LocalPathfinder.NodePos(startBp.getX(), startBp.getY(), startBp.getZ());
                LocalPathfinder.NodePos goal = new LocalPathfinder.NodePos(gx, gy, gz);
                if (dist > safeTol && mc.level.hasChunk(gx >> 4, gz >> 4) && LocalPathfinder.isGoalBlocked(grid, goal)) {
                    return new PlanSnapshot(new LocalPathfinder.PathResult(false, List.of(), 0, "goal_blocked"), dist, true, sx, sz);
                }
                LocalPathfinder.PathResult pr = LocalPathfinder.findRollingSegment(grid, start, goal, ROLLING_SEGMENT_STEP, 32, 2000);
                return new PlanSnapshot(pr, dist, "goal_blocked".equals(pr.reason()), sx, sz);
            });
            pathRes = snap.pathResult();
            startDist = snap.startDist();
            initX = snap.startX();
            initZ = snap.startZ();
            if (snap.goalBlocked()) {
                JsonObject err = JsonUtil.errorWithCode(
                        "GOAL_BLOCKED",
                        "Target (" + (int) Math.floor(x) + ", " + (int) Math.floor(y) + ", " + (int) Math.floor(z) + ") is blocked by solid or hazardous blocks.",
                        "Choose an open walkable coordinate or inspect nearby terrain via local_map / get_block_at."
                );
                err.addProperty("pathFound", false);
                err.addProperty("pathReason", "goal_blocked");
                return err;
            }
            if (pathRes.waypoints() != null && !pathRes.waypoints().isEmpty()) {
                waypoints = new ArrayList<>(pathRes.waypoints());
            }
        }

        int defaultTicks = startDist > 32.0 ? Math.min(1200, Math.max(200, (int) Math.ceil(startDist * 8.0))) : 200;
        int safeTicks = Math.max(10, Math.min(maxTicks <= 0 ? defaultTicks : maxTicks, 2400));

        long moveId = nextMoveId.getAndIncrement();
        long ownerLeaseId = SafetyGuard.getCurrentLeaseId();
        MoveTerminal superseded = null;
        long supersededLeaseId = 0L;
        synchronized (moveLock) {
            if (activeMoveGoal != null) {
                supersededLeaseId = activeMoveGoal.ownerLeaseId();
                superseded = completeGoalLocked(activeMoveGoal, "superseded", Double.NaN, Double.NaN, Double.NaN, Double.NaN);
            }
            CompletableFuture<MoveTerminal> terminalFuture = new CompletableFuture<>();
            activeMoveGoal = new MoveGoal(
                    moveId, ownerLeaseId, x, y, z, safeTol, safeTicks, sprint, autoJump,
                    pathfind, 0, 0, initX, initZ, waypoints, 0, terminalFuture
            );
            lastMoveStatus = "moving";
        }
        if (superseded != null) {
            releaseMovementKeysForLease(supersededLeaseId);
        }

        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("status", "moving");
        res.addProperty("moveId", moveId);
        if (ownerLeaseId > 0L) {
            res.addProperty("ownerLeaseId", ownerLeaseId);
        }
        if (superseded != null) {
            res.addProperty("supersededMoveId", superseded.moveId());
        }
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

    private MoveTerminal stopMoveGoal(String reason) {
        MoveTerminal terminal = null;
        long leaseToRelease = 0L;
        synchronized (moveLock) {
            if (activeMoveGoal != null) {
                leaseToRelease = activeMoveGoal.ownerLeaseId();
                terminal = completeGoalLocked(activeMoveGoal, reason, Double.NaN, Double.NaN, Double.NaN, Double.NaN);
            } else {
                lastMoveStatus = reason;
            }
        }
        releaseMovementKeysForLease(leaseToRelease);
        return terminal;
    }

    public MoveTerminal getMoveTerminal(long moveId) {
        synchronized (moveLock) {
            return moveHistory.get(moveId);
        }
    }

    public JsonObject awaitMoveTerminal(Long requestedMoveId, int timeoutMs, long t0, BooleanSupplier killSwitchActive) {
        if (killSwitchActive != null && killSwitchActive.getAsBoolean()) {
            return buildMoveAborted(t0);
        }
        CompletableFuture<MoveTerminal> waitFuture = null;
        MoveTerminal alreadyDone = null;
        synchronized (moveLock) {
            if (requestedMoveId != null) {
                alreadyDone = moveHistory.get(requestedMoveId);
                if (alreadyDone == null) {
                    if (activeMoveGoal != null && activeMoveGoal.moveId() == requestedMoveId) {
                        waitFuture = activeMoveGoal.terminalFuture();
                    } else {
                        return JsonUtil.errorWithCode("MOVE_ID_NOT_FOUND", "Unknown or evicted moveId: " + requestedMoveId);
                    }
                }
            } else {
                if (activeMoveGoal != null) {
                    waitFuture = activeMoveGoal.terminalFuture();
                } else if (lastMoveTerminal != null) {
                    alreadyDone = lastMoveTerminal;
                }
            }
        }

        if (alreadyDone != null) {
            return buildMoveMatched(t0, alreadyDone);
        }
        if (waitFuture == null) {
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("matched", true);
            res.addProperty("event", "move_done");
            res.addProperty("elapsedMs", System.currentTimeMillis() - t0);
            res.add("data", getActiveState());
            return res;
        }

        long deadline = t0 + Math.max(100, timeoutMs);
        while (true) {
            safetyGuard.checkLeaseExpiry();
            if (killSwitchActive != null && killSwitchActive.getAsBoolean()) {
                return buildMoveAborted(t0);
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0L) {
                break;
            }
            try {
                MoveTerminal terminal = waitFuture.get(Math.min(100L, remaining), TimeUnit.MILLISECONDS);
                return buildMoveMatched(t0, terminal);
            } catch (TimeoutException ignored) {
                // keep waiting until deadline or kill switch
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                return JsonUtil.error("wait_for(move_done) failed: " + e.getMessage());
            }
        }

        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("matched", false);
        res.addProperty("timedOut", true);
        res.addProperty("event", "move_done");
        res.addProperty("timeoutMs", timeoutMs);
        res.addProperty("elapsedMs", System.currentTimeMillis() - t0);
        res.add("data", getActiveState());
        return res;
    }

    private JsonObject buildMoveMatched(long t0, MoveTerminal terminal) {
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("matched", true);
        res.addProperty("event", "move_done");
        res.addProperty("elapsedMs", System.currentTimeMillis() - t0);
        res.addProperty("moveId", terminal.moveId());
        res.addProperty("moveState", terminal.state());
        res.addProperty("arrived", terminal.arrived());
        res.add("data", terminal.toJson());
        return res;
    }

    private JsonObject buildMoveAborted(long t0) {
        JsonObject res = new JsonObject();
        res.addProperty("ok", false);
        res.addProperty("matched", false);
        res.addProperty("aborted", true);
        res.addProperty("event", "move_done");
        res.addProperty("elapsedMs", System.currentTimeMillis() - t0);
        res.addProperty("errorCode", "KILL_SWITCH_ACTIVE");
        res.addProperty("error", "Aborted: MCP Kill Switch is active.");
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