package dev.mcmcp.script;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import dev.mcmcp.config.McpConfig;
import dev.mcmcp.core.MainThreadDispatcher;
import dev.mcmcp.core.SafetyGuard;
import dev.mcmcp.debug.EventMonitor;
import dev.mcmcp.debug.LogCaptureAppender;
import dev.mcmcp.debug.MetricsProfiler;
import dev.mcmcp.debug.PacketInspector;
import dev.mcmcp.debug.ReflectionInspector;
import dev.mcmcp.debug.SymbolResolver;
import dev.mcmcp.debug.VisualOverlayRenderer;
import dev.mcmcp.scan.GuiInspector;
import dev.mcmcp.scan.WorldScanner;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import org.mozilla.javascript.ClassShutter;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.ContextFactory;
import org.mozilla.javascript.Function;
import org.mozilla.javascript.NativeArray;
import org.mozilla.javascript.NativeJavaObject;
import org.mozilla.javascript.NativeObject;
import org.mozilla.javascript.Script;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;
import org.mozilla.javascript.Undefined;
import org.mozilla.javascript.WrapFactory;
import org.mozilla.javascript.Wrapper;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

public final class ScriptEngineService {
    private static final int MAX_PERSISTENT_SCRIPTS = 32;
    private static final int MAX_CONSECUTIVE_BG_ERRORS = 5;
    private static final int MAX_BG_LOGS = 100;
    private static final int MAX_PENDING_PACKET_EVENTS = 64;

    private static final List<String> BLOCKED_EXACT = List.of(
            "java.lang.System",
            "java.lang.Class",
            "java.lang.ClassLoader",
            "java.lang.Thread",
            "java.lang.ThreadGroup",
            "java.lang.SecurityManager"
    );

    private static final List<String> BLOCKED_PREFIXES = List.of(
            "java.lang.Process",
            "java.lang.Runtime",
            "java.lang.reflect.",
            "java.lang.invoke.",
            "java.lang.instrument.",
            "java.lang.module.",
            "java.security.",
            "java.io.File",
            "java.io.RandomAccessFile",
            "java.io.PrintWriter",
            "java.nio.file.",
            "java.nio.channels.",
            "java.net.",
            "javax.script.",
            "javax.management.",
            "javax.naming.",
            "org.spongepowered.asm.",
            "org.objectweb.asm.",
            "sun.",
            "com.sun.",
            "jdk."
    );

    public static boolean isClassAllowed(String fullClassName) {
        if (fullClassName == null || fullClassName.isBlank()) return false;
        if (BLOCKED_EXACT.contains(fullClassName)) return false;
        for (String prefix : BLOCKED_PREFIXES) {
            if (fullClassName.startsWith(prefix)) {
                return false;
            }
        }
        return true;
    }

    private static final ClassShutter SANDBOX_SHUTTER = ScriptEngineService::isClassAllowed;

    private static final class SandboxContext extends Context {
        long startTimeMs;
        long timeoutMs;
        long executedInstructions;
        long maxInstructions;
        SafetyGuard safetyGuard;

        SandboxContext(ContextFactory factory) {
            super(factory);
        }
    }

    private static final class SandboxContextFactory extends ContextFactory {
        @Override
        protected Context makeContext() {
            SandboxContext cx = new SandboxContext(this);
            cx.setInstructionObserverThreshold(10_000);
            cx.setOptimizationLevel(-1); // Interpreted mode required for instruction observer
            cx.setClassShutter(SANDBOX_SHUTTER);
            return cx;
        }

        @Override
        protected void observeInstructionCount(Context cx, int instructionCount) {
            SandboxContext scx = (SandboxContext) cx;
            scx.executedInstructions += instructionCount;
            if (scx.safetyGuard != null && scx.safetyGuard.isKillSwitchActive()) {
                throw new SecurityException("Script aborted: MCP Kill Switch is active.");
            }
            if (scx.executedInstructions > scx.maxInstructions) {
                throw new SecurityException("Script aborted: exceeded instruction limit (" + scx.maxInstructions + ").");
            }
            long elapsed = System.currentTimeMillis() - scx.startTimeMs;
            if (elapsed > scx.timeoutMs) {
                throw new SecurityException("Script aborted: exceeded timeout (" + scx.timeoutMs + " ms).");
            }
        }
    }

