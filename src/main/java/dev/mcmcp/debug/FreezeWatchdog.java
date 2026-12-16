package dev.mcmcp.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Monitors client render/tick thread heartbeats and automatically captures deobfuscated
 * thread dumps + deadlock analysis whenever the client freezes beyond the configured threshold.
 * Also supports on-demand thread dumps via captureThreadDump().
 */
public final class FreezeWatchdog {
    private static final int MAX_FREEZE_HISTORY = 20;

    private final SymbolResolver symbolResolver;
    private final CrashAnalyzer crashAnalyzer;
    private volatile long freezeThresholdMs;
    private final long checkIntervalMs;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong heartbeatCount = new AtomicLong(0L);
    private final AtomicLong freezeSeq = new AtomicLong(0L);
    private volatile long lastHeartbeatNanos = 0L;
    private volatile long lastHeartbeatEpochMs = 0L;
    private volatile long renderThreadId = -1L;
    private volatile String renderThreadName = "Render thread";
    private volatile String lastScreenName = null;
    private volatile boolean freezeActive = false;
    private volatile long lastFreezeCaptureNanos = 0L;

    private final Deque<JsonObject> freezeHistory = new ArrayDeque<>();
    private volatile Consumer<JsonObject> onFreezeDetected;
    private Thread monitorThread;

    public FreezeWatchdog(SymbolResolver symbolResolver, CrashAnalyzer crashAnalyzer, long freezeThresholdMs) {
        this(symbolResolver, crashAnalyzer, freezeThresholdMs, 500L);
    }

    public FreezeWatchdog(SymbolResolver symbolResolver, CrashAnalyzer crashAnalyzer, long freezeThresholdMs, long checkIntervalMs) {
        this.symbolResolver = symbolResolver != null ? symbolResolver : new SymbolResolver();
        this.crashAnalyzer = crashAnalyzer;
        this.freezeThresholdMs = Math.max(500L, freezeThresholdMs);
        this.checkIntervalMs = Math.max(50L, Math.min(checkIntervalMs, 2000L));
    }

    public void setFreezeThresholdMs(long freezeThresholdMs) {
        this.freezeThresholdMs = Math.max(500L, freezeThresholdMs);
    }

    public long getFreezeThresholdMs() {
        return freezeThresholdMs;
    }

    public void setOnFreezeDetected(Consumer<JsonObject> listener) {
        this.onFreezeDetected = listener;
    }

    /**
     * Called from Minecraft client tick/frame loop to signal render-thread liveness.
     */
    public void heartbeat(String activeScreenName) {
        heartbeat(Thread.currentThread(), activeScreenName);
    }

    public void heartbeat(Thread observedRenderThread, String activeScreenName) {
        long nowNanos = System.nanoTime();
        this.lastHeartbeatNanos = nowNanos;
        this.lastHeartbeatEpochMs = System.currentTimeMillis();
        if (observedRenderThread != null) {
            this.renderThreadId = observedRenderThread.getId();
            this.renderThreadName = observedRenderThread.getName();
        }
        this.lastScreenName = activeScreenName;
        this.freezeActive = false;
        this.heartbeatCount.incrementAndGet();
    }

    public synchronized void start() {
        if (running.getAndSet(true)) return;
        monitorThread = new Thread(this::monitorLoop, "mcmcp-freeze-watchdog");
        monitorThread.setDaemon(true);
        monitorThread.start();
    }

    public synchronized void stop() {
        running.set(false);
        if (monitorThread != null) {
            monitorThread.interrupt();
            monitorThread = null;
        }
    }

