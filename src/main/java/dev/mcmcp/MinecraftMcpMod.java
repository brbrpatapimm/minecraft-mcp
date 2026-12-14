package dev.mcmcp;

import dev.mcmcp.action.ActionSimulator;
import dev.mcmcp.config.McpConfig;
import dev.mcmcp.core.MainThreadDispatcher;
import dev.mcmcp.core.SafetyGuard;
import dev.mcmcp.debug.EventMonitor;
import dev.mcmcp.debug.LogCaptureAppender;
import dev.mcmcp.debug.MetricsProfiler;
import dev.mcmcp.debug.PacketInspector;
import dev.mcmcp.debug.ReflectionInspector;
import dev.mcmcp.debug.VisualOverlayRenderer;
import dev.mcmcp.mcp.McpHttpServer;
import dev.mcmcp.mcp.McpToolRegistrar;
import dev.mcmcp.scan.GuiInspector;
import dev.mcmcp.scan.WorldScanner;
import dev.mcmcp.script.ScriptEngineService;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.class_124;
import net.minecraft.class_2558;
import net.minecraft.class_2561;
import net.minecraft.class_2568;
import net.minecraft.class_2596;
import net.minecraft.class_2960;
import net.minecraft.class_304;
import net.minecraft.class_310;
import net.minecraft.class_3675;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

public final class MinecraftMcpMod implements ClientModInitializer {
    public static final String MOD_ID = "mcmcp";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static volatile PacketInspector activePacketInspector;
    private static volatile MinecraftMcpMod instance;

    private McpConfig config;
    private SafetyGuard safetyGuard;
    private MainThreadDispatcher dispatcher;
    private WorldScanner worldScanner;
    private GuiInspector guiInspector;
    private MetricsProfiler profiler;
    private PacketInspector packetInspector;
    private EventMonitor eventMonitor;
    private LogCaptureAppender logAppender;
    private ReflectionInspector reflection;
    private VisualOverlayRenderer overlay;
    private ActionSimulator actionSimulator;
    private ScriptEngineService scriptEngine;
    private McpHttpServer mcpServer;
    private final AtomicInteger activeScripts = new AtomicInteger(0);
    private class_304 killSwitchKey;

    @Override
    public void onInitializeClient() {
        instance = this;
        LOGGER.info("[MCMCP] Initializing Minecraft Universal MCP client mod...");

        this.config = McpConfig.load();
        this.safetyGuard = new SafetyGuard();
        this.dispatcher = new MainThreadDispatcher(config.mainThreadTimeoutMs);

        this.worldScanner = new WorldScanner(dispatcher);
        this.guiInspector = new GuiInspector(dispatcher);
        this.profiler = new MetricsProfiler(dispatcher);
        this.packetInspector = new PacketInspector(config.packetBufferSize);
        activePacketInspector = this.packetInspector;

        this.eventMonitor = new EventMonitor(config.eventBufferSize);
        this.logAppender = new LogCaptureAppender(config.logBufferSize);
        this.reflection = new ReflectionInspector(config, dispatcher);
        this.overlay = new VisualOverlayRenderer(config, safetyGuard, activeScripts::get);
        this.actionSimulator = new ActionSimulator(config, dispatcher, safetyGuard);
        this.scriptEngine = new ScriptEngineService(
                config,
                dispatcher,
                safetyGuard,
                worldScanner,
                guiInspector,
                packetInspector,
                eventMonitor,
                logAppender,
                profiler,
                overlay,
                reflection
        );

        // Attach capture & rendering hooks
        logAppender.attach();
        eventMonitor.registerFabricHooks();
        overlay.register();
        actionSimulator.registerHooks();
        safetyGuard.registerStopHook(overlay::clearAll);

        // Record per-frame timing for profiler
        HudElementRegistry.addLast(
                class_2960.method_60655(MOD_ID, "frame_profiler"),
                (graphics, tickCounter) -> profiler.recordFrame()
        );

        // Register emergency kill switch hotkey (default: F9)
        killSwitchKey = KeyBindingHelper.registerKeyBinding(new class_304(
                "key.mcmcp.kill_switch",
                class_3675.class_307.field_1668,
                GLFW.GLFW_KEY_F9,
                class_304.class_11900.field_63465
        ));

        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);