    private static final class SymbolizedWrapFactory extends WrapFactory {
        private final SymbolResolver resolver;

        SymbolizedWrapFactory(SymbolResolver resolver) {
            this.resolver = resolver;
        }

        @Override
        public Scriptable wrapAsJavaObject(Context cx, Scriptable scope, Object javaObject, Class<?> staticType) {
            if (resolver != null && javaObject != null && isClassAllowed(javaObject.getClass().getName())) {
                return new SymbolizedNativeJavaObject(scope, javaObject, staticType, resolver);
            }
            return super.wrapAsJavaObject(cx, scope, javaObject, staticType);
        }
    }

    private static final class SymbolizedNativeJavaObject extends NativeJavaObject {
        private final SymbolResolver resolver;

        SymbolizedNativeJavaObject(Scriptable scope, Object javaObject, Class<?> staticType, SymbolResolver resolver) {
            super(scope, javaObject, staticType);
            this.resolver = resolver;
        }

        @Override
        public boolean has(String name, Scriptable start) {
            if (super.has(name, start)) return true;
            return resolveIntermediaryMember(name, start) != null;
        }

        @Override
        public Object get(String name, Scriptable start) {
            Object direct = super.get(name, start);
            if (direct != NOT_FOUND) return direct;
            String mapped = resolveIntermediaryMember(name, start);
            if (mapped != null) {
                return super.get(mapped, start);
            }
            return NOT_FOUND;
        }

        @Override
        public void put(String name, Scriptable start, Object value) {
            if (super.has(name, start)) {
                super.put(name, start, value);
                return;
            }
            String mapped = resolveIntermediaryField(name, start);
            if (mapped != null) {
                super.put(mapped, start, value);
                return;
            }
            super.put(name, start, value);
        }

        private String resolveIntermediaryField(String name, Scriptable start) {
            Object target = this.javaObject;
            if (resolver == null || target == null || name == null || name.isEmpty()) return null;
            Class<?> cur = target.getClass();
            while (cur != null && cur != Object.class) {
                if (isClassAllowed(cur.getName())) {
                    String interField = resolver.toIntermediaryField(cur.getName(), name);
                    if (interField != null && !interField.equals(name) && super.has(interField, start)) {
                        return interField;
                    }
                }
                cur = cur.getSuperclass();
            }
            return null;
        }

        private String resolveIntermediaryMember(String name, Scriptable start) {
            Object target = this.javaObject;
            if (resolver == null || target == null || name == null || name.isEmpty()) return null;
            String field = resolveIntermediaryField(name, start);
            if (field != null) return field;
            java.util.ArrayDeque<Class<?>> queue = new java.util.ArrayDeque<>();
            java.util.Set<Class<?>> visited = new java.util.HashSet<>();
            queue.add(target.getClass());
            while (!queue.isEmpty()) {
                Class<?> cur = queue.poll();
                if (cur == null || cur == Object.class || !visited.add(cur)) continue;
                if (isClassAllowed(cur.getName())) {
                    for (String interMethod : resolver.toIntermediaryMethods(cur.getName(), name)) {
                        if (!interMethod.equals(name) && super.has(interMethod, start)) {
                            return interMethod;
                        }
                    }
                }
                if (cur.getSuperclass() != null) queue.add(cur.getSuperclass());
                for (Class<?> iface : cur.getInterfaces()) {
                    queue.add(iface);
                }
            }
            return null;
        }
    }

    public static final class ConsoleBridge {
        private final List<String> lines;

        public ConsoleBridge(List<String> lines) {
            this.lines = lines;
        }

        public void log(Object msg) {
            if (lines.size() < 200) {
                lines.add(String.valueOf(msg));
            }
        }

        public void info(Object msg) {
            log("[INFO] " + msg);
        }

        public void warn(Object msg) {
            log("[WARN] " + msg);
        }

        public void error(Object msg) {
            log("[ERROR] " + msg);
        }
    }

