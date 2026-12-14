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
import dev.mcmcp.debug.VisualOverlayRenderer;
import dev.mcmcp.scan.GuiInspector;
import dev.mcmcp.scan.WorldScanner;
import org.mozilla.javascript.ClassShutter;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.ContextFactory;
import org.mozilla.javascript.NativeArray;
import org.mozilla.javascript.NativeObject;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;
import org.mozilla.javascript.Undefined;
import org.mozilla.javascript.Wrapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.class_310;

public final class ScriptEngineService {
    private static final List<String> BLOCKED_PREFIXES = List.of(
            "java.lang.Process",
            "java.lang.Runtime",
            "java.io.File",
            "java.nio.file.",
            "java.net.",
            "javax.script.",
            "sun.",
            "com.sun.",
            "jdk."
    );

    private static final ClassShutter SANDBOX_SHUTTER = fullClassName -> {
        if (fullClassName == null) return false;
        if ("java.lang.System".equals(fullClassName)) return false;
        for (String prefix : BLOCKED_PREFIXES) {
            if (fullClassName.startsWith(prefix)) {
                return false;
            }
        }
        return true;
    };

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

            Scriptable scope = cx.initSafeStandardObjects();
            class_310 mc = class_310.method_1551();

            ScriptableObject.putProperty(scope, "mc", Context.javaToJS(mc, scope));
            ScriptableObject.putProperty(scope, "player", Context.javaToJS(mc.field_1724, scope));
            ScriptableObject.putProperty(scope, "level", Context.javaToJS(mc.field_1687, scope));
            ScriptableObject.putProperty(scope, "screen", Context.javaToJS(mc.field_1755, scope));
            ScriptableObject.putProperty(scope, "world", Context.javaToJS(worldScanner, scope));
            ScriptableObject.putProperty(scope, "gui", Context.javaToJS(guiInspector, scope));
            ScriptableObject.putProperty(scope, "packets", Context.javaToJS(packetInspector, scope));
            ScriptableObject.putProperty(scope, "events", Context.javaToJS(eventMonitor, scope));
            ScriptableObject.putProperty(scope, "logs", Context.javaToJS(logAppender, scope));
            ScriptableObject.putProperty(scope, "profiler", Context.javaToJS(profiler, scope));
            ScriptableObject.putProperty(scope, "overlay", Context.javaToJS(overlay, scope));
            ScriptableObject.putProperty(scope, "reflect", Context.javaToJS(reflection, scope));
            ScriptableObject.putProperty(scope, "console", Context.javaToJS(new ConsoleBridge(consoleOutput), scope));

            // Wrap in an IIFE if script contains 'return' at top level
            String wrapped = "(function() {\n" + code + "\n})()";
            Object rawResult;
            try {
                rawResult = cx.evaluateString(scope, wrapped, "mcp-script.js", 1, null);
            } catch (org.mozilla.javascript.EvaluatorException syntaxErr) {
                // Fallback for bare expression like `player.getHealth()`
                rawResult = cx.evaluateString(scope, code, "mcp-script.js", 1, null);
            }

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