        // Register /mcmcp client commands
        registerCommands();

        // Build and start MCP HTTP server
        startServer();

        // Clean shutdown when client closes
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> shutdown());
    }

    private void onClientTick(class_310 mc) {
        if (killSwitchKey != null) {
            while (killSwitchKey.method_1436()) {
                if (safetyGuard.isKillSwitchActive()) {
                    safetyGuard.resume();
                    sendClientToast(mc, class_2561.method_43470("[MCP] Resumed (kill switch cleared).")
                            .method_27692(class_124.field_1060));
                } else {
                    safetyGuard.emergencyStopAll();
                    sendClientToast(mc, class_2561.method_43470("[MCP] EMERGENCY STOP activated! All actions & overlays halted.")
                            .method_27692(class_124.field_1061));
                }
            }
        }
    }

    private synchronized void startServer() {
        if (mcpServer != null && mcpServer.isRunning()) {
            mcpServer.stop();
        }
        mcpServer = new McpHttpServer(config, safetyGuard);
        McpToolRegistrar.registerAll(
                mcpServer,
                config,
                safetyGuard,
                worldScanner,
                guiInspector,
                profiler,
                packetInspector,
                eventMonitor,
                logAppender,
                reflection,
                overlay,
                actionSimulator,
                scriptEngine,
                activeScripts
        );

        if (!config.enabled) {
            LOGGER.info("[MCMCP] Server disabled in config ({}). Use /mcmcp restart after enabling.", McpConfig.getConfigPath());
            return;
        }

        try {
            mcpServer.start();
            LOGGER.info("[MCMCP] Ready at {} with {} tools. Config: {}",
                    mcpServer.getEndpointUrl(), mcpServer.getToolCount(), McpConfig.getConfigPath());
        } catch (IOException e) {
            LOGGER.error("[MCMCP] Failed to start MCP HTTP server on {}:{}: {}", config.host, config.port, e.getMessage(), e);
        }
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((cmdDispatcher, registryAccess) -> {
            cmdDispatcher.register(ClientCommandManager.literal("mcmcp")
                    .executes(ctx -> {
                        ctx.getSource().sendFeedback(buildStatusComponent());
                        return 1;
                    })
                    .then(ClientCommandManager.literal("status").executes(ctx -> {
                        ctx.getSource().sendFeedback(buildStatusComponent());
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("token").executes(ctx -> {
                        String token = config.authToken != null ? config.authToken : "";
                        class_2561 copyToken = class_2561.method_43470(token)
                                .method_27694(style -> style
                                        .method_10977(class_124.field_1075)
                                        .method_30938(true)
                                        .method_10958(new class_2558.class_10606(token))
                                        .method_10949(new class_2568.class_10613(class_2561.method_43470("Click to copy Bearer token"))));
                        ctx.getSource().sendFeedback(class_2561.method_43470("[MCP] Token: ")
                                .method_27692(class_124.field_1080)
                                .method_10852(copyToken));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("regen-token").executes(ctx -> {
                        String newToken = config.regenerateToken();
                        class_2561 copyToken = class_2561.method_43470(newToken)
                                .method_27694(style -> style
                                        .method_10977(class_124.field_1075)
                                        .method_30938(true)
                                        .method_10958(new class_2558.class_10606(newToken))
                                        .method_10949(new class_2568.class_10613(class_2561.method_43470("Click to copy new Bearer token"))));
                        ctx.getSource().sendFeedback(class_2561.method_43470("[MCP] Regenerated token: ")
                                .method_27692(class_124.field_1054)
                                .method_10852(copyToken));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("stop").executes(ctx -> {
                        safetyGuard.emergencyStopAll();
                        ctx.getSource().sendFeedback(class_2561.method_43470("[MCP] Emergency kill switch ACTIVATED. All actions/overlays stopped.")
                                .method_27692(class_124.field_1061));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("resume").executes(ctx -> {
                        safetyGuard.resume();
                        ctx.getSource().sendFeedback(class_2561.method_43470("[MCP] Kill switch CLEARED. Actions & scripts resumed.")
                                .method_27692(class_124.field_1060));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("restart").executes(ctx -> {
                        McpConfig reloaded = McpConfig.load();
                        copyConfigFields(reloaded, this.config);
                        startServer();
                        ctx.getSource().sendFeedback(class_2561.method_43470("[MCP] Server restarted at " + mcpServer.getEndpointUrl()
                                + " (" + mcpServer.getToolCount() + " tools).")
                                .method_27692(class_124.field_1060));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("hud").executes(ctx -> {
                        config.showHudStatus = !config.showHudStatus;
                        config.save();
                        ctx.getSource().sendFeedback(class_2561.method_43470("[MCP] HUD status badge: "
                                + (config.showHudStatus ? "ON" : "OFF"))
                                .method_27692(class_124.field_1075));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("clear-overlays").executes(ctx -> {
                        overlay.clearAll();
                        ctx.getSource().sendFeedback(class_2561.method_43470("[MCP] Cleared all 3D & HUD debug overlays.")
                                .method_27692(class_124.field_1075));
                        return 1;
                    }))
            );
        });
    }

    private class_2561 buildStatusComponent() {
        boolean running = mcpServer != null && mcpServer.isRunning();
        String endpoint = mcpServer != null ? mcpServer.getEndpointUrl() : ("http://" + config.host + ":" + config.port + "/mcp");
        int tools = mcpServer != null ? mcpServer.getToolCount() : 0;
        String state = safetyGuard.isKillSwitchActive() ? "KILLED" : (running ? "ONLINE" : "OFFLINE");
        class_124 stateColor = safetyGuard.isKillSwitchActive()
                ? class_124.field_1061
                : (running ? class_124.field_1060 : class_124.field_1054);

        return class_2561.method_43470("[MCP] ")
                .method_27692(class_124.field_1075)
                .method_10852(class_2561.method_43470(state).method_27692(stateColor))
                .method_10852(class_2561.method_43470(" | " + endpoint
                        + " | tools=" + tools
                        + " | reqs=" + safetyGuard.getTotalRequests()
                        + " | auth=" + (config.requireAuth ? "bearer" : "off")
                        + " | killKey=F9")
                        .method_27692(class_124.field_1080));
    }

    private static void copyConfigFields(McpConfig src, McpConfig dst) {
        dst.enabled = src.enabled;
        dst.host = src.host;
        dst.port = src.port;
        dst.authToken = src.authToken;
        dst.requireAuth = src.requireAuth;
        dst.allowScripts = src.allowScripts;
        dst.allowInputSimulation = src.allowInputSimulation;
        dst.allowReflection = src.allowReflection;
        dst.showHudStatus = src.showHudStatus;
        dst.mainThreadTimeoutMs = src.mainThreadTimeoutMs;
        dst.scriptInstructionLimit = src.scriptInstructionLimit;
        dst.scriptTimeoutMs = src.scriptTimeoutMs;
        dst.logBufferSize = src.logBufferSize;
        dst.packetBufferSize = src.packetBufferSize;
        dst.eventBufferSize = src.eventBufferSize;
    }

    private static void sendClientToast(class_310 mc, class_2561 message) {
        if (mc != null && mc.field_1724 != null) {
            mc.field_1724.method_7353(message, false);
        }
    }

    public synchronized void shutdown() {
        LOGGER.info("[MCMCP] Shutting down Minecraft Universal MCP...");
        activePacketInspector = null;
        if (safetyGuard != null) {
            safetyGuard.emergencyStopAll();
        }
        if (mcpServer != null) {
            mcpServer.stop();
        }
        if (logAppender != null) {
            logAppender.detach();
        }
    }

    public static void onPacketReceived(class_2596<?> packet) {
        PacketInspector inspector = activePacketInspector;
        if (inspector != null && packet != null) {
            inspector.record("S2C", packet);
        }
    }

    public static void onPacketSent(class_2596<?> packet) {
        PacketInspector inspector = activePacketInspector;
        if (inspector != null && packet != null) {
            inspector.record("C2S", packet);
        }
    }

    public static MinecraftMcpMod getInstance() {
        return instance;
    }
}