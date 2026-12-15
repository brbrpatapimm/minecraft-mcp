package dev.mcmcp.action;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.mcmcp.config.McpConfig;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.MainThreadDispatcher;
import dev.mcmcp.core.SafetyGuard;
import dev.mcmcp.mcp.McpHttpServer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.ServerList;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.storage.LevelStorageSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Manages client session discovery (multi-instance bridges), saved worlds/servers listing,
 * and safe join/rejoin/disconnect transitions.
 */
public final class SessionController {
    private final McpConfig config;
    private final MainThreadDispatcher dispatcher;
    private final SafetyGuard safetyGuard;
    private final Supplier<McpHttpServer> serverSupplier;

    public SessionController(
            McpConfig config,
            MainThreadDispatcher dispatcher,
            SafetyGuard safetyGuard,
            Supplier<McpHttpServer> serverSupplier
    ) {
        this.config = config;
        this.dispatcher = dispatcher;
        this.safetyGuard = safetyGuard;
        this.serverSupplier = serverSupplier;
    }

    public JsonObject handle(JsonObject args) {
        String action = JsonUtil.getString(args, "action", "status").toLowerCase(Locale.ROOT).trim();
        return switch (action) {
            case "status" -> getSessionStatus();
            case "list_worlds" -> listWorlds();
            case "join_world", "join_server" -> joinWorld(
                    JsonUtil.getString(args, "serverIp", ""),
                    JsonUtil.getString(args, "serverName", "MCP Server"),
                    JsonUtil.getString(args, "worldName", "")
            );
            case "disconnect" -> disconnect();
            default -> JsonUtil.error(
                    "Unknown session_control action: '" + action + "'.",
                    "Valid actions: status, list_worlds, join_world, disconnect."
            );
        };
    }

