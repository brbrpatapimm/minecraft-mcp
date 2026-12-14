package dev.mcmcp.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.mcmcp.action.ActionSimulator;
import dev.mcmcp.config.McpConfig;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.SafetyGuard;
import dev.mcmcp.debug.EventMonitor;
import dev.mcmcp.debug.LogCaptureAppender;
import dev.mcmcp.debug.MetricsProfiler;
import dev.mcmcp.debug.PacketInspector;
import dev.mcmcp.debug.ReflectionInspector;
import dev.mcmcp.debug.VisualOverlayRenderer;
import dev.mcmcp.scan.GuiInspector;
import dev.mcmcp.scan.WorldScanner;
import dev.mcmcp.script.ScriptEngineService;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.class_155;

public final class McpToolRegistrar {
    private McpToolRegistrar() {}

    public static void registerAll(
            McpHttpServer server,
            McpConfig config,
            SafetyGuard safetyGuard,
            WorldScanner worldScanner,
            GuiInspector guiInspector,
            MetricsProfiler profiler,
            PacketInspector packetInspector,
            EventMonitor eventMonitor,
            LogCaptureAppender logAppender,
            ReflectionInspector reflection,
            VisualOverlayRenderer overlay,
            ActionSimulator actionSimulator,
            ScriptEngineService scriptEngine,
            AtomicInteger activeScripts
    ) {
        // 1. Status & Control
        server.registerTool(new McpTool(
                "get_status",
                "Get Minecraft Universal MCP server status, version, kill-switch state, active input/movement simulations, and feature flags.",
                JsonUtil.schema(Map.of()),
                args -> {
                    JsonObject res = new JsonObject();
                    res.addProperty("ok", true);
                    res.addProperty("minecraftVersion", class_155.method_16673().comp_4025());
                    res.addProperty("endpoint", server.getEndpointUrl());
                    res.addProperty("toolCount", server.getToolCount());
                    res.addProperty("killSwitch", safetyGuard.isKillSwitchActive());
                    res.addProperty("totalRequests", safetyGuard.getTotalRequests());
                    res.addProperty("activeScripts", activeScripts.get());
                    res.addProperty("packetCaptureEnabled", packetInspector.isCaptureEnabled());

                    JsonObject flags = new JsonObject();
                    flags.addProperty("allowInputSimulation", config.allowInputSimulation);
                    flags.addProperty("allowScripts", config.allowScripts);
                    flags.addProperty("allowReflection", config.allowReflection);
                    flags.addProperty("showHudStatus", config.showHudStatus);
                    flags.addProperty("requireAuth", config.requireAuth);
                    res.add("config", flags);

                    res.add("actionState", actionSimulator.getActiveState());
                    return res;
                }
        ));

        server.registerTool(new McpTool(
                "safety_control",
                "Control MCP kill switch and safety permissions (actions: status, stop, resume, set_flags).",
                schema(
                        entry("action", JsonUtil.prop("string", "Action: status | stop | resume | set_flags")),
                        entry("allowInputSimulation", JsonUtil.prop("boolean", "Optional: enable/disable input simulation when action=set_flags")),
                        entry("allowScripts", JsonUtil.prop("boolean", "Optional: enable/disable JS script engine when action=set_flags")),
                        entry("allowReflection", JsonUtil.prop("boolean", "Optional: enable/disable reflection inspector when action=set_flags")),
                        entry("showHudStatus", JsonUtil.prop("boolean", "Optional: show/hide HUD status badge when action=set_flags"))
                ),
                args -> {
                    String action = JsonUtil.getString(args, "action", "status").toLowerCase();
                    switch (action) {
                        case "stop", "kill", "emergency_stop" -> {
                            safetyGuard.emergencyStopAll();
                            return JsonUtil.ok("Emergency kill switch activated; all simulated inputs and tasks halted.");
                        }
                        case "resume", "reset" -> {
                            safetyGuard.resume();
                            return JsonUtil.ok("Kill switch cleared; MCP actions resumed.");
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
                        default -> {
                            JsonObject out = new JsonObject();
                            out.addProperty("ok", true);
                            out.addProperty("killSwitch", safetyGuard.isKillSwitchActive());
                            out.addProperty("allowInputSimulation", config.allowInputSimulation);
                            out.addProperty("allowScripts", config.allowScripts);
                            out.addProperty("allowReflection", config.allowReflection);
                            out.addProperty("showHudStatus", config.showHudStatus);
                            return out;
                        }
                    }
                }
        ));

        // 2. World, Entity & GUI Scanning
        server.registerTool(new McpTool(
                "get_player_state",
                "Inspect full local player state: coordinates, rotation, velocity, health, hunger, status effects, hotbar, inventory, armor, and held items.",
                schema(
                        entry("includeInventory", JsonUtil.prop("boolean", "Include full 36-slot inventory & armor (default: true)"))
                ),
                worldScanner::getPlayerState
        ));

        server.registerTool(new McpTool(
                "get_world_info",
                "Inspect current dimension, day/game time, weather, difficulty, game mode, server address, and online player list.",
                JsonUtil.schema(Map.of()),
                worldScanner::getWorldInfo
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
                "Query live captured Log4j2 client logs (all mods & Minecraft) with level, logger, regex, incremental sinceId, or errors-only filtering.",
                schema(
                        entry("minLevel", JsonUtil.prop("string", "Minimum log level: TRACE | DEBUG | INFO | WARN | ERROR | FATAL (default: INFO)")),
                        entry("logger", JsonUtil.prop("string", "Substring filter on logger name")),
                        entry("regex", JsonUtil.prop("string", "Regex filter on log message/stacktrace")),
                        entry("sinceId", JsonUtil.prop("integer", "Return only entries with id > sinceId (default: 0)")),
                        entry("limit", JsonUtil.prop("integer", "Maximum entries returned (default: 100, max: 500)")),
                        entry("errorsOnly", JsonUtil.prop("boolean", "Only return WARN/ERROR/FATAL or entries with throwables (default: false)")),
                        entry("clear", JsonUtil.prop("boolean", "Clear log buffer instead of querying (default: false)"))
                ),
                args -> {
                    if (JsonUtil.getBool(args, "clear", false)) {
                        logAppender.clear();
                        return JsonUtil.ok("Log capture buffer cleared.");
                    }
                    return logAppender.query(
                            JsonUtil.getString(args, "minLevel", "INFO"),
                            JsonUtil.getString(args, "logger", ""),
                            JsonUtil.getString(args, "regex", ""),
                            getLong(args, "sinceId", 0L),
                            JsonUtil.getInt(args, "limit", 100),
                            JsonUtil.getBool(args, "errorsOnly", false)
                    );
                }
        ));

        server.registerTool(new McpTool(
                "query_packets",
                "Inspect live intercepted C2S/S2C Minecraft network packets, view packet rate stats, toggle capture, or clear the ring buffer.",
                schema(
                        entry("action", JsonUtil.prop("string", "Action: query (default) | stats | enable | disable | clear | set_fields")),
                        entry("direction", JsonUtil.prop("string", "Filter direction: C2S | S2C | ALL (default: ALL)")),
                        entry("name", JsonUtil.prop("string", "Substring filter on packet class/protocol name")),
                        entry("regex", JsonUtil.prop("string", "Regex filter on packet name or serialized fields")),
                        entry("sinceId", JsonUtil.prop("integer", "Return only packets with id > sinceId")),
                        entry("limit", JsonUtil.prop("integer", "Max packets to return (default: 80, max: 500)")),
                        entry("includeFields", JsonUtil.prop("boolean", "Include reflected packet fields in output (default: true)")),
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
                                getLong(args, "sinceId", 0L),
                                JsonUtil.getInt(args, "limit", 80),
                                JsonUtil.getBool(args, "includeFields", true)
                        );
                    };
                }
        ));

