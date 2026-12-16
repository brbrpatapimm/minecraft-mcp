package dev.mcmcp;

import com.mojang.blaze3d.platform.InputConstants;
import dev.mcmcp.action.ActionRecorder;
import dev.mcmcp.action.ActionSimulator;
import dev.mcmcp.action.ScreenUiController;
import dev.mcmcp.action.SessionController;
import dev.mcmcp.config.McpConfig;
import dev.mcmcp.core.EventWaiter;
import dev.mcmcp.core.MainThreadDispatcher;
import dev.mcmcp.core.SafetyGuard;
import dev.mcmcp.debug.CrashAnalyzer;
import dev.mcmcp.debug.ErrorFingerprinter;
import dev.mcmcp.debug.EventMonitor;
import dev.mcmcp.debug.FreezeWatchdog;
import dev.mcmcp.debug.LogCaptureAppender;
import dev.mcmcp.debug.MetricsProfiler;
import dev.mcmcp.debug.PacketInspector;
import dev.mcmcp.debug.ReflectionInspector;
import dev.mcmcp.debug.RegistryInspector;
import dev.mcmcp.debug.SymbolResolver;
import dev.mcmcp.debug.VisualOverlayRenderer;
import dev.mcmcp.mcp.McpHttpServer;
import dev.mcmcp.mcp.McpToolRegistrar;
import dev.mcmcp.scan.BlockWatcher;
import dev.mcmcp.scan.GuiInspector;
import dev.mcmcp.scan.HudContextScanner;
import dev.mcmcp.scan.WorldScanner;
import dev.mcmcp.script.ScriptEngineService;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.protocol.Packet;
import net.minecraft.resources.Identifier;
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
    private HudContextScanner hudScanner;
    private MetricsProfiler profiler;
    private PacketInspector packetInspector;
    private EventMonitor eventMonitor;
    private LogCaptureAppender logAppender;
    private SymbolResolver symbolResolver;
    private ReflectionInspector reflection;
    private CrashAnalyzer crashAnalyzer;
    private ErrorFingerprinter errorFingerprinter;
    private FreezeWatchdog freezeWatchdog;
    private VisualOverlayRenderer overlay;
    private ActionSimulator actionSimulator;
    private ScreenUiController screenUiController;
    private BlockWatcher blockWatcher;
    private RegistryInspector registryInspector;
    private SessionController sessionController;
    private ActionRecorder actionRecorder;
    private EventWaiter eventWaiter;
    private ScriptEngineService scriptEngine;
    private McpHttpServer mcpServer;
    private final AtomicInteger activeScripts = new AtomicInteger(0);
    private KeyMapping killSwitchKey;

    @Override
    public void onInitializeClient() {
        instance = this;
        LOGGER.info("[MCMCP] Initializing Minecraft Universal MCP client mod...");

        this.config = McpConfig.load();
        this.safetyGuard = new SafetyGuard();
        this.dispatcher = new MainThreadDispatcher(config.mainThreadTimeoutMs);

        this.worldScanner = new WorldScanner(dispatcher);
        this.guiInspector = new GuiInspector(dispatcher);
        this.hudScanner = new HudContextScanner(dispatcher, config.chatBufferSize);
        this.profiler = new MetricsProfiler(dispatcher);
        this.packetInspector = new PacketInspector(config.packetBufferSize, config.capturePacketFieldsByDefault);
        activePacketInspector = this.packetInspector;

        this.eventMonitor = new EventMonitor(config.eventBufferSize);
        this.logAppender = new LogCaptureAppender(config.logBufferSize);
        this.symbolResolver = new SymbolResolver();
        this.logAppender.setSymbolResolver(symbolResolver);
        this.reflection = new ReflectionInspector(config, dispatcher, symbolResolver);
        this.crashAnalyzer = new CrashAnalyzer(symbolResolver, reflection);
        this.errorFingerprinter = new ErrorFingerprinter(256);
        this.errorFingerprinter.setSymbolResolver(symbolResolver);
        this.errorFingerprinter.setCrashAnalyzer(crashAnalyzer);
        this.errorFingerprinter.setContextProvider(() -> {
            com.google.gson.JsonObject ctx = new com.google.gson.JsonObject();
            if (eventMonitor != null) {
                if (eventMonitor.getLastScreenClass() != null) {
                    ctx.addProperty("screen", eventMonitor.getLastScreenClass());
                }
                if (eventMonitor.getLastScreenTitle() != null) {
                    ctx.addProperty("screenTitle", eventMonitor.getLastScreenTitle());
                }
                ctx.add("recentEvents", eventMonitor.getRecentCompact(5));
            }
            if (packetInspector != null) {
                ctx.add("recentPackets", packetInspector.getRecentCompact(5));
            }
            return ctx;
        });
        this.logAppender.setErrorFingerprinter(errorFingerprinter);
        this.freezeWatchdog = new FreezeWatchdog(symbolResolver, crashAnalyzer, config.freezeWatchdogThresholdMs);
        this.freezeWatchdog.setOnFreezeDetected(incident -> {
            if (eventMonitor != null) {
                eventMonitor.emit("client_freeze_detected", incident);
            }
        });
        this.overlay = new VisualOverlayRenderer(config, safetyGuard, () -> activeScripts.get() + (scriptEngine != null ? scriptEngine.getPersistentScriptCount() : 0));
        this.actionSimulator = new ActionSimulator(config, dispatcher, safetyGuard);
        this.actionSimulator.setHudScanner(hudScanner);
        this.screenUiController = new ScreenUiController(config, dispatcher, safetyGuard);
        this.blockWatcher = new BlockWatcher(dispatcher, safetyGuard);
        this.registryInspector = new RegistryInspector();
        this.sessionController = new SessionController(config, dispatcher, safetyGuard, () -> this.mcpServer);
        this.actionRecorder = new ActionRecorder(hudScanner);
        this.eventWaiter = new EventWaiter(dispatcher, safetyGuard, hudScanner, packetInspector, actionSimulator);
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
        hudScanner.registerFabricHooks();
        overlay.register();
        actionSimulator.registerHooks();
        blockWatcher.registerHooks();
        actionRecorder.registerHooks();
        scriptEngine.registerHooks();
        safetyGuard.registerStopHook(overlay::clearAll);

        // Record per-frame timing for profiler
        HudElementRegistry.addLast(
                Identifier.fromNamespaceAndPath(MOD_ID, "frame_profiler"),
                (graphics, tickCounter) -> profiler.recordFrame()
        );

        // Register emergency kill switch hotkey (default: F9)
        killSwitchKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.mcmcp.kill_switch",
                InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_F9,
                KeyMapping.Category.DEBUG
        ));

        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);

        if (config.freezeWatchdogEnabled) {
            freezeWatchdog.start();
        }

        // Register /mcmcp client commands
        registerCommands();

        // Build and start MCP HTTP server
        startServer();

        // Clean shutdown when client closes
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> shutdown());
    }

    private void onClientTick(Minecraft mc) {
        if (freezeWatchdog != null) {
            String screenName = (mc != null && mc.screen != null) ? mc.screen.getClass().getName() : null;
            freezeWatchdog.heartbeat(screenName);
        }
        if (killSwitchKey != null) {
            while (killSwitchKey.consumeClick()) {
                if (safetyGuard.isKillSwitchActive()) {
                    safetyGuard.resume();
                    sendClientToast(mc, Component.literal("[MCP] Resumed (kill switch cleared).")
                            .withStyle(ChatFormatting.GREEN));
                } else {
                    safetyGuard.emergencyStopAll();
                    sendClientToast(mc, Component.literal("[MCP] EMERGENCY STOP activated! All actions & overlays halted.")
                            .withStyle(ChatFormatting.RED));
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
                hudScanner,
                eventWaiter,
                profiler,
                packetInspector,
                eventMonitor,
                logAppender,
                symbolResolver,
                reflection,
                crashAnalyzer,
                errorFingerprinter,
                freezeWatchdog,
                overlay,
                actionSimulator,
                screenUiController,
                blockWatcher,
                registryInspector,
                sessionController,
                actionRecorder,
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
                        Component copyToken = Component.literal(token)
                                .withStyle(style -> style
                                        .withColor(ChatFormatting.AQUA)
                                        .withUnderlined(true)
                                        .withClickEvent(new ClickEvent.CopyToClipboard(token))
                                        .withHoverEvent(new HoverEvent.ShowText(Component.literal("Click to copy Bearer token"))));
                        ctx.getSource().sendFeedback(Component.literal("[MCP] Token: ")
                                .withStyle(ChatFormatting.GRAY)
                                .append(copyToken));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("regen-token").executes(ctx -> {
                        String newToken = config.regenerateToken();
                        Component copyToken = Component.literal(newToken)
                                .withStyle(style -> style
                                        .withColor(ChatFormatting.AQUA)
                                        .withUnderlined(true)
                                        .withClickEvent(new ClickEvent.CopyToClipboard(newToken))
                                        .withHoverEvent(new HoverEvent.ShowText(Component.literal("Click to copy new Bearer token"))));
                        ctx.getSource().sendFeedback(Component.literal("[MCP] Regenerated token: ")
                                .withStyle(ChatFormatting.YELLOW)
                                .append(copyToken));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("stop").executes(ctx -> {
                        safetyGuard.emergencyStopAll();
                        ctx.getSource().sendFeedback(Component.literal("[MCP] Emergency kill switch ACTIVATED. All actions/overlays stopped.")
                                .withStyle(ChatFormatting.RED));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("resume").executes(ctx -> {
                        safetyGuard.resume();
                        ctx.getSource().sendFeedback(Component.literal("[MCP] Kill switch CLEARED. Actions & scripts resumed.")
                                .withStyle(ChatFormatting.GREEN));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("restart").executes(ctx -> {
                        McpConfig reloaded = McpConfig.load();
                        copyConfigFields(reloaded, this.config);
                        packetInspector.setCaptureFields(this.config.capturePacketFieldsByDefault);
                        startServer();
                        ctx.getSource().sendFeedback(Component.literal("[MCP] Server restarted at " + mcpServer.getEndpointUrl()
                                + " (" + mcpServer.getToolCount() + " tools).")
                                .withStyle(ChatFormatting.GREEN));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("hud").executes(ctx -> {
                        config.showHudStatus = !config.showHudStatus;
                        config.save();
                        ctx.getSource().sendFeedback(Component.literal("[MCP] HUD status badge: "
                                + (config.showHudStatus ? "ON" : "OFF"))
                                .withStyle(ChatFormatting.AQUA));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("clear-overlays").executes(ctx -> {
                        overlay.clearAll();
                        ctx.getSource().sendFeedback(Component.literal("[MCP] Cleared all 3D & HUD debug overlays.")
                                .withStyle(ChatFormatting.AQUA));
                        return 1;
                    }))
            );
        });
    }

    private Component buildStatusComponent() {
        boolean running = mcpServer != null && mcpServer.isRunning();
        String endpoint = mcpServer != null ? mcpServer.getEndpointUrl() : ("http://" + config.host + ":" + config.port + "/mcp");
        int tools = mcpServer != null ? mcpServer.getToolCount() : 0;
        String state = safetyGuard.isKillSwitchActive() ? "KILLED" : (running ? "ONLINE" : "OFFLINE");
        ChatFormatting stateColor = safetyGuard.isKillSwitchActive()
                ? ChatFormatting.RED
                : (running ? ChatFormatting.GREEN : ChatFormatting.YELLOW);

        return Component.literal("[MCP] ")
                .withStyle(ChatFormatting.AQUA)
                .append(Component.literal(state).withStyle(stateColor))
                .append(Component.literal(" | " + endpoint
                        + " | tools=" + tools
                        + " | reqs=" + safetyGuard.getTotalRequests()
                        + " | auth=" + (config.requireAuth ? "bearer" : "off")
                        + " | killKey=F9")
                        .withStyle(ChatFormatting.GRAY));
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
        dst.capturePacketFieldsByDefault = src.capturePacketFieldsByDefault;
        dst.logBufferSize = src.logBufferSize;
        dst.packetBufferSize = src.packetBufferSize;
        dst.eventBufferSize = src.eventBufferSize;
        dst.freezeWatchdogEnabled = src.freezeWatchdogEnabled;
        dst.freezeWatchdogThresholdMs = src.freezeWatchdogThresholdMs;
    }

    private static void sendClientToast(Minecraft mc, Component message) {
        if (mc != null && mc.player != null) {
            mc.player.displayClientMessage(message, false);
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
        if (freezeWatchdog != null) {
            freezeWatchdog.stop();
        }
        if (logAppender != null) {
            logAppender.detach();
        }
    }

    public static void onPacketReceived(Packet<?> packet) {
        PacketInspector inspector = activePacketInspector;
        if (inspector != null && packet != null) {
            inspector.record("S2C", packet);
        }
    }

    public static void onPacketSent(Packet<?> packet) {
        PacketInspector inspector = activePacketInspector;
        if (inspector != null && packet != null) {
            inspector.record("C2S", packet);
        }
    }

    public static MinecraftMcpMod getInstance() {
        return instance;
    }
}