    private final SandboxContextFactory contextFactory = new SandboxContextFactory();
    private final McpConfig config;
    private final MainThreadDispatcher dispatcher;
    private final SafetyGuard safetyGuard;
    private final WorldScanner worldScanner;
    private final GuiInspector guiInspector;
    private final PacketInspector packetInspector;
    private final EventMonitor eventMonitor;
    private final LogCaptureAppender logAppender;
    private final MetricsProfiler profiler;
    private final VisualOverlayRenderer overlay;
    private final ReflectionInspector reflection;
    private final Map<String, PersistentScript> persistentScripts = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<PacketInspector.PacketRecord> pendingPackets = new ConcurrentLinkedQueue<>();
    private final AtomicInteger pendingPacketCount = new AtomicInteger(0);
    private volatile long clientTickCount = 0;

    private static final class PersistentScript {
        final String id;
        final String trigger;
        final String code;
        final Script compiled;
        final int intervalTicks;
        final String packetFilterLower;
        final int budgetMs;
        final long createdAtMs = System.currentTimeMillis();
        final Deque<String> logs = new ArrayDeque<>();
        volatile boolean enabled = true;
        volatile long runCount = 0;
        volatile long errorCount = 0;
        volatile int consecutiveErrors = 0;
        volatile long lastRunAtMs = 0;
        volatile long lastDurationMs = 0;
        volatile String lastError = null;
        volatile JsonElement lastResult = JsonNull.INSTANCE;

        PersistentScript(String id, String trigger, String code, Script compiled, int intervalTicks, String packetFilterLower, int budgetMs) {
            this.id = id;
            this.trigger = trigger;
            this.code = code;
            this.compiled = compiled;
            this.intervalTicks = intervalTicks;
            this.packetFilterLower = packetFilterLower;
            this.budgetMs = budgetMs;
        }

        void appendLogs(List<String> lines) {
            if (lines.isEmpty()) return;
            synchronized (logs) {
                for (String line : lines) {
                    while (logs.size() >= MAX_BG_LOGS) {
                        logs.removeFirst();
                    }
                    logs.addLast(line);
                }
            }
        }

        JsonArray snapshotLogs() {
            JsonArray arr = new JsonArray();
            synchronized (logs) {
                for (String line : logs) {
                    arr.add(line);
                }
            }
            return arr;
        }

        JsonObject toSummary(boolean includeLogs) {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("trigger", trigger);
            o.addProperty("enabled", enabled);
            if ("tick".equals(trigger)) {
                o.addProperty("intervalTicks", intervalTicks);
            } else {
                o.addProperty("packetFilter", packetFilterLower);
            }
            o.addProperty("budgetMs", budgetMs);
            o.addProperty("runCount", runCount);
            o.addProperty("errorCount", errorCount);
            o.addProperty("consecutiveErrors", consecutiveErrors);
            o.addProperty("createdAtMs", createdAtMs);
            o.addProperty("lastRunAtMs", lastRunAtMs);
            o.addProperty("lastDurationMs", lastDurationMs);
            if (lastError != null) {
                o.addProperty("lastError", lastError);
            }
            o.add("lastResult", lastResult != null ? lastResult : JsonNull.INSTANCE);
            if (includeLogs) {
                o.add("logs", snapshotLogs());
            }
            return o;
        }
    }

    public ScriptEngineService(
            McpConfig config,
            MainThreadDispatcher dispatcher,
            SafetyGuard safetyGuard,
            WorldScanner worldScanner,
            GuiInspector guiInspector,
            PacketInspector packetInspector,
            EventMonitor eventMonitor,
            LogCaptureAppender logAppender,
            MetricsProfiler profiler,
            VisualOverlayRenderer overlay,
            ReflectionInspector reflection
    ) {
        this.config = config;
        this.dispatcher = dispatcher;
        this.safetyGuard = safetyGuard;
        this.worldScanner = worldScanner;
        this.guiInspector = guiInspector;
        this.packetInspector = packetInspector;
        this.eventMonitor = eventMonitor;
        this.logAppender = logAppender;
        this.profiler = profiler;
        this.overlay = overlay;
        this.reflection = reflection;
    }

    public void registerHooks() {
        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
        if (packetInspector != null) {
            packetInspector.addListener(this::onPacketCaptured);
        }
        if (safetyGuard != null) {
            safetyGuard.registerStopHook(this::stopAllPersistentScripts);
        }
    }

    public int getPersistentScriptCount() {
        int active = 0;
        for (PersistentScript ps : persistentScripts.values()) {
            if (ps.enabled) active++;
        }
        return active;
    }

