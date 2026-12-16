package dev.mcmcp.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.mcmcp.mcp.McpTool.Annotations;
import dev.mcmcp.action.ActionRecorder;
import dev.mcmcp.action.ActionSimulator;
import dev.mcmcp.action.ScreenUiController;
import dev.mcmcp.action.SessionController;
import dev.mcmcp.config.McpConfig;
import dev.mcmcp.core.EventWaiter;
import dev.mcmcp.core.JsonUtil;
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
import dev.mcmcp.scan.BlockWatcher;
import dev.mcmcp.scan.GuiInspector;
import dev.mcmcp.scan.HudContextScanner;
import dev.mcmcp.scan.WorldScanner;
import net.minecraft.client.Minecraft;
import dev.mcmcp.script.ScriptEngineService;
import net.minecraft.SharedConstants;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

public final class McpToolRegistrar {
    private McpToolRegistrar() {}

    public static void registerAll(
            McpHttpServer server,
            McpConfig config,
            SafetyGuard safetyGuard,
            WorldScanner worldScanner,
            GuiInspector guiInspector,
            HudContextScanner hudScanner,
            EventWaiter eventWaiter,
            MetricsProfiler profiler,
            PacketInspector packetInspector,
            EventMonitor eventMonitor,
            LogCaptureAppender logAppender,
            SymbolResolver symbolResolver,
            ReflectionInspector reflection,
            CrashAnalyzer crashAnalyzer,
            ErrorFingerprinter errorFingerprinter,
            FreezeWatchdog freezeWatchdog,
            VisualOverlayRenderer overlay,
            ActionSimulator actionSimulator,
            ScreenUiController screenUiController,
            BlockWatcher blockWatcher,
            RegistryInspector registryInspector,
            SessionController sessionController,
            ActionRecorder actionRecorder,
            ScriptEngineService scriptEngine,
            AtomicInteger activeScripts
    ) {
        // 0. High-Efficiency Agentic Composite Tools
        server.registerTool(new McpTool(
                "get_snapshot",
                "Fast 1-call compact situational awareness snapshot: world/dimension/weather/FPS, player pos/rot/HP/food/held items, crosshair target, open GUI summary, nearest entities, recent WARN/ERROR logs, and MCP safety/script flags. Prefer this first before calling multiple granular scan tools.",
                schema(
                        entry("nearbyRadius", JsonUtil.prop("number", "Radius in blocks for nearby entities (1-64, default: 16)")),
                        entry("maxEntities", JsonUtil.prop("integer", "Max closest entities to include (0-30, default: 8)")),
                        entry("includeInventory", JsonUtil.prop("boolean", "Include non-empty inventory slots (default: false)")),
                        entry("includeRecentErrors", JsonUtil.prop("boolean", "Include up to 5 recent WARN/ERROR logs (default: true)")),
                        entry("includeHud", JsonUtil.prop("boolean", "Include compact scoreboard/bossbar/recent chat summary (default: false)")),
                        entry("compact", JsonUtil.prop("boolean", "Compact mode: omits nearbyEntities and recentErrors by default to minimize tokens (default: false)")),
                        entry("sections", JsonUtil.arrayProp("Optional list of top-level sections to keep (e.g. ['world','player','hud','mcp','recentErrors'])", JsonUtil.prop("string", "Section name"))),
                        entry("sinceSeq", JsonUtil.prop("integer", "Optional previous snapshot seq to return compact delta (changed keys only)"))
                ),
                args -> {
                    boolean compact = JsonUtil.getBool(args, "compact", false);
                    JsonObject scanArgs = args;
                    java.util.Set<String> requestedSections = new java.util.HashSet<>();
                    if (args != null && args.has("sections") && args.get("sections").isJsonArray()) {
                        for (JsonElement se : args.getAsJsonArray("sections")) {
                            if (se != null && se.isJsonPrimitive()) {
                                String s = se.getAsString();
                                if (s != null && !s.isBlank()) requestedSections.add(s);
                            }
                        }
                    }
                    if (compact && !requestedSections.contains("nearbyEntities") && (args == null || !args.has("maxEntities"))) {
                        scanArgs = args != null ? args.deepCopy() : new JsonObject();
                        scanArgs.addProperty("maxEntities", 0);
                    }
                    if (requestedSections.contains("inventory") && (args == null || !args.has("includeInventory"))) {
                        if (scanArgs == args) {
                            scanArgs = args != null ? args.deepCopy() : new JsonObject();
                        }
                        scanArgs.addProperty("includeInventory", true);
                    }
                    JsonObject snap = worldScanner.getCompactSnapshot(scanArgs);
                    JsonObject mcp = new JsonObject();
                    mcp.addProperty("killSwitch", safetyGuard.isKillSwitchActive());
                    mcp.addProperty("activeScripts", activeScripts.get());
                    mcp.addProperty("persistentScripts", scriptEngine.getPersistentScriptCount());
                    mcp.addProperty("packetCaptureEnabled", packetInspector.isCaptureEnabled());
                    mcp.addProperty("allowInputSimulation", config.allowInputSimulation);
                    snap.add("mcp", mcp);
                    boolean defaultHud = requestedSections.contains("hud");
                    if (JsonUtil.getBool(args, "includeHud", defaultHud) && hudScanner != null) {
                        JsonObject hud = hudScanner.getHudContext(JsonUtil.schema(Map.of()));
                        JsonObject compactHud = new JsonObject();
                        if (hud.has("latestChatSeq")) compactHud.add("latestChatSeq", hud.get("latestChatSeq"));
                        if (hud.has("bufferEpoch")) compactHud.add("bufferEpoch", hud.get("bufferEpoch"));
                        if (hud.has("scoreboard") && hud.getAsJsonObject("scoreboard").has("title")) {
                            compactHud.add("scoreboard", hud.get("scoreboard"));
                        }
                        if (hud.has("bossbars") && !hud.getAsJsonArray("bossbars").isEmpty()) {
                            compactHud.add("bossbars", hud.get("bossbars"));
                        }
                        if (hud.has("overlayAndTitles") && !hud.getAsJsonObject("overlayAndTitles").entrySet().isEmpty()) {
                            compactHud.add("overlayAndTitles", hud.get("overlayAndTitles"));
                        }
                        compactHud.add("recentChat", hudScanner.getRecentChat(5, 0L, ""));
                        snap.add("hud", compactHud);
                    }
                    boolean defaultErrs = !compact || requestedSections.contains("recentErrors");
                    if (JsonUtil.getBool(args, "includeRecentErrors", defaultErrs)) {
                        JsonObject errLogs = logAppender.query("WARN", "", "", 0L, 5, true);
                        if (errLogs.has("entries")) {
                            JsonArray entries = errLogs.getAsJsonArray("entries");
                            if (symbolResolver != null) {
                                for (JsonElement e : entries) {
                                    if (e.isJsonObject()) {
                                        JsonObject lo = e.getAsJsonObject();
                                        String logger = JsonUtil.getString(lo, "logger", "");
                                        String annotated = symbolResolver.annotateLogger(logger);
                                        if (!annotated.equals(logger)) {
                                            lo.addProperty("logger", annotated);
                                        }
                                    }
                                }
                            }
                            snap.add("recentErrors", entries);
                        }
                    }
                    long sinceSeq = getLong(args, "sinceSeq", 0L);
                    JsonObject out = worldScanner.applySnapshotDelta(snap, sinceSeq);
                    if (!requestedSections.isEmpty()) {
                        java.util.Set<String> keep = new java.util.HashSet<>(java.util.List.of("ok", "seq", "inWorld", "fps", "delta", "changed", "unchangedKeys"));
                        keep.addAll(requestedSections);
                        JsonObject filtered = new JsonObject();
                        for (Map.Entry<String, JsonElement> e : out.entrySet()) {
                            if (keep.contains(e.getKey())) {
                                filtered.add(e.getKey(), e.getValue());
                            }
                        }
                        return filtered;
                    }
                    return out;
                },
                Annotations.READ_ONLY
        ));

        JsonObject callItemSchema = JsonUtil.schema(
                mapOf(
                        entry("name", JsonUtil.prop("string", "Registered MCP tool name to invoke (cannot be 'batch_call')")),
                        entry("arguments", JsonUtil.prop("object", "Tool arguments object (optional)"))
                ),
                "name"
        );
        server.registerTool(new McpTool(
                "batch_call",
                "Execute up to 15 MCP tool calls sequentially in a single HTTP round-trip to cut latency and agent turns. Returns per-call ok/elapsedMs/data results.",
                JsonUtil.schema(
                        mapOf(
                                entry("calls", JsonUtil.arrayProp("Ordered list of {name, arguments} tool invocations (max 15)", callItemSchema)),
                                entry("stopOnError", JsonUtil.prop("boolean", "Stop executing remaining calls if a call fails (default: false)"))
                        ),
                        "calls"
                ),
                args -> {
                    long batchT0 = System.nanoTime();
                    if (!args.has("calls") || !args.get("calls").isJsonArray()) {
                        return JsonUtil.error("Missing required array parameter 'calls'.", "Pass calls: [{name: 'get_snapshot', arguments: {}}].");
                    }
                    JsonArray calls = args.getAsJsonArray("calls");
                    if (calls.isEmpty()) {
                        return JsonUtil.error("'calls' array must contain at least 1 tool invocation.");
                    }
                    if (calls.size() > 15) {
                        return JsonUtil.error("Too many calls in batch (max 15, got " + calls.size() + ").", "Split into smaller batches of <= 15 calls.");
                    }
                    boolean stopOnError = JsonUtil.getBool(args, "stopOnError", false);
                    JsonArray results = new JsonArray();
                    int succeeded = 0;
                    int failed = 0;
                    for (int i = 0; i < calls.size(); i++) {
                        JsonElement el = calls.get(i);
                        JsonObject itemRes = new JsonObject();
                        itemRes.addProperty("index", i);
                        if (!el.isJsonObject()) {
                            itemRes.addProperty("ok", false);
                            itemRes.addProperty("error", "Call entry must be an object with 'name' and optional 'arguments'.");
                            results.add(itemRes);
                            failed++;
                            if (stopOnError) break;
                            continue;
                        }
                        JsonObject callObj = el.getAsJsonObject();
                        String name = JsonUtil.getString(callObj, "name", "").trim();
                        itemRes.addProperty("name", name);
                        if ("batch_call".equals(name)) {
                            itemRes.addProperty("ok", false);
                            itemRes.addProperty("error", "Nested batch_call is not permitted.");
                            results.add(itemRes);
                            failed++;
                            if (stopOnError) break;
                            continue;
                        }
                        McpTool target = server.getTool(name);
                        if (target == null) {
                            var suggestions = server.suggestToolNames(name, 3);
                            String hint = suggestions.isEmpty() ? "" : " Did you mean: " + String.join(", ", suggestions) + "?";
                            itemRes.addProperty("ok", false);
                            itemRes.addProperty("error", "Unknown tool: '" + name + "'." + hint);
                            results.add(itemRes);
                            failed++;
                            if (stopOnError) break;
                            continue;
                        }
                        JsonObject callArgs = callObj.has("arguments") && callObj.get("arguments").isJsonObject()
                                ? callObj.getAsJsonObject("arguments")
                                : new JsonObject();
                        long t0 = System.nanoTime();
                        try {
                            SafetyGuard.InvocationContext parentCtx = SafetyGuard.getCurrentContext();
                            SafetyGuard.InvocationContext innerCtx = new SafetyGuard.InvocationContext(
                                    parentCtx.sessionId(), parentCtx.leaseToken(), true
                            );
                            JsonElement data = server.invokeTool(name, callArgs, innerCtx);
                            boolean isErr = McpHttpServer.isToolErrorPayload(data);
                            boolean fatalLeaseLoss = false;
                            if (isErr && data.isJsonObject()) {
                                JsonObject errData = data.getAsJsonObject();
                                McpHttpServer.attachAutoHint(name, errData);
                                String errCode = JsonUtil.getString(errData, "errorCode", "");
                                fatalLeaseLoss = JsonUtil.getBool(errData, "fatalLeaseLoss", false)
                                        || "LEASE_EXPIRED".equals(errCode)
                                        || "LEASE_REVOKED".equals(errCode)
                                        || "KILL_SWITCH_ACTIVE".equals(errCode);
                            }
                            itemRes.addProperty("ok", !isErr);
                            itemRes.addProperty("elapsedMs", JsonUtil.round3((System.nanoTime() - t0) / 1_000_000.0));
                            itemRes.add("data", data);
                            if (isErr) {
                                failed++;
                                results.add(itemRes);
                                if (stopOnError || fatalLeaseLoss) break;
                            } else {
                                succeeded++;
                                results.add(itemRes);
                            }
                        } catch (Throwable t) {
                            JsonObject errObj = JsonUtil.error(t.getClass().getSimpleName() + ": " + t.getMessage());
                            McpHttpServer.attachAutoHint(name, errObj);
                            itemRes.addProperty("ok", false);
                            itemRes.addProperty("elapsedMs", JsonUtil.round3((System.nanoTime() - t0) / 1_000_000.0));
                            itemRes.add("data", errObj);
                            failed++;
                            results.add(itemRes);
                            if (stopOnError) break;
                        }
                    }
                    JsonObject out = new JsonObject();
                    out.addProperty("ok", failed == 0);
                    out.addProperty("count", results.size());
                    out.addProperty("succeeded", succeeded);
                    out.addProperty("failed", failed);
                    out.addProperty("elapsedMs", JsonUtil.round3((System.nanoTime() - batchT0) / 1_000_000.0));
                    out.add("results", results);
                    return out;
                },
                Annotations.SCRIPT_ACTION,
                args -> SafetyGuard.AccessLevel.READ_ONLY
        ));

        // 1. Status & Control
        server.registerTool(new McpTool(
                "get_status",
                "Get Minecraft Universal MCP server status, version, kill-switch state, active input/movement simulations, and feature flags.",
                JsonUtil.schema(Map.of()),
                args -> {
                    JsonObject res = new JsonObject();
                    res.addProperty("ok", true);
                    res.addProperty("version", McpHttpServer.resolveServerVersion());
                    res.addProperty("minecraftVersion", SharedConstants.getCurrentVersion().name());
                    res.addProperty("endpoint", server.getEndpointUrl());
                    res.addProperty("toolCount", server.getToolCount());
                    res.addProperty("killSwitch", safetyGuard.isKillSwitchActive());
                    res.addProperty("totalRequests", safetyGuard.getTotalRequests());
                    res.addProperty("activeScripts", activeScripts.get());
                    res.addProperty("persistentScripts", scriptEngine.getPersistentScriptCount());
                    res.addProperty("packetCaptureEnabled", packetInspector.isCaptureEnabled());
                    res.addProperty("packetFieldCaptureEnabled", packetInspector.isCaptureFieldsEnabled());

                    JsonObject flags = new JsonObject();
                    flags.addProperty("allowInputSimulation", config.allowInputSimulation);
                    flags.addProperty("allowScripts", config.allowScripts);
                    flags.addProperty("allowReflection", config.allowReflection);
                    flags.addProperty("showHudStatus", config.showHudStatus);
                    flags.addProperty("requireAuth", config.requireAuth);
                    res.add("config", flags);
                    res.add("symbolResolver", symbolResolver.getStats());

                    res.add("actionState", actionSimulator.getActiveState());
                    res.add("lease", safetyGuard.getLeaseStatusJson());
                    return res;
                }
        ));

        server.registerTool(new McpTool(
                "safety_control",
                "Control MCP kill switch, safety permissions, and exclusive test session leases (actions: status, stop, resume, set_flags, acquire_lease, renew_lease, release_lease).",
                schema(
                        entry("action", JsonUtil.enumProp("Action to perform", "status", "stop", "resume", "set_flags", "acquire_lease", "renew_lease", "release_lease")),
                        entry("allowInputSimulation", JsonUtil.prop("boolean", "Optional: enable/disable input simulation when action=set_flags")),
                        entry("allowScripts", JsonUtil.prop("boolean", "Optional: enable/disable JS script engine when action=set_flags")),
                        entry("allowReflection", JsonUtil.prop("boolean", "Optional: enable/disable reflection inspector when action=set_flags")),
                        entry("showHudStatus", JsonUtil.prop("boolean", "Optional: show/hide HUD status badge when action=set_flags")),
                        entry("ttlMs", JsonUtil.prop("integer", "Optional lease TTL in ms (3000-30000, default: 15000) for acquire_lease/renew_lease")),
                        entry("leaseToken", JsonUtil.prop("string", "Lease token for renew_lease/release_lease (or pass X-Mcmcp-Lease-Token header)"))
                ),
                args -> {
                    String action = JsonUtil.getString(args, "action", "status").toLowerCase().trim();
                    SafetyGuard.InvocationContext ctx = SafetyGuard.getCurrentContext();
                    String token = JsonUtil.getString(args, "leaseToken", "");
                    if (token.isBlank() && ctx.leaseToken() != null) token = ctx.leaseToken();
                    switch (action) {
                        case "stop", "kill", "emergency_stop" -> {
                            safetyGuard.emergencyStopAll();
                            return JsonUtil.ok("Emergency kill switch activated; all simulated inputs and tasks halted.");
                        }
                        case "resume", "reset" -> {
                            safetyGuard.resume();
                            return JsonUtil.ok("Kill switch cleared; MCP actions resumed.");
                        }
                        case "acquire_lease" -> {
                            if (!server.hasSession(ctx.sessionId())) {
                                return JsonUtil.errorWithCode(
                                        "SESSION_REQUIRED",
                                        "acquire_lease requires an active initialized Mcp-Session-Id.",
                                        "Call initialize first and pass the returned Mcp-Session-Id header."
                                );
                            }
                            return safetyGuard.acquireLease(ctx.sessionId(), getLong(args, "ttlMs", SafetyGuard.DEFAULT_LEASE_TTL_MS));
                        }
                        case "renew_lease" -> {
                            Long ttlOverride = args.has("ttlMs") && !args.get("ttlMs").isJsonNull()
                                    ? getLong(args, "ttlMs", SafetyGuard.DEFAULT_LEASE_TTL_MS)
                                    : null;
                            return safetyGuard.renewLease(ctx.sessionId(), token, ttlOverride);
                        }
                        case "release_lease" -> {
                            return safetyGuard.releaseLease(ctx.sessionId(), token);
                        }
                        case "set_flags" -> {
                            if (args.has("allowInputSimulation")) config.allowInputSimulation = JsonUtil.getBool(args, "allowInputSimulation", config.allowInputSimulation);
                            if (args.has("allowScripts")) config.allowScripts = JsonUtil.getBool(args, "allowScripts", config.allowScripts);
                            if (args.has("allowReflection")) config.allowReflection = JsonUtil.getBool(args, "allowReflection", config.allowReflection);
                            if (args.has("showHudStatus")) config.showHudStatus = JsonUtil.getBool(args, "showHudStatus", config.showHudStatus);
                            config.save();
                            JsonObject out = JsonUtil.ok("Safety flags updated.");
                            out.addProperty("allowInputSimulation", config.allowInputSimulation);
                            out.addProperty("allowScripts", config.allowScripts);
                            out.addProperty("allowReflection", config.allowReflection);
                            out.addProperty("showHudStatus", config.showHudStatus);
                            return out;
                        }
                        case "status" -> {
                            JsonObject out = new JsonObject();
                            out.addProperty("ok", true);
                            out.addProperty("killSwitch", safetyGuard.isKillSwitchActive());
                            out.addProperty("allowInputSimulation", config.allowInputSimulation);
                            out.addProperty("allowScripts", config.allowScripts);
                            out.addProperty("allowReflection", config.allowReflection);
                            out.addProperty("showHudStatus", config.showHudStatus);
                            out.add("lease", safetyGuard.getLeaseStatusJson());
                            return out;
                        }
                        default -> {
                            return JsonUtil.errorWithCode("INVALID_ARGUMENT", "Unknown safety_control action: '" + action + "'.");
                        }
                    }
                },
                Annotations.LOCAL_STATE,
                args -> switch (JsonUtil.getString(args, "action", "status").toLowerCase().trim()) {
                    case "status" -> SafetyGuard.AccessLevel.READ_ONLY;
                    case "stop", "kill", "emergency_stop" -> SafetyGuard.AccessLevel.EMERGENCY_STOP;
                    case "resume", "reset" -> SafetyGuard.AccessLevel.SAFETY_RESUME;
                    case "acquire_lease", "renew_lease", "release_lease" -> SafetyGuard.AccessLevel.LEASE_CONTROL;
                    default -> SafetyGuard.AccessLevel.MUTATING;
                }
        ));

        // 2. World, Entity & GUI Scanning
        server.registerTool(new McpTool(
                "get_player_state",
                "Inspect full local player state: coordinates, rotation, velocity, health, hunger, status effects, hotbar, inventory, armor, and held items (raw item components omitted by default for compact token output).",
                schema(
                        entry("includeInventory", JsonUtil.prop("boolean", "Include full 36-slot inventory & armor (default: true)")),
                        entry("includeRawComponents", JsonUtil.prop("boolean", "Include verbose raw DataComponent strings per item (default: false)"))
                ),
                worldScanner::getPlayerState,
                Annotations.READ_ONLY
        ));

        server.registerTool(new McpTool(
                "get_world_info",
                "Inspect current dimension, day/game time, weather, difficulty, server address, loaded chunks, entity count, and optional online player list (omitted by default to keep payload compact).",
                schema(
                        entry("includePlayers", JsonUtil.prop("boolean", "Include onlinePlayers array (default: false; onlinePlayerCount is always returned)")),
                        entry("maxPlayers", JsonUtil.prop("integer", "Max players to include when includePlayers=true (0-250, default: 20)"))
                ),
                worldScanner::getWorldInfo,
                Annotations.READ_ONLY
        ));

        server.registerTool(new McpTool(
                "scan_entities",
                "Scan entities around the player or a given coordinate, with optional type/name filter, bounding box, velocity, and health.",
                schema(
                        entry("radius", JsonUtil.prop("number", "Search radius in blocks (1-128, default: 32)")),
                        entry("type", JsonUtil.prop("string", "Substring filter on entity registry ID (e.g. 'zombie', 'item', 'villager')")),
                        entry("name", JsonUtil.prop("string", "Substring filter on entity custom/display name")),
                        entry("maxResults", JsonUtil.prop("integer", "Maximum returned entities sorted by distance (default: 50, max: 250)")),
                        entry("includePlayer", JsonUtil.prop("boolean", "Include local player in results (default: false)")),
                        entry("x", JsonUtil.prop("number", "Optional center X coordinate")),
                        entry("y", JsonUtil.prop("number", "Optional center Y coordinate")),
                        entry("z", JsonUtil.prop("number", "Optional center Z coordinate"))
                ),
                worldScanner::scanEntities
        ));

        server.registerTool(new McpTool(
                "scan_blocks",
                "Scan blocks in a cubic radius around the player or custom x/y/z coordinate. Supports block ID substring filter and BlockEntity-only mode.",
                schema(
                        entry("radius", JsonUtil.prop("integer", "Search radius in blocks (1-48, default: 12)")),
                        entry("block", JsonUtil.prop("string", "Substring filter on block registry ID (e.g. 'chest', 'diamond_ore', 'spawner')")),
                        entry("onlyBlockEntities", JsonUtil.prop("boolean", "Return only blocks that have a BlockEntity (default: false)")),
                        entry("includeAir", JsonUtil.prop("boolean", "Include air blocks (default: false)")),
                        entry("maxResults", JsonUtil.prop("integer", "Maximum returned blocks (default: 150, max: 1000)")),
                        entry("x", JsonUtil.prop("integer", "Optional center block X")),
                        entry("y", JsonUtil.prop("integer", "Optional center block Y")),
                        entry("z", JsonUtil.prop("integer", "Optional center block Z"))
                ),
                worldScanner::scanBlocks
        ));

        server.registerTool(new McpTool(
                "get_block_at",
                "Inspect exact block state, block properties, light levels, and BlockEntity NBT data at (x, y, z).",
                schema(
                        entry("x", JsonUtil.prop("integer", "Block X coordinate")),
                        entry("y", JsonUtil.prop("integer", "Block Y coordinate")),
                        entry("z", JsonUtil.prop("integer", "Block Z coordinate"))
                ),
                worldScanner::getBlockAt
        ));

        server.registerTool(new McpTool(
                "raycast",
                "Raycast from the player's eye position (or crosshair) up to maxDistance to inspect the targeted block and/or entity.",
                schema(
                        entry("maxDistance", JsonUtil.prop("number", "Maximum raycast reach in blocks (default: 32, max: 128)")),
                        entry("includeFluids", JsonUtil.prop("boolean", "Whether to hit fluid blocks (default: false)"))
                ),
                worldScanner::raycast
        ));

        server.registerTool(new McpTool(
                "get_chunk_summary",
                "Get loaded chunk statistics, entity counts per chunk, and block entity summary around the player.",
                schema(
                        entry("chunkRadius", JsonUtil.prop("integer", "Radius in chunks around player (1-8, default: 3)"))
                ),
                worldScanner::getChunkSummary
        ));

        server.registerTool(new McpTool(
                "inspect_gui",
                "Inspect the currently open Minecraft Screen, its widgets/buttons/EditBoxes, and container menu slots & carried item.",
                schema(
                        entry("includeEmptySlots", JsonUtil.prop("boolean", "Include empty container slots (default: false)"))
                ),
                guiInspector::inspectGui
        ));

        // 3. Universal Debugging (Profiler, Logs, Packets, Events, Reflection, Visual Overlay)
        server.registerTool(new McpTool(
                "get_metrics",
                "Inspect real-time client performance metrics: FPS, frame-time percentiles (avg/p50/p95/p99), JVM heap/GC stats, loaded chunks, and top entity types.",
                JsonUtil.schema(Map.of()),
                profiler::getMetrics
        ));

        server.registerTool(new McpTool(
                "query_logs",
                "Query live captured Log4j2 client logs (symbolized loggers, level/logger/regex/sinceId/errorsOnly filtering) OR read newest crash reports (source='crash_reports').",
                schema(
                        entry("source", JsonUtil.enumProp("Log source (default: live)", "live", "crash_reports")),
                        entry("minLevel", JsonUtil.enumProp("Minimum log level (default: INFO)", "TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL")),
                        entry("logger", JsonUtil.prop("string", "Substring filter on logger name (Intermediary or Mojang)")),
                        entry("regex", JsonUtil.prop("string", "Regex filter on log message/stacktrace")),
                        entry("sinceId", JsonUtil.prop("integer", "Return only entries with id > sinceId (default: 0)")),
                        entry("expectedEpoch", JsonUtil.prop("integer", "Optional bufferEpoch from previous watermark to detect explicit buffer clear")),
                        entry("limit", JsonUtil.prop("integer", "Maximum entries/reports returned (default: 100 live, 3 crash_reports)")),
                        entry("maxChars", JsonUtil.prop("integer", "Max chars per crash report (default: 4000, max: 16000)")),
                        entry("errorsOnly", JsonUtil.prop("boolean", "Only return WARN/ERROR/FATAL or entries with throwables (default: false)")),
                        entry("clear", JsonUtil.prop("boolean", "Clear live log buffer instead of querying (default: false)"))
                ),
                args -> {
                    String source = JsonUtil.getString(args, "source", "live").trim();
                    if ("crash_reports".equalsIgnoreCase(source)) {
                        return logAppender.readCrashReports(
                                JsonUtil.getInt(args, "limit", 3),
                                JsonUtil.getInt(args, "maxChars", 4000)
                        );
                    }
                    if (!"live".equalsIgnoreCase(source)) {
                        return JsonUtil.error(
                                "Invalid log source '" + source + "'. Valid values: live, crash_reports.",
                                "Use source='live' for captured Log4j2 logs or source='crash_reports' for crash report files."
                        );
                    }
                    if (JsonUtil.getBool(args, "clear", false)) {
                        logAppender.clear();
                        return JsonUtil.ok("Log capture buffer cleared.");
                    }
                    String minLevel = JsonUtil.getString(args, "minLevel", "INFO").trim().toUpperCase(java.util.Locale.ROOT);
                    if (!java.util.Set.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL").contains(minLevel)) {
                        return JsonUtil.error(
                                "Invalid minLevel '" + minLevel + "'. Valid values: TRACE, DEBUG, INFO, WARN, ERROR, FATAL."
                        );
                    }
                    return logAppender.query(
                            minLevel,
                            JsonUtil.getString(args, "logger", ""),
                            JsonUtil.getString(args, "regex", ""),
                            getLong(args, "sinceId", -1L),
                            JsonUtil.getInt(args, "limit", 100),
                            JsonUtil.getBool(args, "errorsOnly", false),
                            getNullableLong(args, "expectedEpoch")
                    );
                },
                Annotations.READ_ONLY,
                args -> JsonUtil.getBool(args, "clear", false) ? SafetyGuard.AccessLevel.MUTATING : SafetyGuard.AccessLevel.READ_ONLY
        ));

        server.registerTool(new McpTool(
                "diagnose_crash",
                "Intelligent Crash & Bug Diagnosis: parses crash reports, live log exceptions, fingerprinted error groups, or raw stacktraces; deobfuscates Intermediary frames, detects Mixin blame/conflicts, ranks suspected mods, classifies root cause, and attaches recent freeze incidents.",
                schema(
                        entry("source", JsonUtil.enumProp("Diagnosis target (default: auto = latest live exception if present, else newest crash report)", "auto", "crash_report", "live_errors", "stacktrace")),
                        entry("fileName", JsonUtil.prop("string", "Optional crash report filename or substring when source='crash_report'")),
                        entry("fingerprint", JsonUtil.prop("string", "Optional error group fingerprint from query_error_groups to diagnose deeply")),
                        entry("stacktrace", JsonUtil.prop("string", "Raw stacktrace or crash text to analyze when source='stacktrace'")),
                        entry("inspectAppliedMixins", JsonUtil.prop("boolean", "Cross-check live applied mixins on top Minecraft stack classes (default: true)")),
                        entry("includeRawExcerpt", JsonUtil.prop("boolean", "Include truncated raw crash report excerpt (default: false)")),
                        entry("includeRecentFreezes", JsonUtil.prop("boolean", "Attach recent FreezeWatchdog incidents if any (default: true)"))
                ),
                args -> {
                    String source = JsonUtil.getString(args, "source", "auto").trim().toLowerCase(java.util.Locale.ROOT);
                    if (!java.util.Set.of("auto", "crash_report", "live_errors", "stacktrace").contains(source)) {
                        return JsonUtil.error(
                                "Invalid source '" + source + "'. Valid values: auto, crash_report, live_errors, stacktrace."
                        );
                    }
                    String fileName = JsonUtil.getString(args, "fileName", "");
                    String fingerprint = JsonUtil.getString(args, "fingerprint", "");
                    String rawStack = JsonUtil.getString(args, "stacktrace", "");
                    boolean inspectMixins = JsonUtil.getBool(args, "inspectAppliedMixins", true);
                    boolean includeRaw = JsonUtil.getBool(args, "includeRawExcerpt", false);
                    boolean includeFreezes = JsonUtil.getBool(args, "includeRecentFreezes", true);

                    JsonObject result;
                    if (!fingerprint.isBlank() && errorFingerprinter != null) {
                        JsonObject grp = errorFingerprinter.getGroupByFingerprint(fingerprint);
                        if (grp == null) {
                            return JsonUtil.error("Error group fingerprint not found: " + fingerprint);
                        }
                        String sampleThrow = JsonUtil.getString(grp, "sampleThrowable", "");
                        String sampleMsg = JsonUtil.getString(grp, "sampleMessage", "");
                        result = crashAnalyzer.analyzeStacktrace(!sampleThrow.isBlank() ? sampleThrow : sampleMsg, sampleMsg, inspectMixins);
                        result.addProperty("sourceType", "error_group");
                        result.addProperty("fingerprint", fingerprint);
                        result.add("errorGroup", grp);
                    } else if ("stacktrace".equals(source) || (!rawStack.isBlank() && "auto".equals(source))) {
                        if (rawStack.isBlank()) {
                            return JsonUtil.error("Parameter 'stacktrace' is required when source='stacktrace'.");
                        }
                        result = crashAnalyzer.analyzeStacktrace(rawStack, null, inspectMixins);
                    } else if ("crash_report".equals(source)) {
                        result = crashAnalyzer.analyzeLatestCrashReport(null, fileName, includeRaw, inspectMixins);
                    } else if ("live_errors".equals(source)) {
                        result = diagnoseLiveErrors(logAppender, crashAnalyzer, inspectMixins);
                    } else {
                        JsonObject live = diagnoseLiveErrors(logAppender, crashAnalyzer, inspectMixins);
                        if (live.has("found") && live.get("found").getAsBoolean()) {
                            result = live;
                        } else {
                            JsonObject cr = crashAnalyzer.analyzeLatestCrashReport(null, fileName, includeRaw, inspectMixins);
                            if (cr.has("found") && cr.get("found").getAsBoolean()) {
                                result = cr;
                            } else {
                                result = live;
                                result.addProperty("crashReportsChecked", true);
                            }
                        }
                    }

                    if (includeFreezes && freezeWatchdog != null) {
                        JsonArray freezes = freezeWatchdog.getRecentFreezes(3);
                        if (!freezes.isEmpty()) {
                            result.add("recentFreezes", freezes);
                        }
                        result.add("freezeWatchdog", freezeWatchdog.getStatus());
                    }
                    return result;
                },
                Annotations.READ_ONLY,
                args -> SafetyGuard.AccessLevel.READ_ONLY
        ));

        server.registerTool(new McpTool(
                "query_error_groups",
                "Query deduplicated WARN/ERROR/FATAL error fingerprints captured from live logs, with occurrence counts, suspected mods, failure category, and correlated pre-error events/packets/screen context.",
                schema(
                        entry("minLevel", JsonUtil.enumProp("Minimum severity level (default: WARN)", "WARN", "ERROR", "FATAL")),
                        entry("minCount", JsonUtil.prop("integer", "Minimum occurrences required to include group (default: 1)")),
                        entry("search", JsonUtil.prop("string", "Optional substring filter across fingerprint, logger, exception, message, or suspected mod")),
                        entry("sortBy", JsonUtil.enumProp("Sort order (default: lastSeen)", "lastSeen", "count")),
                        entry("limit", JsonUtil.prop("integer", "Maximum error groups to return (1-100, default: 25)")),
                        entry("includeContext", JsonUtil.prop("boolean", "Include correlated pre-error events/packets/screen snapshot (default: true)")),
                        entry("includeThrowable", JsonUtil.prop("boolean", "Include sample stacktrace text per group (default: false)")),
                        entry("fingerprint", JsonUtil.prop("string", "Fetch a single error group in full detail (including stacktrace & context)")),
                        entry("clear", JsonUtil.prop("boolean", "Clear all accumulated error groups (default: false)"))
                ),
                args -> {
                    if (JsonUtil.getBool(args, "clear", false)) {
                        errorFingerprinter.clear();
                        return JsonUtil.ok("Error fingerprint groups cleared.");
                    }
                    String fp = JsonUtil.getString(args, "fingerprint", "");
                    if (!fp.isBlank()) {
                        JsonObject grp = errorFingerprinter.getGroupByFingerprint(fp);
                        if (grp == null) {
                            return JsonUtil.error("Error group fingerprint not found: " + fp);
                        }
                        JsonObject res = new JsonObject();
                        res.addProperty("ok", true);
                        res.add("group", grp);
                        return res;
                    }
                    String minLevel = JsonUtil.getString(args, "minLevel", "WARN").trim().toUpperCase(java.util.Locale.ROOT);
                    if (!java.util.Set.of("WARN", "ERROR", "FATAL").contains(minLevel)) {
                        return JsonUtil.error("Invalid minLevel '" + minLevel + "'. Valid values: WARN, ERROR, FATAL.");
                    }
                    String sortBy = JsonUtil.getString(args, "sortBy", "lastSeen").trim();
                    if (!"lastSeen".equalsIgnoreCase(sortBy) && !"count".equalsIgnoreCase(sortBy)) {
                        return JsonUtil.error("Invalid sortBy '" + sortBy + "'. Valid values: lastSeen, count.");
                    }
                    return errorFingerprinter.query(
                            minLevel,
                            JsonUtil.getInt(args, "minCount", 1),
                            JsonUtil.getString(args, "search", ""),
                            JsonUtil.getString(args, "sortBy", "lastSeen"),
                            JsonUtil.getInt(args, "limit", 25),
                            JsonUtil.getBool(args, "includeContext", true),
                            JsonUtil.getBool(args, "includeThrowable", false)
                    );
                },
                Annotations.READ_ONLY,
                args -> JsonUtil.getBool(args, "clear", false) ? SafetyGuard.AccessLevel.MUTATING : SafetyGuard.AccessLevel.READ_ONLY
        ));

        server.registerTool(new McpTool(
                "capture_thread_dump",
                "Capture a live deobfuscated JVM thread dump with deadlock detection, lock owners, render-thread mod attribution, and automatic FreezeWatchdog hang history. Safe to call even when the Render thread is frozen.",
                schema(
                        entry("includeAllThreads", JsonUtil.prop("boolean", "Include all JVM threads up to 80 (default: false = Render + deadlocked + Minecraft/Netty/Worker threads)")),
                        entry("includeDaemon", JsonUtil.prop("boolean", "Include additional non-core threads when includeAllThreads=false (default: false)")),
                        entry("maxFrames", JsonUtil.prop("integer", "Max stack frames per thread (5-120, default: 25)")),
                        entry("clearHistory", JsonUtil.prop("boolean", "Clear recorded FreezeWatchdog hang incidents instead of dumping (default: false)"))
                ),
                args -> {
                    if (JsonUtil.getBool(args, "clearHistory", false)) {
                        freezeWatchdog.clearHistory();
                        return JsonUtil.ok("FreezeWatchdog history cleared.");
                    }
                    return freezeWatchdog.captureThreadDump(
                            JsonUtil.getBool(args, "includeAllThreads", false),
                            JsonUtil.getBool(args, "includeDaemon", false),
                            JsonUtil.getInt(args, "maxFrames", 25)
                    );
                },
                Annotations.READ_ONLY,
                args -> JsonUtil.getBool(args, "clearHistory", false) ? SafetyGuard.AccessLevel.MUTATING : SafetyGuard.AccessLevel.READ_ONLY
        ));

        server.registerTool(new McpTool(
                "query_packets",
                "Inspect live intercepted C2S/S2C Minecraft network packets, view packet rate stats, toggle capture, or clear the ring buffer.",
                schema(
                        entry("action", JsonUtil.enumProp("Packet inspector action (default: query)", "query", "stats", "enable", "disable", "clear", "set_fields")),
                        entry("direction", JsonUtil.enumProp("Filter direction (default: ALL)", "ALL", "C2S", "S2C")),
                        entry("name", JsonUtil.prop("string", "Substring filter on packet class/protocol name")),
                        entry("regex", JsonUtil.prop("string", "Regex filter on packet name or serialized fields")),
                        entry("sinceId", JsonUtil.prop("integer", "Return only packets with id > sinceId")),
                        entry("expectedEpoch", JsonUtil.prop("integer", "Optional bufferEpoch from previous watermark to detect explicit buffer clear")),
                        entry("limit", JsonUtil.prop("integer", "Max packets to return (default: 80, max: 500)")),
                        entry("includeFields", JsonUtil.prop("boolean", "Include reflected packet fields in output (default: true)")),
                        entry("compact", JsonUtil.prop("boolean", "Compact mode: return only {id, direction, packetId} per packet to save tokens (default: false)")),
                        entry("captureFields", JsonUtil.prop("boolean", "When action=set_fields, enable/disable field reflection during capture")),
                        entry("topN", JsonUtil.prop("integer", "When action=stats, top N packet types to return (default: 25)"))
                ),
                args -> {
                    String action = JsonUtil.getString(args, "action", "query").toLowerCase();
                    return switch (action) {
                        case "stats" -> packetInspector.getStats(JsonUtil.getInt(args, "topN", 25));
                        case "enable" -> {
                            packetInspector.setCaptureEnabled(true);
                            yield JsonUtil.ok("Packet capture enabled.");
                        }
                        case "disable" -> {
                            packetInspector.setCaptureEnabled(false);
                            yield JsonUtil.ok("Packet capture disabled.");
                        }
                        case "clear" -> {
                            packetInspector.clear();
                            yield JsonUtil.ok("Packet capture buffer cleared.");
                        }
                        case "set_fields" -> {
                            boolean enable = JsonUtil.getBool(args, "captureFields", true);
                            packetInspector.setCaptureFields(enable);
                            yield JsonUtil.ok("Packet field capture set to " + enable);
                        }
                        default -> packetInspector.query(
                                JsonUtil.getString(args, "direction", "ALL"),
                                JsonUtil.getString(args, "name", ""),
                                JsonUtil.getString(args, "regex", ""),
                                getLong(args, "sinceId", -1L),
                                JsonUtil.getInt(args, "limit", 80),
                                JsonUtil.getBool(args, "includeFields", true),
                                getNullableLong(args, "expectedEpoch"),
                                JsonUtil.getBool(args, "compact", false)
                        );
                    };
                },
                Annotations.READ_ONLY,
                args -> {
                    String a = JsonUtil.getString(args, "action", "query").toLowerCase().trim();
                    return ("query".equals(a) || "stats".equals(a)) ? SafetyGuard.AccessLevel.READ_ONLY : SafetyGuard.AccessLevel.MUTATING;
                }
        ));

        server.registerTool(new McpTool(
                "query_events",
                "Query live captured client events (chat/system messages, screen changes, dimension changes, entity load/unload, server join/disconnect).",
                schema(
                        entry("type", JsonUtil.prop("string", "Substring filter on event type (e.g. 'chat', 'screen', 'entity', 'connection')")),
                        entry("regex", JsonUtil.prop("string", "Regex filter on event JSON payload")),
                        entry("sinceId", JsonUtil.prop("integer", "Return only events with id > sinceId")),
                        entry("expectedEpoch", JsonUtil.prop("integer", "Optional bufferEpoch from previous watermark to detect explicit buffer clear")),
                        entry("limit", JsonUtil.prop("integer", "Maximum events returned (default: 80, max: 500)")),
                        entry("clear", JsonUtil.prop("boolean", "Clear event buffer instead of querying (default: false)"))
                ),
                args -> {
                    if (JsonUtil.getBool(args, "clear", false)) {
                        eventMonitor.clear();
                        return JsonUtil.ok("Event buffer cleared.");
                    }
                    return eventMonitor.query(
                            JsonUtil.getString(args, "type", ""),
                            JsonUtil.getString(args, "regex", ""),
                            getLong(args, "sinceId", -1L),
                            JsonUtil.getInt(args, "limit", 80),
                            getNullableLong(args, "expectedEpoch")
                    );
                },
                Annotations.READ_ONLY,
                args -> JsonUtil.getBool(args, "clear", false) ? SafetyGuard.AccessLevel.MUTATING : SafetyGuard.AccessLevel.READ_ONLY
        ));

        server.registerTool(new McpTool(
                "list_mods",
                "List all loaded Fabric mods with ID, name, version, description, and authors.",
                schema(
                        entry("filter", JsonUtil.prop("string", "Optional substring filter on mod id or name"))
                ),
                args -> reflection.listMods(JsonUtil.getString(args, "filter", ""))
        ));

        server.registerTool(new McpTool(
                "inspect_object",
                "Universal reflection object-graph inspector: navigate any live field/collection/map from roots like 'minecraft', 'player', 'level', 'screen', 'options', 'gameMode', 'connection', or 'class:<fqcn>'.",
                schema(
                        entry("path", JsonUtil.prop("string", "Object path expression, e.g. 'minecraft.options', 'player.inventory', 'screen', 'class:net.minecraft.client.Minecraft.instance'")),
                        entry("depth", JsonUtil.prop("integer", "Max traversal depth (1-4, default: 2)")),
                        entry("maxCollectionItems", JsonUtil.prop("integer", "Max items per list/map/array (default: 20, max: 100)")),
                        entry("includeStatic", JsonUtil.prop("boolean", "Include static fields (default: false)")),
                        entry("includeMethods", JsonUtil.prop("boolean", "Include declared method signatures (default: false)"))
                ),
                args -> reflection.inspectObject(
                        JsonUtil.getString(args, "path", "minecraft"),
                        JsonUtil.getInt(args, "depth", 2),
                        JsonUtil.getInt(args, "maxCollectionItems", 20),
                        JsonUtil.getBool(args, "includeStatic", false),
                        JsonUtil.getBool(args, "includeMethods", false)
                )
        ));

        server.registerTool(new McpTool(
                "inspect_class",
                "Inspect any loaded Minecraft or mod JVM class: superclass, interfaces, fields (with optional static values), and methods. Accepts short aliases (Minecraft, Gui, GameRenderer, LevelRenderer, ClientLevel, LocalPlayer, Connection, Screen, Entity, Player) plus Mojang/Yarn/Intermediary names.",
                JsonUtil.schema(
                        mapOf(
                                entry("className", JsonUtil.prop("string", "Short alias (e.g. 'Minecraft', 'Gui', 'LevelRenderer'), Mojang/Yarn FQCN, or Intermediary class name (e.g. 'net.minecraft.class_310')")),
                                entry("includeStaticValues", JsonUtil.prop("boolean", "Read current static field values (default: true)")),
                                entry("includeMethods", JsonUtil.prop("boolean", "Include method signatures (default: true)"))
                        ),
                        "className"
                ),
                args -> reflection.inspectClass(
                        JsonUtil.getString(args, "className", ""),
                        JsonUtil.getBool(args, "includeStaticValues", true),
                        JsonUtil.getBool(args, "includeMethods", true)
                )
        ));

        server.registerTool(new McpTool(
                "inspect_mixins",
                "Inspect all SpongePowered Mixins applied to a target Minecraft or mod class: configured mixin classes, owning mod IDs, priorities, and @MixinMerged members. Accepts short aliases (Minecraft, Gui, GameRenderer, LevelRenderer, ClientLevel, LocalPlayer, Connection, Screen) plus Mojang/Yarn/Intermediary names.",
                JsonUtil.schema(
                        mapOf(
                                entry("className", JsonUtil.prop("string", "Short alias (e.g. 'Gui', 'Minecraft'), Mojang/Yarn FQCN, or Intermediary class name (dot or slash format)")),
                                entry("includeMergedMembers", JsonUtil.prop("boolean", "Also scan @MixinMerged methods/fields on the loaded class (default: true)"))
                        ),
                        "className"
                ),
                args -> reflection.inspectMixins(
                        JsonUtil.getString(args, "className", ""),
                        JsonUtil.getBool(args, "includeMergedMembers", true)
                )
        ));

        server.registerTool(new McpTool(
                "set_overlay",
                "Draw live 3D debug gizmos in the Minecraft world (box, line, arrow, point, text3d) or 2D HUD text lines with custom hex color and TTL.",
                schema(
                        entry("id", JsonUtil.prop("string", "Unique overlay ID (replaces existing overlay with same ID)")),
                        entry("kind", JsonUtil.enumProp("Overlay kind (default: box)", "box", "line", "arrow", "point", "text3d", "hud")),
                        entry("x", JsonUtil.prop("number", "Start/center X coordinate")),
                        entry("y", JsonUtil.prop("number", "Start/center Y coordinate")),
                        entry("z", JsonUtil.prop("number", "Start/center Z coordinate")),
                        entry("x2", JsonUtil.prop("number", "End/max X coordinate (for box/line/arrow)")),
                        entry("y2", JsonUtil.prop("number", "End/max Y coordinate (for box/line/arrow)")),
                        entry("z2", JsonUtil.prop("number", "End/max Z coordinate (for box/line/arrow)")),
                        entry("text", JsonUtil.prop("string", "Label text (for text3d or hud)")),
                        entry("color", JsonUtil.prop("string", "Hex color string like '#00FFAA' or '#CC00FFAA'")),
                        entry("fillColor", JsonUtil.prop("string", "Optional fill hex color for box")),
                        entry("width", JsonUtil.prop("number", "Line/point width (default: 2.0)")),
                        entry("alwaysOnTop", JsonUtil.prop("boolean", "Render through walls (default: true)")),
                        entry("ttlMs", JsonUtil.prop("integer", "Time-to-live in milliseconds (0 = until cleared, default: 10000)"))
                ),
                overlay::setOverlay,
                Annotations.LOCAL_STATE
        ));

        server.registerTool(new McpTool(
                "clear_overlay",
                "List or clear 3D world debug overlays and HUD lines.",
                schema(
                        entry("action", JsonUtil.enumProp("Action (default: clear)", "clear", "clear_all", "list")),
                        entry("id", JsonUtil.prop("string", "Overlay ID to remove when action=clear (omit to clear all)"))
                ),
                args -> {
                    String action = JsonUtil.getString(args, "action", "clear").trim().toLowerCase(java.util.Locale.ROOT);
                    if ("list".equals(action)) {
                        return overlay.listOverlays();
                    }
                    if (!"clear".equals(action) && !"clear_all".equals(action)) {
                        return JsonUtil.error("Invalid action '" + action + "'. Valid values: clear, clear_all, list.");
                    }
                    if ("clear_all".equals(action) || !args.has("id") || JsonUtil.getString(args, "id", "").isBlank()) {
                        overlay.clearAll();
                        return JsonUtil.ok("Cleared all visual overlays and HUD lines.");
                    }
                    return overlay.clearOverlay(args);
                },
                Annotations.LOCAL_STATE,
                args -> "list".equalsIgnoreCase(JsonUtil.getString(args, "action", "clear").trim())
                        ? SafetyGuard.AccessLevel.READ_ONLY
                        : SafetyGuard.AccessLevel.MUTATING
        ));

        // 4. Client Action Simulation
        server.registerTool(new McpTool(
                "look_at",
                "Rotate the local player camera by explicit yaw/pitch, by looking at world coordinates (x,y,z), or by tracking an entityId.",
                schema(
                        entry("yaw", JsonUtil.prop("number", "Direct yaw in degrees")),
                        entry("pitch", JsonUtil.prop("number", "Direct pitch in degrees (-90 to 90)")),
                        entry("x", JsonUtil.prop("number", "Target world X coordinate to look at")),
                        entry("y", JsonUtil.prop("number", "Target world Y coordinate to look at")),
                        entry("z", JsonUtil.prop("number", "Target world Z coordinate to look at")),
                        entry("entityId", JsonUtil.prop("integer", "Target entity ID to aim at"))
                ),
                args -> actionSimulator.lookAt(
                        getNullableDouble(args, "yaw"),
                        getNullableDouble(args, "pitch"),
                        getNullableDouble(args, "x"),
                        getNullableDouble(args, "y"),
                        getNullableDouble(args, "z"),
                        getNullableInt(args, "entityId")
                ),
                Annotations.WORLD_ACTION
        ));

        server.registerTool(new McpTool(
                "control_key",
                "Simulate Minecraft keybinds safely via KeyMapping hooks: press, hold (timed or indefinite), release, or release_all.",
                schema(
                        entry("action", JsonUtil.enumProp("Key simulation action (default: press)", "press", "hold", "release", "release_all")),
                        entry("key", JsonUtil.prop("string", "Key alias or KeyMapping name: forward | back | left | right | jump | sneak | sprint | attack | use | pick | drop | swap | inventory | chat | hotbar_1..9")),
                        entry("durationTicks", JsonUtil.prop("integer", "Ticks to hold when action=hold (-1 = hold until released, default: 20)"))
                ),
                args -> actionSimulator.controlKey(
                        JsonUtil.getString(args, "action", "press"),
                        JsonUtil.getString(args, "key", ""),
                        JsonUtil.getInt(args, "durationTicks", 20)
                ),
                Annotations.WORLD_ACTION
        ));

        server.registerTool(new McpTool(
                "move_to",
                "Walk or sprint the client player toward world coordinates (x, y, z) using smoothed tick steering, optional local A* pathfinding (pathfind=true), and auto-jump, or cancel active movement.",
                schema(
                        entry("x", JsonUtil.prop("number", "Destination X coordinate")),
                        entry("y", JsonUtil.prop("number", "Destination Y coordinate")),
                        entry("z", JsonUtil.prop("number", "Destination Z coordinate")),
                        entry("tolerance", JsonUtil.prop("number", "Arrival radius in blocks (default: 0.75)")),
                        entry("maxTicks", JsonUtil.prop("integer", "Max ticks before timeout (default: 200)")),
                        entry("sprint", JsonUtil.prop("boolean", "Sprint while moving (default: false)")),
                        entry("autoJump", JsonUtil.prop("boolean", "Automatically jump when blocked horizontally (default: true)")),
                        entry("cancel", JsonUtil.prop("boolean", "Cancel active movement goal (default: false)")),
                        entry("pathfind", JsonUtil.prop("boolean", "Compute a local 3D A* waypoint path around walls/hazards within 32 blocks (default: false)"))
                ),
                args -> actionSimulator.moveTo(
                        JsonUtil.getDouble(args, "x", 0.0),
                        JsonUtil.getDouble(args, "y", 0.0),
                        JsonUtil.getDouble(args, "z", 0.0),
                        JsonUtil.getDouble(args, "tolerance", 0.75),
                        JsonUtil.getInt(args, "maxTicks", 200),
                        JsonUtil.getBool(args, "sprint", false),
                        JsonUtil.getBool(args, "autoJump", true),
                        JsonUtil.getBool(args, "cancel", false),
                        JsonUtil.getBool(args, "pathfind", false)
                ),
                Annotations.WORLD_ACTION
        ));

        // v1.3 High-Efficiency Multiplayer & Event-Driven Tools
        server.registerTool(new McpTool(
                "get_hud_context",
                "Read structured multiplayer HUD text without screenshots: recent sanitized chat messages, scoreboard sidebar lines, active bossbars, and actionbar/title text.",
                schema(
                        entry("chatLimit", JsonUtil.prop("integer", "Max recent chat messages to return (0-120, default: 20)")),
                        entry("sinceSeq", JsonUtil.prop("integer", "Only return chat entries with seq > sinceSeq (default: 0)")),
                        entry("expectedEpoch", JsonUtil.prop("integer", "Optional bufferEpoch from previous watermark to detect explicit chat buffer clear")),
                        entry("chatFilter", JsonUtil.prop("string", "Optional case-insensitive substring filter for chat")),
                        entry("includeScoreboard", JsonUtil.prop("boolean", "Include sidebar scoreboard lines (default: true)")),
                        entry("includeBossbars", JsonUtil.prop("boolean", "Include active bossbars (default: true)")),
                        entry("includeTitles", JsonUtil.prop("boolean", "Include actionbar/title/subtitle text (default: true)"))
                ),
                args -> hudScanner.getHudContext(args),
                Annotations.READ_ONLY
        ));

        server.registerTool(new McpTool(
                "wait_for",
                "Event-driven wait (zero LLM polling): blocks on virtual thread until gui_open, gui_close, chat_match, packet_seen, move_done, or world_change occurs. Pass sinceSeq (from send_chat/get_hud_context) or sinceId (for packets) to check buffered messages first with zero race conditions.",
                JsonUtil.schema(
                        mapOf(
                                entry("event", JsonUtil.enumProp("Event to wait for", "gui_open", "gui_close", "chat_match", "packet_seen", "move_done", "world_change")),
                                entry("filter", JsonUtil.prop("string", "Optional substring/regex filter (GUI title/class, chat text, or packet ID)")),
                                entry("regex", JsonUtil.prop("boolean", "Treat filter as regex for chat_match (default: false)")),
                                entry("direction", JsonUtil.enumProp("Optional packet direction for packet_seen", "S2C", "C2S")),
                                entry("sinceSeq", JsonUtil.prop("integer", "Race-free cursor for chat_match (pass receipt.chatSeqBefore or latestChatSeq) or packet_seen (packet ID)")),
                                entry("expectedEpoch", JsonUtil.prop("integer", "Optional bufferEpoch from watermark to detect explicit buffer clear")),
                                entry("moveId", JsonUtil.prop("integer", "Optional moveId returned by move_to for race-free move_done waiting")),
                                entry("timeoutMs", JsonUtil.prop("integer", "Waiter timeout in ms (100-15000, default: 5000). Does not mutate active movement."))
                        ),
                        "event"
                ),
                args -> eventWaiter.waitFor(args),
                Annotations.READ_ONLY
        ));

        server.registerTool(new McpTool(
                "local_map",
                "Generate a compact 2D ASCII walkability map around the player's feet (P=player .=walkable ^=stepUp v=drop !=hazard #=blocked) for fast spatial awareness without screenshots.",
                schema(
                        entry("radius", JsonUtil.prop("integer", "Map radius in blocks (3-16, default: 7 for 15x15 grid)"))
                ),
                args -> worldScanner.getLocalMap(args),
                Annotations.READ_ONLY
        ));

        server.registerTool(new McpTool(
                "interact_world",
                "Perform world interactions: attack_entity, interact_entity, use_block, break_block, use_item, attack, pick_block, or select_slot.",
                schema(
                        entry("action", JsonUtil.enumProp("World interaction action", "attack", "use_item", "pick_block", "select_slot", "attack_entity", "interact_entity", "use_block", "break_block")),
                        entry("entityId", JsonUtil.prop("integer", "Target entity ID for attack_entity / interact_entity")),
                        entry("x", JsonUtil.prop("integer", "Target block X for use_block / break_block")),
                        entry("y", JsonUtil.prop("integer", "Target block Y for use_block / break_block")),
                        entry("z", JsonUtil.prop("integer", "Target block Z for use_block / break_block")),
                        entry("face", JsonUtil.enumProp("Block face (default: up)", "up", "down", "north", "south", "east", "west")),
                        entry("hand", JsonUtil.enumProp("Hand (default: main)", "main", "off")),
                        entry("hotbarSlot", JsonUtil.prop("integer", "Hotbar slot index 0-8 for select_slot"))
                ),
                args -> actionSimulator.interactWorld(
                        JsonUtil.getString(args, "action", "use_item"),
                        getNullableInt(args, "entityId"),
                        getNullableInt(args, "x"),
                        getNullableInt(args, "y"),
                        getNullableInt(args, "z"),
                        JsonUtil.getString(args, "face", "up"),
                        JsonUtil.getString(args, "hand", "main"),
                        getNullableInt(args, "hotbarSlot")
                ),
                Annotations.WORLD_ACTION
        ));

        server.registerTool(new McpTool(
                "interact_gui",
                "Interact with an open Minecraft GUI/Screen: click_pos, click_slot, type_text, press_key, or close.",
                schema(
                        entry("action", JsonUtil.enumProp("GUI interaction action", "click_pos", "click_slot", "type_text", "press_key", "close")),
                        entry("x", JsonUtil.prop("number", "GUI-scaled X coordinate for click_pos")),
                        entry("y", JsonUtil.prop("number", "GUI-scaled Y coordinate for click_pos")),
                        entry("button", JsonUtil.prop("integer", "Mouse button (0=left, 1=right, 2=middle)")),
                        entry("slotIndex", JsonUtil.prop("integer", "Container slot index for click_slot")),
                        entry("clickType", JsonUtil.enumProp("Slot click type (default: PICKUP)", "PICKUP", "QUICK_MOVE", "SWAP", "CLONE", "THROW", "QUICK_CRAFT", "PICKUP_ALL")),
                        entry("keyCode", JsonUtil.prop("integer", "GLFW key code for press_key (e.g. 256=ESC, 257=ENTER)")),
                        entry("modifiers", JsonUtil.prop("integer", "GLFW modifier bitmask (default: 0)")),
                        entry("text", JsonUtil.prop("string", "Text to type for type_text"))
                ),
                args -> actionSimulator.interactGui(
                        JsonUtil.getString(args, "action", ""),
                        getNullableDouble(args, "x"),
                        getNullableDouble(args, "y"),
                        getNullableInt(args, "button"),
                        getNullableInt(args, "slotIndex"),
                        JsonUtil.getString(args, "clickType", "PICKUP"),
                        getNullableInt(args, "keyCode"),
                        getNullableInt(args, "modifiers"),
                        JsonUtil.getString(args, "text", "")
                ),
                Annotations.WORLD_ACTION
        ));

        server.registerTool(new McpTool(
                "send_chat",
                "Send a chat message or /command to the server, OR display a local-only client message (localOnly=true) visible only to you without sending any server packet.",
                JsonUtil.schema(
                        mapOf(
                                entry("message", JsonUtil.prop("string", "Chat message, /command, or local status message")),
                                entry("localOnly", JsonUtil.prop("boolean", "Display only locally on client HUD without sending to server (default: false)")),
                                entry("overlay", JsonUtil.prop("boolean", "When localOnly=true, show on actionbar instead of chat (default: false)"))
                        ),
                        "message"
                ),
                args -> actionSimulator.sendChat(
                        JsonUtil.getString(args, "message", ""),
                        JsonUtil.getBool(args, "localOnly", false),
                        JsonUtil.getBool(args, "overlay", false)
                ),
                Annotations.WORLD_ACTION
        ));

        server.registerTool(new McpTool(
                "capture_screenshot",
                "Capture the live Minecraft client framebuffer as a PNG file (saved under screenshots/mcmcp), optionally returning base64 and/or numbered entity markers (marks=true).",
                schema(
                        entry("includeBase64", JsonUtil.prop("boolean", "Include base64-encoded PNG data in response (default: false)")),
                        entry("marks", JsonUtil.prop("boolean", "Overlay numbered markers (#1, #2...) on visible living entities and return their IDs/UUIDs (default: false)"))
                ),
                args -> actionSimulator.captureScreenshot(
                        JsonUtil.getBool(args, "includeBase64", false),
                        JsonUtil.getBool(args, "marks", false)
                ),
                Annotations.READ_ONLY,
                args -> JsonUtil.getBool(args, "marks", false) ? SafetyGuard.AccessLevel.MUTATING : SafetyGuard.AccessLevel.READ_ONLY
        ));

        // 4b. Mod GUI Widgets, Tick Block Watcher, Registry Inspector, Session Control & Action Recorder (v1.4)
        server.registerTool(new McpTool(
                "screen_ui",
                "Inspect and interact with non-container & mod Screen widgets (buttons, EditBoxes, sliders): inspect, click_widget (by index or text), set_text_field, or close_screen.",
                schema(
                        entry("action", JsonUtil.enumProp("UI action (default: inspect)", "inspect", "click_widget", "set_text_field", "close_screen")),
                        entry("index", JsonUtil.prop("integer", "Widget index from screen_ui(action='inspect')")),
                        entry("text", JsonUtil.prop("string", "Case-insensitive substring match on widget text/label")),
                        entry("value", JsonUtil.prop("string", "Text value to write into EditBox for set_text_field")),
                        entry("button", JsonUtil.prop("integer", "Mouse button for click_widget (default: 0)"))
                ),
                screenUiController::handle,
                Annotations.WORLD_ACTION,
                args -> {
                    String a = JsonUtil.getString(args, "action", "inspect").toLowerCase().trim();
                    return ("inspect".equals(a) || "get_ui".equals(a)) ? SafetyGuard.AccessLevel.READ_ONLY : SafetyGuard.AccessLevel.MUTATING;
                }
        ));

        server.registerTool(new McpTool(
                "watch_blocks",
                "Watch a bounded 3D region (<=4096 blocks, <=10s) tick-by-tick and return exact block state changes (ideal for ghost blocks, server generators, and anti-cheat rollbacks).",
                schema(
                        entry("x", JsonUtil.prop("integer", "Center X (default: player X)")),
                        entry("y", JsonUtil.prop("integer", "Center Y (default: player Y)")),
                        entry("z", JsonUtil.prop("integer", "Center Z (default: player Z)")),
                        entry("radius", JsonUtil.prop("integer", "Radius around center (0-7, default: 4)")),
                        entry("x1", JsonUtil.prop("integer", "Optional box corner 1 X")),
                        entry("y1", JsonUtil.prop("integer", "Optional box corner 1 Y")),
                        entry("z1", JsonUtil.prop("integer", "Optional box corner 1 Z")),
                        entry("x2", JsonUtil.prop("integer", "Optional box corner 2 X")),
                        entry("y2", JsonUtil.prop("integer", "Optional box corner 2 Y")),
                        entry("z2", JsonUtil.prop("integer", "Optional box corner 2 Z")),
                        entry("durationMs", JsonUtil.prop("integer", "Watch duration in ms (100-10000, default: 3000)")),
                        entry("maxEvents", JsonUtil.prop("integer", "Stop early after N block changes (1-500, default: 100)"))
                ),
                blockWatcher::watchBlocks,
                Annotations.READ_ONLY
        ));

        server.registerTool(new McpTool(
                "list_registry",
                "Inspect Minecraft BuiltInRegistries (block, item, entity_type, mob_effect, sound_event, particle_type, menu, block_entity_type, fluid, attribute) by namespace and query.",
                schema(
                        entry("registry", JsonUtil.enumProp("Registry name or 'list' for counts (default: list)", "list", "block", "item", "entity_type", "mob_effect", "sound_event", "particle_type", "menu", "block_entity_type", "fluid", "attribute")),
                        entry("namespace", JsonUtil.prop("string", "Optional namespace filter (e.g. 'minecraft' or mod id)")),
                        entry("query", JsonUtil.prop("string", "Optional case-insensitive substring filter")),
                        entry("limit", JsonUtil.prop("integer", "Max IDs returned (1-500, default: 100)"))
                ),
                registryInspector::listRegistry,
                Annotations.READ_ONLY
        ));

        server.registerTool(new McpTool(
                "session_control",
                "Inspect multi-instance discovery bridges (~/.mcmcp/bridges), list saved worlds/servers, join/rejoin a server or world, or disconnect cleanly.",
                schema(
                        entry("action", JsonUtil.enumProp("Session action (default: status)", "status", "list_worlds", "join_world", "disconnect")),
                        entry("serverIp", JsonUtil.prop("string", "Multiplayer server IP:port for join_world (e.g. cf.akumamc.net)")),
                        entry("serverName", JsonUtil.prop("string", "Optional display name for multiplayer server")),
                        entry("worldName", JsonUtil.prop("string", "Singleplayer save folder name for join_world"))
                ),
                sessionController::handle,
                Annotations.WORLD_ACTION,
                args -> {
                    String a = JsonUtil.getString(args, "action", "status").toLowerCase().trim();
                    return ("status".equals(a) || "list_worlds".equals(a)) ? SafetyGuard.AccessLevel.READ_ONLY : SafetyGuard.AccessLevel.MUTATING;
                }
        ));

        server.registerTool(new McpTool(
                "record_actions",
                "Record player actions (screen changes, hotbar slots, waypoints, chat replies) and export a runnable JSON E2E test spec under config/mcmcp_tests/.",
                schema(
                        entry("action", JsonUtil.enumProp("Recorder action (default: status)", "start", "stop", "status", "export_e2e")),
                        entry("name", JsonUtil.prop("string", "Recording / test spec name (default: recorded_flow)")),
                        entry("export", JsonUtil.prop("boolean", "Auto-export E2E JSON spec on stop (default: true)"))
                ),
                actionRecorder::handle,
                Annotations.LOCAL_STATE,
                args -> "status".equalsIgnoreCase(JsonUtil.getString(args, "action", "status").trim())
                        ? SafetyGuard.AccessLevel.READ_ONLY
                        : SafetyGuard.AccessLevel.MUTATING
        ));

        // 5. Sandboxed Live JS Scripting
        server.registerTool(new McpTool(
                "run_script",
                "Execute one-shot sandboxed JavaScript (Rhino) on the Minecraft client thread with built-in globals: mc, player, level, screen, world, gui, packets, events, logs, profiler, overlay, reflect, console. Mojang/readable field & method names (e.g. mc.player, player.getName()) are auto-resolved via SymbolResolver in Intermediary production runtimes; raw Intermediary names also work. Guarded by hardened ClassShutter, instruction quota, and timeout.",
                JsonUtil.schema(
                        mapOf(
                                entry("code", JsonUtil.prop("string", "JavaScript source code to evaluate; the last expression value is returned as JSON.")),
                                entry("timeoutMs", JsonUtil.prop("integer", "Optional timeout override in ms (100-10000)"))
                        ),
                        "code"
                ),
                args -> {
                    activeScripts.incrementAndGet();
                    try {
                        return scriptEngine.execute(
                                JsonUtil.getString(args, "code", ""),
                                JsonUtil.getInt(args, "timeoutMs", 0)
                        );
                    } finally {
                        activeScripts.decrementAndGet();
                    }
                },
                Annotations.SCRIPT_ACTION
        ));

        server.registerTool(new McpTool(
                "manage_scripts",
                "Register, list, inspect logs, or stop persistent background sandboxed JS scripts triggered on every N client ticks or matching network packets. Enriched ctx always includes {scriptId, trigger, tick, runCount, timestampMs} (plus packet fields on packet triggers).",
                schema(
                        entry("action", JsonUtil.enumProp("Script lifecycle action (default: list)", "register", "list", "stop", "stop_all", "logs")),
                        entry("id", JsonUtil.prop("string", "Unique script ID (required for register, stop, logs)")),
                        entry("trigger", JsonUtil.enumProp("Trigger type for register (default: tick)", "tick", "packet")),
                        entry("code", JsonUtil.prop("string", "JavaScript function body receiving enriched 'ctx' ({scriptId, trigger, tick, runCount, timestampMs, ...}) for action=register")),
                        entry("intervalTicks", JsonUtil.prop("integer", "Run every N client ticks when trigger=tick (1-1200, default: 20)")),
                        entry("packetFilter", JsonUtil.prop("string", "Optional substring filter on packetId/className when trigger=packet")),
                        entry("budgetMs", JsonUtil.prop("integer", "Max execution time per invocation in ms (5-50, default: 15)"))
                ),
                args -> {
                    String action = JsonUtil.getString(args, "action", "list").toLowerCase();
                    return switch (action) {
                        case "register" -> scriptEngine.registerPersistentScript(
                                JsonUtil.getString(args, "id", ""),
                                JsonUtil.getString(args, "trigger", "tick"),
                                JsonUtil.getString(args, "code", ""),
                                JsonUtil.getInt(args, "intervalTicks", 20),
                                JsonUtil.getString(args, "packetFilter", ""),
                                JsonUtil.getInt(args, "budgetMs", 15)
                        );
                        case "stop" -> scriptEngine.stopPersistentScript(JsonUtil.getString(args, "id", ""));
                        case "stop_all" -> {
                            scriptEngine.stopAllPersistentScripts();
                            yield JsonUtil.ok("Stopped all persistent background scripts.");
                        }
                        case "logs" -> scriptEngine.getPersistentScriptLogs(JsonUtil.getString(args, "id", ""));
                        case "list", "" -> scriptEngine.listPersistentScripts();
                        default -> JsonUtil.error(
                                "Unknown manage_scripts action: '" + action + "'.",
                                "Valid actions: register, list, stop, stop_all, logs."
                        );
                    };
                },
                Annotations.SCRIPT_ACTION,
                args -> {
                    String a = JsonUtil.getString(args, "action", "list").toLowerCase().trim();
                    return ("list".equals(a) || "logs".equals(a) || a.isEmpty()) ? SafetyGuard.AccessLevel.READ_ONLY : SafetyGuard.AccessLevel.MUTATING;
                }
        ));

        // 6. MCP Resources, Skill Mapping (2-Tier) & Prompts for Instant Agent Orientation
        McpSkillRegistry.registerAll(server);
        server.registerResource(new McpHttpServer.McpResource(
                "minecraft://snapshot",
                "Live Game Snapshot",
                "Compact live JSON snapshot of world, player, crosshair, open GUI, nearby entities, and MCP status.",
                "application/json",
                () -> JsonUtil.COMPACT_GSON.toJson(server.getTool("get_snapshot").handler().apply(new JsonObject()))
        ));
        server.registerResource(new McpHttpServer.McpResource(
                "minecraft://status",
                "MCP Server Status",
                "Current MCP server version, endpoint, safety flags, kill switch, and active script counts.",
                "application/json",
                () -> JsonUtil.COMPACT_GSON.toJson(server.getTool("get_status").handler().apply(new JsonObject()))
        ));
        server.registerResource(new McpHttpServer.McpResource(
                "minecraft://guide",
                "Agent Quickstart Guide",
                "Concise workflow cheat sheet: fast-start tools, batching, reflection aliases, JS globals, and safety rules.",
                "text/markdown",
                () -> "# Minecraft Universal MCP v1.6.0 — Agent Quickstart\n\n" +
                        "1. **Start with `get_snapshot`**: 1 call gives world, player, crosshair, open GUI, nearby entities, HUD summary, and recent errors. Pass `sinceSeq` on subsequent calls for token-saving delta diffs.\n" +
                        "2. **Batch with `batch_call`**: Combine up to 15 read/debug/action calls in 1 round-trip.\n" +
                        "3. **Zero-Polling Multiplayer Flow**: Call `get_hud_context` for chat/scoreboard/bossbars/titles, read `receipt.chatSeqBefore` on `send_chat`/`interact_gui`, and pass it as `sinceSeq` to `wait_for` (`chat_match`, `gui_open`, `packet_seen`, `move_done`, `world_change`).\n" +
                        "4. **Spatial & 8-Dir A***: Call `local_map` for a compact 2D ASCII walkability grid and `move_to(pathfind=true)` for fence/hazard-aware 8-direction A* navigation.\n" +
                        "5. **Reflection & Full Symbolizer**: `inspect_class` & `inspect_mixins` accept short aliases (`Minecraft`, `Gui`, `LevelRenderer`, etc.) and resolve Intermediary classes/fields/methods automatically when `config/mcmcp_mappings.tiny.gz` is present.\n" +
                        "6. **2-Tier Skill Mapping**: Read `minecraft://skills` or `minecraft://skills/<name>` on-demand for task playbooks.\n" +
                        "7. **Intelligent Crash & Bug Diagnosis**: Call `diagnose_crash` (auto/crash_report/live_errors/stacktrace), `query_error_groups` (deduplicated exceptions + pre-error events/packets), and `capture_thread_dump` (deadlocks + FreezeWatchdog hang dumps).\n" +
                        "8. **Safety**: `readOnlyHint: true` tools never mutate game state. Press `F9` or call `safety_control(action='stop')` for emergency halt.\n"
        ));

        server.registerPrompt(new McpHttpServer.McpPrompt(
                "debug_crash",
                "Run intelligent crash, exception, mixin-conflict, and freeze diagnosis in one turn.",
                new JsonArray(),
                pArgs -> singleUserPrompt(
                        "Diagnose client crashes, recurring exceptions, and freezes using batch_call: " +
                        "[diagnose_crash(source='auto'), query_error_groups(limit=10, includeContext=true), capture_thread_dump(includeAllThreads=false)]. " +
                        "Report root cause, suspected mods with evidence, involved mixins, correlated pre-error events/packets, and concrete fixes."
                )
        ));
        server.registerPrompt(new McpHttpServer.McpPrompt(
                "debug_performance",
                "Diagnose client FPS drops, frame-time spikes, chunk hotspots, and GC/entity bottlenecks in minimal turns.",
                new JsonArray(),
                pArgs -> singleUserPrompt(
                        "Run a fast Minecraft client performance audit using batch_call with: " +
                        "[get_snapshot, get_metrics, get_chunk_summary, query_logs(errorsOnly=true, limit=20)]. " +
                        "Identify frame-time p95/p99 bottlenecks, heap/GC pressure, top entity types, chunk hotspots, and WARN/ERROR spam, then suggest concrete fixes."
                )
        ));
        server.registerPrompt(new McpHttpServer.McpPrompt(
                "debug_mixins_and_mods",
                "Inspect loaded Fabric mods and applied SpongePowered Mixins on a target Minecraft class.",
                promptArgs("targetClass", "Short alias (e.g. Gui, Minecraft, LevelRenderer) or FQCN to inspect", true),
                pArgs -> {
                    String cls = JsonUtil.getString(pArgs, "targetClass", "Gui");
                    return singleUserPrompt(
                            "Investigate mod mixins affecting '" + cls + "' using batch_call: " +
                            "[inspect_mixins(className='" + cls + "'), inspect_class(className='" + cls + "', includeStaticValues=false), list_mods()]. " +
                            "Summarize owning mods, mixin priorities, merged members, and any potential conflicts."
                    );
                }
        ));
        server.registerPrompt(new McpHttpServer.McpPrompt(
                "inspect_network_packets",
                "Capture and analyze live C2S/S2C Minecraft network packets safely.",
                promptArgs("filter", "Optional packet name substring filter", false),
                pArgs -> {
                    String filter = JsonUtil.getString(pArgs, "filter", "");
                    return singleUserPrompt(
                            "Enable packet capture with query_packets(action='enable'), inspect traffic rates via query_packets(action='stats'), " +
                            "and query matching packets" + (filter.isBlank() ? "" : " filtered by '" + filter + "'") + ". " +
                            "Remember to call query_packets(action='disable') when finished to avoid overhead."
                    );
                }
        ));
        server.registerPrompt(new McpHttpServer.McpPrompt(
                "author_live_script",
                "Write and test a safe sandboxed Rhino JS script (one-shot or persistent tick/packet hook).",
                promptArgs("goal", "What the live JS script should observe or automate", true),
                pArgs -> {
                    String goal = JsonUtil.getString(pArgs, "goal", "inspect nearby entities");
                    return singleUserPrompt(
                            "Author a safe sandboxed JS script for Minecraft Universal MCP to: " + goal + ". " +
                            "Use run_script for one-shot queries or manage_scripts(action='register') for tick/packet hooks (ctx provides scriptId, trigger, tick, runCount, timestampMs). " +
                            "Test it live, verify zero errors in logs, and clean up temporary scripts when done."
                    );
                }
        ));
    }