    public JsonObject getSessionStatus() {
        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            McpHttpServer srv = serverSupplier.get();
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("inWorld", mc.level != null && mc.player != null);
            res.addProperty("singleplayer", mc.isLocalServer());
            res.addProperty("screen", mc.screen != null ? mc.screen.getClass().getSimpleName() : "none");
            if (mc.getCurrentServer() != null) {
                res.addProperty("serverIp", mc.getCurrentServer().ip);
                res.addProperty("serverName", mc.getCurrentServer().name);
            }
            if (srv != null) {
                res.addProperty("endpoint", srv.getEndpointUrl());
                res.addProperty("boundPort", srv.getBoundPort());
            }
            res.addProperty("pid", ProcessHandle.current().pid());
            res.add("discoveredInstances", listDiscoveryBridges());
            return res;
        });
    }

    public JsonObject listWorlds() {
        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);

            JsonArray spWorlds = new JsonArray();
            try {
                LevelStorageSource.LevelCandidates candidates = mc.getLevelSource().findLevelCandidates();
                for (LevelStorageSource.LevelDirectory dir : candidates.levels()) {
                    JsonObject w = new JsonObject();
                    w.addProperty("folderName", dir.directoryName());
                    w.addProperty("path", dir.path().toAbsolutePath().toString());
                    spWorlds.add(w);
                }
            } catch (Throwable t) {
                res.addProperty("singleplayerError", t.getMessage());
            }
            res.add("singleplayerWorlds", spWorlds);

            JsonArray mpServers = new JsonArray();
            try {
                ServerList serverList = new ServerList(mc);
                serverList.load();
                for (int i = 0; i < serverList.size(); i++) {
                    ServerData data = serverList.get(i);
                    JsonObject s = new JsonObject();
                    s.addProperty("index", i);
                    s.addProperty("name", data.name);
                    s.addProperty("ip", data.ip);
                    mpServers.add(s);
                }
            } catch (Throwable t) {
                res.addProperty("multiplayerError", t.getMessage());
            }
            res.add("multiplayerServers", mpServers);
            return res;
        });
    }

    public JsonObject joinWorld(String serverIp, String serverName, String worldName) {
        if (safetyGuard.isKillSwitchActive()) {
            throw new IllegalStateException("session_control blocked: MCP Kill Switch is active.");
        }
        if (!config.allowInputSimulation) {
            throw new IllegalStateException("session_control join_world requires allowInputSimulation=true.");
        }
        if ((serverIp == null || serverIp.isBlank()) && (worldName == null || worldName.isBlank())) {
            throw new IllegalArgumentException("Provide either 'serverIp' (multiplayer) or 'worldName' (singleplayer).");
        }
        long timeoutMs = Math.max(config.mainThreadTimeoutMs, 15000);
        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.level != null) {
                disconnectCurrentLevel(mc);
            }
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            if (serverIp != null && !serverIp.isBlank()) {
                String cleanIp = serverIp.trim();
                String cleanName = (serverName == null || serverName.isBlank()) ? cleanIp : serverName.trim();
                ServerAddress address = ServerAddress.parseString(cleanIp);
                ServerData data = new ServerData(cleanName, cleanIp, ServerData.Type.OTHER);
                ConnectScreen.startConnecting(new TitleScreen(), mc, address, data, false, null);
                res.addProperty("mode", "multiplayer");
                res.addProperty("serverIp", cleanIp);
                res.addProperty("hint", "Call wait_for(event='world_change', timeoutMs=15000) to confirm connection.");
            } else {
                String cleanWorld = worldName.trim();
                mc.createWorldOpenFlows().openWorld(cleanWorld, () -> mc.setScreen(new TitleScreen()));
                res.addProperty("mode", "singleplayer");
                res.addProperty("worldName", cleanWorld);
                res.addProperty("hint", "Call wait_for(event='world_change', timeoutMs=15000) to confirm load.");
            }
            return res;
        }, timeoutMs);
    }

    public JsonObject disconnect() {
        if (safetyGuard.isKillSwitchActive()) {
            throw new IllegalStateException("session_control blocked: MCP Kill Switch is active.");
        }
        if (!config.allowInputSimulation) {
            throw new IllegalStateException("session_control disconnect requires allowInputSimulation=true.");
        }
        long timeoutMs = Math.max(config.mainThreadTimeoutMs, 15000);
        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            boolean wasInWorld = mc.level != null;
            if (wasInWorld) {
                disconnectCurrentLevel(mc);
            }
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("disconnected", wasInWorld);
            return res;
        }, timeoutMs);
    }

    private static void disconnectCurrentLevel(Minecraft mc) {
        if (mc.level == null) return;
        boolean local = mc.isLocalServer();
        mc.level.disconnect(Component.literal("Disconnected by MCP"));
        if (local) {
            mc.disconnectWithSavingScreen();
        } else {
            mc.disconnectWithProgressScreen();
        }
        mc.setScreen(new TitleScreen());
    }

    public static JsonArray listDiscoveryBridges() {
        JsonArray arr = new JsonArray();
        Path dir = Path.of(System.getProperty("user.home", "."), ".mcmcp", "bridges");
        if (!Files.isDirectory(dir)) return arr;
        try (Stream<Path> stream = Files.list(dir)) {
            for (Path p : stream.filter(f -> f.getFileName().toString().endsWith(".json")).toList()) {
                try {
                    String raw = Files.readString(p, StandardCharsets.UTF_8);
                    JsonObject obj = JsonParser.parseString(raw).getAsJsonObject();
                    if (obj.has("pid") && obj.get("pid").isJsonPrimitive()) {
                        long pid = obj.get("pid").getAsLong();
                        boolean alive = pid > 0 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
                        if (!alive) {
                            Files.deleteIfExists(p);
                            continue;
                        }
                    }
                    // Strip authToken from list output for safety
                    JsonObject safe = new JsonObject();
                    for (String k : obj.keySet()) {
                        if (!"authToken".equals(k)) safe.add(k, obj.get(k));
                    }
                    arr.add(safe);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return arr;
    }
}