    public void stopAllPersistentScripts() {
        persistentScripts.clear();
        pendingPackets.clear();
        pendingPacketCount.set(0);
    }

    public JsonObject registerPersistentScript(String id, String trigger, String code, int intervalTicks, String packetFilter, int budgetMs) {
        if (!config.allowScripts) {
            throw new IllegalStateException("Script execution is disabled in config/mcmcp.json (allowScripts=false)");
        }
        if (safetyGuard != null && safetyGuard.isKillSwitchActive()) {
            throw new IllegalStateException("Script registration blocked: MCP Kill Switch is active.");
        }
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Persistent script 'id' is required.");
        }
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("Persistent script 'code' cannot be empty.");
        }
        String cleanId = id.trim();
        if (!persistentScripts.containsKey(cleanId) && persistentScripts.size() >= MAX_PERSISTENT_SCRIPTS) {
            throw new IllegalStateException("Maximum persistent scripts reached (" + MAX_PERSISTENT_SCRIPTS + "). Stop unused scripts first.");
        }

        String normalizedTrigger = (trigger == null || trigger.isBlank()) ? "tick" : trigger.toLowerCase(Locale.ROOT).trim();
        if (!"tick".equals(normalizedTrigger) && !"packet".equals(normalizedTrigger)) {
            throw new IllegalArgumentException("Unsupported trigger '" + trigger + "'. Use 'tick' or 'packet'.");
        }
        int safeInterval = Math.max(1, Math.min(intervalTicks <= 0 ? 1 : intervalTicks, 1200));
        int safeBudgetMs = Math.max(5, Math.min(budgetMs <= 0 ? 15 : budgetMs, 50));
        String filterLower = packetFilter == null ? "" : packetFilter.toLowerCase(Locale.ROOT).trim();

        Script compiled = compilePersistentFunction(cleanId, code);
        PersistentScript ps = new PersistentScript(cleanId, normalizedTrigger, code, compiled, safeInterval, filterLower, safeBudgetMs);
        persistentScripts.put(cleanId, ps);

        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("action", "registered");
        res.add("script", ps.toSummary(false));
        return res;
    }

    public JsonObject listPersistentScripts() {
        JsonArray arr = new JsonArray();
        persistentScripts.values().stream()
                .sorted((a, b) -> a.id.compareToIgnoreCase(b.id))
                .forEach(ps -> arr.add(ps.toSummary(false)));
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("count", arr.size());
        res.addProperty("active", getPersistentScriptCount());
        res.add("scripts", arr);
        return res;
    }

    public JsonObject stopPersistentScript(String id) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Script 'id' is required.");
        }
        String cleanId = id.trim();
        PersistentScript removed = persistentScripts.remove(cleanId);
        JsonObject res = new JsonObject();
        res.addProperty("ok", removed != null);
        res.addProperty("removed", removed != null);
        res.addProperty("id", cleanId);
        return res;
    }

    public JsonObject getPersistentScriptLogs(String id) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Script 'id' is required.");
        }
        PersistentScript ps = persistentScripts.get(id.trim());
        if (ps == null) {
            throw new IllegalArgumentException("No persistent script found with id: " + id);
        }
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.add("script", ps.toSummary(true));
        return res;
    }

    private Script compilePersistentFunction(String id, String code) {
        SandboxContext cx = (SandboxContext) contextFactory.enterContext();
        try {
            String wrapped = "(function(ctx) {\n" + code + "\n})";
            return cx.compileString(wrapped, "mcp-bg-" + id + ".js", 1, null);
        } finally {
            Context.exit();
        }
    }

    private void onPacketCaptured(PacketInspector.PacketRecord record) {
        if (persistentScripts.isEmpty() || (safetyGuard != null && safetyGuard.isKillSwitchActive())) {
            return;
        }
        boolean hasPacketListener = false;
        for (PersistentScript ps : persistentScripts.values()) {
            if (ps.enabled && "packet".equals(ps.trigger)) {
                hasPacketListener = true;
                break;
            }
        }
        if (!hasPacketListener) return;
        if (pendingPacketCount.get() >= MAX_PENDING_PACKET_EVENTS) {
            return;
        }
        pendingPackets.offer(record);
        pendingPacketCount.incrementAndGet();
    }

    private void onClientTick(Minecraft mc) {
        clientTickCount++;
        if (persistentScripts.isEmpty()) return;
        if (!config.allowScripts || (safetyGuard != null && safetyGuard.isKillSwitchActive())) {
            pendingPackets.clear();
            pendingPacketCount.set(0);
            return;
        }

        for (PersistentScript ps : persistentScripts.values()) {
            if (!ps.enabled || !"tick".equals(ps.trigger)) continue;
            if ((clientTickCount % ps.intervalTicks) != 0) continue;
            JsonObject ctx = new JsonObject();
            ctx.addProperty("trigger", "tick");
            ctx.addProperty("tick", clientTickCount);
            runPersistentInvocation(mc, ps, ctx);
        }

        int processed = 0;
        while (processed < 20) {
            PacketInspector.PacketRecord rec = pendingPackets.poll();
            if (rec == null) break;
            pendingPacketCount.decrementAndGet();
            processed++;
            for (PersistentScript ps : persistentScripts.values()) {
                if (!ps.enabled || !"packet".equals(ps.trigger)) continue;
                if (!ps.packetFilterLower.isEmpty()
                        && !rec.packetId().toLowerCase(Locale.ROOT).contains(ps.packetFilterLower)
                        && !rec.className().toLowerCase(Locale.ROOT).contains(ps.packetFilterLower)) {
                    continue;
                }
                JsonObject ctx = rec.toJson(true);
                ctx.addProperty("trigger", "packet");
                runPersistentInvocation(mc, ps, ctx);
            }
        }
    }

    private void runPersistentInvocation(Minecraft mc, PersistentScript ps, JsonObject ctxObj) {
        long t0 = System.currentTimeMillis();
        List<String> consoleOut = new ArrayList<>();
        SandboxContext cx = (SandboxContext) contextFactory.enterContext();
        try {
            cx.startTimeMs = t0;
            cx.timeoutMs = ps.budgetMs;
            cx.executedInstructions = 0;
            cx.maxInstructions = 250_000L;
            cx.safetyGuard = safetyGuard;

            JsonObject enrichedCtx = ctxObj != null ? ctxObj.deepCopy() : new JsonObject();
            enrichedCtx.addProperty("scriptId", ps.id);
            enrichedCtx.addProperty("trigger", ps.trigger);
            enrichedCtx.addProperty("tick", clientTickCount);
            enrichedCtx.addProperty("runCount", ps.runCount + 1);
            enrichedCtx.addProperty("timestampMs", t0);

            attachSymbolWrapFactory(cx);
            Scriptable scope = cx.initSafeStandardObjects();
            populateScope(scope, mc, consoleOut);
            Object jsCtx = jsonToJs(cx, scope, enrichedCtx);
            ScriptableObject.putProperty(scope, "ctx", jsCtx);
            Object fnObj = ps.compiled.exec(cx, scope);
            Object rawResult;
            if (fnObj instanceof Function fn) {
                rawResult = fn.call(cx, scope, scope, new Object[]{jsCtx});
            } else {
                rawResult = fnObj;
            }
            ps.runCount++;
            ps.consecutiveErrors = 0;
            ps.lastRunAtMs = t0;
            ps.lastDurationMs = System.currentTimeMillis() - t0;
            ps.lastError = null;
            ps.lastResult = toJson(rawResult, 0);
            ps.appendLogs(consoleOut);
        } catch (Throwable t) {
            ps.errorCount++;
            ps.consecutiveErrors++;
            ps.lastRunAtMs = t0;
            ps.lastDurationMs = System.currentTimeMillis() - t0;
            ps.lastError = t.getClass().getSimpleName() + ": " + t.getMessage();
            consoleOut.add("[ERROR] " + ps.lastError);
            ps.appendLogs(consoleOut);
            if (ps.consecutiveErrors >= MAX_CONSECUTIVE_BG_ERRORS) {
                ps.enabled = false;
                ps.appendLogs(List.of("[AUTO-DISABLED] Script disabled after " + MAX_CONSECUTIVE_BG_ERRORS + " consecutive errors."));
            }
        } finally {
            Context.exit();
        }
    }

    public JsonObject evaluateIsolated(String code, int timeoutMs, long maxInstructions) {
        return evaluateIsolated(code, timeoutMs, maxInstructions, Map.of(), null);
    }

    public JsonObject evaluateIsolated(
            String code,
            int timeoutMs,
            long maxInstructions,
            Map<String, Object> extraGlobals,
            SymbolResolver testResolver
    ) {
        long t0 = System.currentTimeMillis();
        List<String> consoleOutput = new ArrayList<>();
        SandboxContext cx = (SandboxContext) contextFactory.enterContext();
        try {
            cx.startTimeMs = t0;
            cx.timeoutMs = Math.max(50, timeoutMs);
            cx.executedInstructions = 0;
            cx.maxInstructions = Math.max(10_000, maxInstructions);
            cx.safetyGuard = safetyGuard;
            SymbolResolver resolver = testResolver != null ? testResolver : (reflection != null ? reflection.getSymbolResolver() : null);
            if (resolver != null) {
                cx.setWrapFactory(new SymbolizedWrapFactory(resolver));
            }

            Scriptable scope = cx.initSafeStandardObjects();
            ScriptableObject.putProperty(scope, "console", Context.javaToJS(new ConsoleBridge(consoleOutput), scope));
            if (extraGlobals != null) {
                for (Map.Entry<String, Object> entry : extraGlobals.entrySet()) {
                    ScriptableObject.putProperty(scope, entry.getKey(), Context.javaToJS(entry.getValue(), scope));
                }
            }
            Object rawResult = evaluateCode(cx, scope, code);

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("durationMs", System.currentTimeMillis() - t0);
            res.addProperty("instructions", cx.executedInstructions);
            res.add("result", toJson(rawResult, 0));
            JsonArray outArr = new JsonArray();
            for (String line : consoleOutput) outArr.add(line);
            res.add("console", outArr);
            return res;
        } finally {
            Context.exit();
        }
    }
    public JsonObject execute(String code, int timeoutMsOverride) {
        if (!config.allowScripts) {
            throw new IllegalStateException("Script execution is disabled in config/mcmcp.json (allowScripts=false)");
        }
        if (safetyGuard.isKillSwitchActive()) {
            throw new IllegalStateException("Script execution blocked: MCP Kill Switch is active.");
        }
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("Script 'code' cannot be empty.");
        }

        int timeoutMs = timeoutMsOverride > 0
                ? Math.min(timeoutMsOverride, 10_000)
                : Math.max(200, Math.min(config.scriptTimeoutMs, 10_000));

        return dispatcher.call(() -> runOnMainThread(code, timeoutMs), timeoutMs + 2000L);
    }

    private JsonObject runOnMainThread(String code, int timeoutMs) {
        long t0 = System.currentTimeMillis();
        List<String> consoleOutput = new ArrayList<>();

        SandboxContext cx = (SandboxContext) contextFactory.enterContext();
        try {
            cx.startTimeMs = t0;
            cx.timeoutMs = timeoutMs;
            cx.executedInstructions = 0;
            cx.maxInstructions = Math.max(50_000, config.scriptInstructionLimit);
            cx.safetyGuard = safetyGuard;
            attachSymbolWrapFactory(cx);

            Scriptable scope = cx.initSafeStandardObjects();
            Minecraft mc = Minecraft.getInstance();
            populateScope(scope, mc, consoleOutput);
            Object rawResult = evaluateCode(cx, scope, code);

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("durationMs", System.currentTimeMillis() - t0);
            res.addProperty("instructions", cx.executedInstructions);
            res.add("result", toJson(rawResult, 0));

            JsonArray outArr = new JsonArray();
            for (String line : consoleOutput) {
                outArr.add(line);
            }
            res.add("console", outArr);
            return res;
        } finally {
            Context.exit();
        }
    }

    private void attachSymbolWrapFactory(Context cx) {
        SymbolResolver resolver = reflection != null ? reflection.getSymbolResolver() : null;
        if (resolver != null) {
            cx.setWrapFactory(new SymbolizedWrapFactory(resolver));
        }
    }

    private void populateScope(Scriptable scope, Minecraft mc, List<String> consoleOutput) {
        ScriptableObject.putProperty(scope, "mc", Context.javaToJS(mc, scope));
        ScriptableObject.putProperty(scope, "player", Context.javaToJS(mc != null ? mc.player : null, scope));
        ScriptableObject.putProperty(scope, "level", Context.javaToJS(mc != null ? mc.level : null, scope));
        ScriptableObject.putProperty(scope, "screen", Context.javaToJS(mc != null ? mc.screen : null, scope));
        ScriptableObject.putProperty(scope, "world", Context.javaToJS(worldScanner, scope));
        ScriptableObject.putProperty(scope, "gui", Context.javaToJS(guiInspector, scope));
        ScriptableObject.putProperty(scope, "packets", Context.javaToJS(packetInspector, scope));
        ScriptableObject.putProperty(scope, "events", Context.javaToJS(eventMonitor, scope));
        ScriptableObject.putProperty(scope, "logs", Context.javaToJS(logAppender, scope));
        ScriptableObject.putProperty(scope, "profiler", Context.javaToJS(profiler, scope));
        ScriptableObject.putProperty(scope, "overlay", Context.javaToJS(overlay, scope));
        ScriptableObject.putProperty(scope, "reflect", Context.javaToJS(reflection, scope));
        ScriptableObject.putProperty(scope, "console", Context.javaToJS(new ConsoleBridge(consoleOutput), scope));
    }

    private static Object jsonToJs(Context cx, Scriptable scope, JsonElement el) {
        if (el == null || el.isJsonNull()) return null;
        if (el.isJsonPrimitive()) {
            JsonPrimitive p = el.getAsJsonPrimitive();
            if (p.isBoolean()) return p.getAsBoolean();
            if (p.isNumber()) return p.getAsDouble();
            return p.getAsString();
        }
        if (el.isJsonArray()) {
            JsonArray arr = el.getAsJsonArray();
            Object[] items = new Object[arr.size()];
            for (int i = 0; i < arr.size(); i++) {
                items[i] = jsonToJs(cx, scope, arr.get(i));
            }
            return cx.newArray(scope, items);
        }
        if (el.isJsonObject()) {
            Scriptable jsObj = cx.newObject(scope);
            for (Map.Entry<String, JsonElement> entry : el.getAsJsonObject().entrySet()) {
                ScriptableObject.putProperty(jsObj, entry.getKey(), jsonToJs(cx, scope, entry.getValue()));
            }
            return jsObj;
        }
        return null;
    }

    private static Object evaluateCode(Context cx, Scriptable scope, String code) {
        try {
            return cx.evaluateString(scope, code, "mcp-script.js", 1, null);
        } catch (org.mozilla.javascript.EvaluatorException syntaxErr) {
            String wrapped = "(function() {\n" + code + "\n})()";
            return cx.evaluateString(scope, wrapped, "mcp-script.js", 1, null);
        }
    }

    private static JsonElement toJson(Object val, int depth) {
        if (val == null || val instanceof Undefined) return JsonNull.INSTANCE;
        if (val instanceof Wrapper w) {
            val = w.unwrap();
            if (val == null) return JsonNull.INSTANCE;
        }
        if (val instanceof JsonElement je) return je;
        if (val instanceof Boolean b) return new JsonPrimitive(b);
        if (val instanceof Number n) return new JsonPrimitive(n);
        if (val instanceof CharSequence s) return new JsonPrimitive(s.toString());
        if (depth >= 4) return new JsonPrimitive(String.valueOf(val));

        if (val instanceof NativeArray arr) {
            JsonArray out = new JsonArray();
            long len = Math.min(arr.getLength(), 200);
            for (int i = 0; i < len; i++) {
                out.add(toJson(arr.get(i, arr), depth + 1));
            }
            return out;
        }
        if (val instanceof NativeObject obj) {
            JsonObject out = new JsonObject();
            int count = 0;
            for (Object id : obj.getIds()) {
                if (count >= 100) break;
                String key = String.valueOf(id);
                out.add(key, toJson(obj.get(key, obj), depth + 1));
                count++;
            }
            return out;
        }
        if (val instanceof Iterable<?> it) {
            JsonArray out = new JsonArray();
            int count = 0;
            for (Object item : it) {
                if (count >= 200) break;
                out.add(toJson(item, depth + 1));
                count++;
            }
            return out;
        }
        if (val instanceof Map<?, ?> map) {
            JsonObject out = new JsonObject();
            int count = 0;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (count >= 100) break;
                out.add(String.valueOf(e.getKey()), toJson(e.getValue(), depth + 1));
                count++;
            }
            return out;
        }
        return new JsonPrimitive(String.valueOf(val));
    }
}