    private static JsonObject diagnoseLiveErrors(LogCaptureAppender logAppender, CrashAnalyzer crashAnalyzer, boolean inspectMixins) {
        if (logAppender == null) {
            JsonObject empty = new JsonObject();
            empty.addProperty("ok", true);
            empty.addProperty("found", false);
            empty.addProperty("sourceType", "live_errors");
            empty.addProperty("message", "Log capture not available.");
            return empty;
        }
        java.util.List<LogCaptureAppender.LogEntry> throwableEntries = logAppender.getRecentErrorEntries(5, true);
        if (!throwableEntries.isEmpty()) {
            LogCaptureAppender.LogEntry latest = throwableEntries.get(throwableEntries.size() - 1);
            JsonObject diag = crashAnalyzer.analyzeStacktrace(latest.throwable(), latest.message(), inspectMixins);
            diag.addProperty("found", true);
            diag.addProperty("sourceType", "live_errors");
            diag.addProperty("logId", latest.id());
            diag.addProperty("timestampMs", latest.timestampMs());
            diag.addProperty("level", latest.level());
            diag.addProperty("logger", latest.logger());
            diag.addProperty("thread", latest.thread());
            diag.addProperty("logMessage", latest.message());
            return diag;
        }
        java.util.List<LogCaptureAppender.LogEntry> warnOrErr = logAppender.getRecentErrorEntries(5, false);
        JsonObject empty = new JsonObject();
        empty.addProperty("ok", true);
        empty.addProperty("found", false);
        empty.addProperty("sourceType", "live_errors");
        empty.addProperty("recentWarnOrErrorCount", warnOrErr.size());
        empty.addProperty("message", warnOrErr.isEmpty()
                ? "No live exceptions or WARN/ERROR logs captured in this session."
                : "No live stacktrace exceptions captured; inspect recent logs via query_error_groups.");
        return empty;
    }