    private void monitorLoop() {
        while (running.get()) {
            try {
                Thread.sleep(checkIntervalMs);
                evaluateFreezeNow();
            } catch (InterruptedException e) {
                if (!running.get()) break;
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Evaluates whether the monitored thread is currently stalled past freezeThresholdMs.
     * Package/public accessible for deterministic unit tests.
     */
    public JsonObject evaluateFreezeNow() {
        if (heartbeatCount.get() <= 0L) return null;
        long nowNanos = System.nanoTime();
        long stalledMs = (nowNanos - lastHeartbeatNanos) / 1_000_000L;
        long threshold = this.freezeThresholdMs;
        if (stalledMs < threshold) {
            return null;
        }
        // Cooldown: re-capture at most once per freezeThresholdMs during a continuous hang
        if (freezeActive && ((nowNanos - lastFreezeCaptureNanos) / 1_000_000L) < Math.max(threshold, 2000L)) {
            return null;
        }

        freezeActive = true;
        lastFreezeCaptureNanos = nowNanos;
        long id = freezeSeq.incrementAndGet();

        JsonObject dump = captureThreadDump(false, false, 30);
        JsonObject incident = new JsonObject();
        incident.addProperty("freezeId", id);
        incident.addProperty("timestampMs", System.currentTimeMillis());
        incident.addProperty("stalledMs", stalledMs);
        incident.addProperty("thresholdMs", threshold);
        if (lastScreenName != null) {
            incident.addProperty("lastScreen", lastScreenName);
        }
        if (dump.has("renderThread")) {
            incident.add("renderThread", dump.get("renderThread"));
        }
        if (dump.has("deadlockedThreads")) {
            incident.add("deadlockedThreads", dump.get("deadlockedThreads"));
        }
        if (dump.has("suspectedMods")) {
            incident.add("suspectedMods", dump.get("suspectedMods"));
        }
        if (dump.has("summary")) {
            incident.addProperty("summary", dump.get("summary").getAsString());
        }

        synchronized (freezeHistory) {
            while (freezeHistory.size() >= MAX_FREEZE_HISTORY) {
                freezeHistory.removeFirst();
            }
            freezeHistory.addLast(incident);
        }

        Consumer<JsonObject> listener = this.onFreezeDetected;
        if (listener != null) {
            try {
                listener.accept(incident);
            } catch (Throwable ignored) {
            }
        }
        return incident;
    }

    /**
     * Captures a live structured JVM thread dump with deobfuscated stack frames,
     * deadlock detection, lock ownership, and suspected-mod attribution for the render thread.
     */
    public JsonObject captureThreadDump(boolean includeAllThreads, boolean includeDaemon, int maxFramesPerThread) {
        int safeFrames = Math.max(5, Math.min(maxFramesPerThread <= 0 ? 25 : maxFramesPerThread, 120));
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();

        Set<Long> deadlockedIds = new HashSet<>();
        try {
            long[] deadlocked = mx.findDeadlockedThreads();
            if (deadlocked != null) {
                for (long tid : deadlocked) deadlockedIds.add(tid);
            }
        } catch (Throwable ignored) {
        }

        ThreadInfo[] allInfos = mx.dumpAllThreads(true, true);
        List<ThreadInfo> relevant = new ArrayList<>();
        ThreadInfo renderInfo = null;

        for (ThreadInfo ti : allInfos) {
            if (ti == null) continue;
            boolean isRender = isRenderThread(ti);
            if (isRender) {
                renderInfo = ti;
            }
            if (includeAllThreads || isRender || deadlockedIds.contains(ti.getThreadId()) || isInterestingMinecraftThread(ti, includeDaemon)) {
                relevant.add(ti);
            }
        }

        relevant.sort(Comparator
                .comparing((ThreadInfo ti) -> !isRenderThread(ti))
                .thenComparing((ThreadInfo ti) -> !deadlockedIds.contains(ti.getThreadId()))
                .thenComparing(ThreadInfo::getThreadName));

        JsonArray threadsArr = new JsonArray();
        int capThreads = includeAllThreads ? 80 : 20;
        for (int i = 0; i < Math.min(relevant.size(), capThreads); i++) {
            threadsArr.add(serializeThreadInfo(relevant.get(i), deadlockedIds, safeFrames));
        }

        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("timestampMs", System.currentTimeMillis());
        res.addProperty("totalJvmThreads", allInfos.length);
        res.addProperty("returnedThreads", threadsArr.size());
        res.addProperty("watchdogRunning", running.get());
        res.addProperty("freezeThresholdMs", freezeThresholdMs);
        res.addProperty("heartbeatCount", heartbeatCount.get());
        if (heartbeatCount.get() > 0L) {
            long stalledMs = Math.max(0L, (System.nanoTime() - lastHeartbeatNanos) / 1_000_000L);
            res.addProperty("msSinceLastHeartbeat", stalledMs);
            res.addProperty("currentlyFrozen", stalledMs >= freezeThresholdMs);
        } else {
            res.addProperty("currentlyFrozen", false);
        }
        if (lastScreenName != null) {
            res.addProperty("lastScreen", lastScreenName);
        }

        JsonArray deadlocksArr = new JsonArray();
        for (Long tid : deadlockedIds) deadlocksArr.add(tid);
        res.addProperty("deadlockCount", deadlockedIds.size());
        res.add("deadlockedThreads", deadlocksArr);

        List<String> suspects = List.of();
        if (renderInfo != null) {
            JsonObject renderJson = serializeThreadInfo(renderInfo, deadlockedIds, safeFrames);
            res.add("renderThread", renderJson);
            if (crashAnalyzer != null) {
                String syntheticStack = formatAsSyntheticStack("FreezeWatchdog: Render thread stalled", renderInfo.getStackTrace());
                suspects = crashAnalyzer.extractQuickSuspects(syntheticStack);
            }
        }

        JsonArray suspectsArr = new JsonArray();
        for (String s : suspects) suspectsArr.add(s);
        res.add("suspectedMods", suspectsArr);

        String summary = buildDumpSummary(renderInfo, deadlockedIds.size(), suspects);
        res.addProperty("summary", summary);
        res.add("threads", threadsArr);

        synchronized (freezeHistory) {
            res.addProperty("recordedFreezeCount", freezeHistory.size());
            JsonArray hist = new JsonArray();
            for (JsonObject f : freezeHistory) hist.add(f);
            res.add("recentFreezes", hist);
        }
        return res;
    }

    public JsonArray getRecentFreezes(int limit) {
        int safe = Math.max(1, Math.min(limit <= 0 ? 5 : limit, MAX_FREEZE_HISTORY));
        JsonArray out = new JsonArray();
        synchronized (freezeHistory) {
            int skip = Math.max(0, freezeHistory.size() - safe);
            int idx = 0;
            for (JsonObject item : freezeHistory) {
                if (idx++ >= skip) out.add(item);
            }
        }
        return out;
    }

    public JsonObject getStatus() {
        JsonObject o = new JsonObject();
        o.addProperty("running", running.get());
        o.addProperty("freezeThresholdMs", freezeThresholdMs);
        o.addProperty("heartbeatCount", heartbeatCount.get());
        o.addProperty("lastHeartbeatEpochMs", lastHeartbeatEpochMs);
        o.addProperty("freezeActive", freezeActive);
        if (heartbeatCount.get() > 0L) {
            o.addProperty("msSinceLastHeartbeat", Math.max(0L, (System.nanoTime() - lastHeartbeatNanos) / 1_000_000L));
        }
        synchronized (freezeHistory) {
            o.addProperty("recordedFreezeCount", freezeHistory.size());
        }
        return o;
    }

    public void clearHistory() {
        synchronized (freezeHistory) {
            freezeHistory.clear();
        }
    }

    private boolean isRenderThread(ThreadInfo ti) {
        if (renderThreadId > 0L && ti.getThreadId() == renderThreadId) return true;
        String name = ti.getThreadName();
        return name != null && ("Render thread".equalsIgnoreCase(name) || name.equalsIgnoreCase(renderThreadName));
    }

    private static boolean isInterestingMinecraftThread(ThreadInfo ti, boolean includeDaemon) {
        String name = ti.getThreadName() != null ? ti.getThreadName().toLowerCase(Locale.ROOT) : "";
        if (name.contains("render") || name.contains("server thread") || name.contains("netty")
                || name.contains("worker") || name.contains("io-worker") || name.contains("chunk")
                || name.contains("sound") || name.contains("mcmcp")) {
            return true;
        }
        if (ti.getThreadState() == Thread.State.BLOCKED) return true;
        return includeDaemon && !ti.isDaemon();
    }

    private JsonObject serializeThreadInfo(ThreadInfo ti, Set<Long> deadlockedIds, int maxFrames) {
        JsonObject o = new JsonObject();
        o.addProperty("id", ti.getThreadId());
        o.addProperty("name", ti.getThreadName());
        o.addProperty("state", ti.getThreadState().name());
        o.addProperty("daemon", ti.isDaemon());
        if (deadlockedIds.contains(ti.getThreadId())) {
            o.addProperty("deadlocked", true);
        }
        if (ti.getLockName() != null) {
            o.addProperty("lockName", ti.getLockName());
        }
        if (ti.getLockOwnerId() > 0) {
            o.addProperty("lockOwnerId", ti.getLockOwnerId());
            if (ti.getLockOwnerName() != null) {
                o.addProperty("lockOwnerName", ti.getLockOwnerName());
            }
        }
        LockInfo lockInfo = ti.getLockInfo();
        if (lockInfo != null && ti.getLockName() == null) {
            o.addProperty("lockName", lockInfo.toString());
        }

        StackTraceElement[] stack = ti.getStackTrace();
        o.addProperty("totalFrames", stack.length);
        JsonArray frames = new JsonArray();
        int limit = Math.min(stack.length, maxFrames);
        for (int i = 0; i < limit; i++) {
            StackTraceElement ste = stack[i];
            JsonObject fo = new JsonObject();
            String cls = ste.getClassName();
            String method = ste.getMethodName();
            fo.addProperty("className", cls);
            String readableCls = symbolResolver.toReadable(cls);
            if (readableCls != null && !readableCls.equals(cls)) {
                fo.addProperty("readableClassName", readableCls);
            }
            fo.addProperty("methodName", method);
            String readableMethod = symbolResolver.toReadableMember(cls, method);
            if (readableMethod != null && !readableMethod.equals(method)) {
                fo.addProperty("readableMethodName", readableMethod);
            }
            if (ste.getFileName() != null) {
                fo.addProperty("sourceFile", ste.getFileName());
            }
            if (ste.getLineNumber() >= 0) {
                fo.addProperty("lineNumber", ste.getLineNumber());
            }
            frames.add(fo);
        }
        o.add("frames", frames);
        return o;
    }

    private static String formatAsSyntheticStack(String header, StackTraceElement[] stack) {
        StringBuilder sb = new StringBuilder();
        sb.append("java.lang.RuntimeException: ").append(header).append('\n');
        for (StackTraceElement ste : stack) {
            sb.append("\tat ").append(ste.getClassName()).append('.').append(ste.getMethodName())
                    .append('(')
                    .append(ste.getFileName() != null ? ste.getFileName() : "Unknown Source")
                    .append(ste.getLineNumber() >= 0 ? (":" + ste.getLineNumber()) : "")
                    .append(")\n");
        }
        return sb.toString();
    }

    private String buildDumpSummary(ThreadInfo renderInfo, int deadlockCount, List<String> suspects) {
        StringBuilder sb = new StringBuilder();
        if (deadlockCount > 0) {
            sb.append("DEADLOCK detected (").append(deadlockCount).append(" threads). ");
        }
        if (renderInfo != null) {
            sb.append("Render thread [").append(renderInfo.getThreadState().name()).append("]");
            if (renderInfo.getLockOwnerName() != null) {
                sb.append(" blocked by '").append(renderInfo.getLockOwnerName()).append("'");
            }
            StackTraceElement[] stack = renderInfo.getStackTrace();
            if (stack.length > 0) {
                String cls = stack[0].getClassName();
                String readable = symbolResolver.toReadable(cls);
                sb.append(" at ").append(readable != null ? readable : cls).append('.').append(stack[0].getMethodName());
            }
        } else {
            sb.append("Render thread not yet registered.");
        }
        if (!suspects.isEmpty()) {
            sb.append(" | suspects: ").append(String.join(", ", suspects));
        }
        return sb.toString();
    }
}