        server.registerTool(new McpTool(
                "query_events",
                "Query live captured client events (chat/system messages, screen changes, dimension changes, entity load/unload, server join/disconnect).",
                schema(
                        entry("type", JsonUtil.prop("string", "Substring filter on event type (e.g. 'chat', 'screen', 'entity', 'connection')")),
                        entry("regex", JsonUtil.prop("string", "Regex filter on event JSON payload")),
                        entry("sinceId", JsonUtil.prop("integer", "Return only events with id > sinceId")),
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
                            getLong(args, "sinceId", 0L),
                            JsonUtil.getInt(args, "limit", 80)
                    );
                }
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
                "Inspect any loaded Minecraft or third-party mod JVM class: superclass, interfaces, fields (with optional static values), and methods.",
                JsonUtil.schema(
                        mapOf(
                                entry("className", JsonUtil.prop("string", "Fully qualified Java class name (e.g. 'net.minecraft.client.renderer.LevelRenderer')")),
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
                "set_overlay",
                "Draw live 3D debug gizmos in the Minecraft world (box, line, arrow, point, text3d) or 2D HUD text lines with custom hex color and TTL.",
                schema(
                        entry("id", JsonUtil.prop("string", "Unique overlay ID (replaces existing overlay with same ID)")),
                        entry("kind", JsonUtil.prop("string", "Overlay kind: box | line | arrow | point | text3d | hud (default: box)")),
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
                overlay::setOverlay
        ));

        server.registerTool(new McpTool(
                "clear_overlay",
                "List or clear 3D world debug overlays and HUD lines.",
                schema(
                        entry("action", JsonUtil.prop("string", "Action: clear (default) | clear_all | list")),
                        entry("id", JsonUtil.prop("string", "Overlay ID to remove when action=clear (omit to clear all)"))
                ),
                args -> {
                    String action = JsonUtil.getString(args, "action", "clear").toLowerCase();
                    if ("list".equals(action)) {
                        return overlay.listOverlays();
                    }
                    if ("clear_all".equals(action) || !args.has("id") || JsonUtil.getString(args, "id", "").isBlank()) {
                        overlay.clearAll();
                        return JsonUtil.ok("Cleared all visual overlays and HUD lines.");
                    }
                    return overlay.clearOverlay(args);
                }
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
                )
        ));

        server.registerTool(new McpTool(
                "control_key",
                "Simulate Minecraft keybinds safely via KeyMapping hooks: press, hold (timed or indefinite), release, or release_all.",
                schema(
                        entry("action", JsonUtil.prop("string", "Action: press | hold | release | release_all (default: press)")),
                        entry("key", JsonUtil.prop("string", "Key alias or KeyMapping name: forward | back | left | right | jump | sneak | sprint | attack | use | pick | drop | swap | inventory | chat | hotbar_1..9")),
                        entry("durationTicks", JsonUtil.prop("integer", "Ticks to hold when action=hold (-1 = hold until released, default: 20)"))
                ),
                args -> actionSimulator.controlKey(
                        JsonUtil.getString(args, "action", "press"),
                        JsonUtil.getString(args, "key", ""),
                        JsonUtil.getInt(args, "durationTicks", 20)
                )
        ));

        server.registerTool(new McpTool(
                "move_to",
                "Walk or sprint the client player toward world coordinates (x, y, z) using tick-based steering and optional auto-jump, or cancel active movement.",
                schema(
                        entry("x", JsonUtil.prop("number", "Destination X coordinate")),
                        entry("y", JsonUtil.prop("number", "Destination Y coordinate")),
                        entry("z", JsonUtil.prop("number", "Destination Z coordinate")),
                        entry("tolerance", JsonUtil.prop("number", "Arrival radius in blocks (default: 0.75)")),
                        entry("maxTicks", JsonUtil.prop("integer", "Max ticks before timeout (default: 200)")),
                        entry("sprint", JsonUtil.prop("boolean", "Sprint while moving (default: false)")),
                        entry("autoJump", JsonUtil.prop("boolean", "Automatically jump when blocked horizontally (default: true)")),
                        entry("cancel", JsonUtil.prop("boolean", "Cancel active movement goal (default: false)"))
                ),
                args -> actionSimulator.moveTo(
                        JsonUtil.getDouble(args, "x", 0.0),
                        JsonUtil.getDouble(args, "y", 0.0),
                        JsonUtil.getDouble(args, "z", 0.0),
                        JsonUtil.getDouble(args, "tolerance", 0.75),
                        JsonUtil.getInt(args, "maxTicks", 200),
                        JsonUtil.getBool(args, "sprint", false),
                        JsonUtil.getBool(args, "autoJump", true),
                        JsonUtil.getBool(args, "cancel", false)
                )
        ));

        server.registerTool(new McpTool(
                "interact_world",
                "Perform world interactions: attack_entity, interact_entity, use_block, break_block, use_item, attack, pick_block, or select_slot.",
                schema(
                        entry("action", JsonUtil.prop("string", "Action: attack | use_item | pick_block | select_slot | attack_entity | interact_entity | use_block | break_block")),
                        entry("entityId", JsonUtil.prop("integer", "Target entity ID for attack_entity / interact_entity")),
                        entry("x", JsonUtil.prop("integer", "Target block X for use_block / break_block")),
                        entry("y", JsonUtil.prop("integer", "Target block Y for use_block / break_block")),
                        entry("z", JsonUtil.prop("integer", "Target block Z for use_block / break_block")),
                        entry("face", JsonUtil.prop("string", "Block face: up | down | north | south | east | west (default: up)")),
                        entry("hand", JsonUtil.prop("string", "Hand: main | off (default: main)")),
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
                )
        ));

        server.registerTool(new McpTool(
                "interact_gui",
                "Interact with an open Minecraft GUI/Screen: click_pos, click_slot, type_text, press_key, or close.",
                schema(
                        entry("action", JsonUtil.prop("string", "Action: click_pos | click_slot | type_text | press_key | close")),
                        entry("x", JsonUtil.prop("number", "GUI-scaled X coordinate for click_pos")),
                        entry("y", JsonUtil.prop("number", "GUI-scaled Y coordinate for click_pos")),
                        entry("button", JsonUtil.prop("integer", "Mouse button (0=left, 1=right, 2=middle)")),
                        entry("slotIndex", JsonUtil.prop("integer", "Container slot index for click_slot")),
                        entry("clickType", JsonUtil.prop("string", "Slot click type: PICKUP | QUICK_MOVE | SWAP | CLONE | THROW | QUICK_CRAFT | PICKUP_ALL")),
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
                )
        ));

        server.registerTool(new McpTool(
                "send_chat",
                "Send a chat message or execute a /command from the local Minecraft client.",
                JsonUtil.schema(
                        mapOf(entry("message", JsonUtil.prop("string", "Chat message or /command (e.g. '/tp @s 0 100 0' or 'hello')"))),
                        "message"
                ),
                args -> actionSimulator.sendChat(JsonUtil.getString(args, "message", ""))
        ));

        server.registerTool(new McpTool(
                "capture_screenshot",
                "Capture the live Minecraft client framebuffer as a PNG file (saved under config/mcmcp_screenshots) and optionally return base64.",
                schema(
                        entry("includeBase64", JsonUtil.prop("boolean", "Include base64-encoded PNG data in response (default: false)"))
                ),
                args -> actionSimulator.captureScreenshot(JsonUtil.getBool(args, "includeBase64", false))
        ));

        // 5. Sandboxed Live JS Scripting
        server.registerTool(new McpTool(
                "run_script",
                "Execute sandboxed JavaScript (Rhino) on the Minecraft client thread with built-in globals: mc, player, level, world, gui, packets, events, logs, metrics, overlay, reflect, console. Guarded by ClassShutter, instruction quota, and timeout.",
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
                }
        ));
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