    private static JsonArray promptArgs(String name, String description, boolean required) {
        JsonArray arr = new JsonArray();
        JsonObject arg = new JsonObject();
        arg.addProperty("name", name);
        arg.addProperty("description", description);
        arg.addProperty("required", required);
        arr.add(arg);
        return arr;
    }

    private static JsonArray singleUserPrompt(String text) {
        JsonArray msgs = new JsonArray();
        JsonObject msg = new JsonObject();
        msg.addProperty("role", "user");
        JsonObject content = new JsonObject();
        content.addProperty("type", "text");
        content.addProperty("text", text);
        msg.add("content", content);
        msgs.add(msg);
        return msgs;
    }

    @SafeVarargs
    private static JsonObject schema(Map.Entry<String, JsonObject>... entries) {
        return JsonUtil.schema(mapOf(entries));
    }

    @SafeVarargs
    private static Map<String, JsonObject> mapOf(Map.Entry<String, JsonObject>... entries) {
        Map<String, JsonObject> map = new LinkedHashMap<>();
        for (Map.Entry<String, JsonObject> e : entries) {
            map.put(e.getKey(), e.getValue());
        }
        return map;
    }

    private static Map.Entry<String, JsonObject> entry(String k, JsonObject v) {
        return Map.entry(k, v);
    }

    private static Long getNullableLong(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return null;
        try {
            return obj.get(key).getAsLong();
        } catch (Exception e) {
            return null;
        }
    }

    private static long getLong(JsonObject obj, String key, long def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsLong();
        } catch (Exception e) {
            return def;
        }
    }

    private static Integer getNullableInt(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return null;
        try {
            JsonElement el = obj.get(key);
            return el.getAsInt();
        } catch (Exception e) {
            return null;
        }
    }

    private static Double getNullableDouble(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return null;
        try {
            JsonElement el = obj.get(key);
            return el.getAsDouble();
        } catch (Exception e) {
            return null;
        }
    }
}