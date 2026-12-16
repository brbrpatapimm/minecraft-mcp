package dev.mcmcp.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.mcmcp.config.McpConfig;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.SafetyGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class McpHttpServer {
    private static final Logger LOGGER = LoggerFactory.getLogger("mcmcp");
    private static final String PROTOCOL_VERSION = "2025-03-26";
    private static final String SERVER_NAME = "minecraft-universal-mcp";
    private static final String FALLBACK_SERVER_VERSION = "1.6.2";
    private static final String SERVER_VERSION = resolveServerVersion();
    public static final int MAX_BODY_BYTES = 2 * 1024 * 1024;
    private static final int MAX_SESSIONS = 128;
    private static final long SESSION_TTL_MS = 3_600_000L;

    private final McpConfig config;
    private final SafetyGuard safetyGuard;
    private final Map<String, McpTool> tools = new ConcurrentHashMap<>();
    private final Map<String, McpResource> resources = new ConcurrentHashMap<>();
    private final Map<String, McpPrompt> prompts = new ConcurrentHashMap<>();
    private final Map<String, Long> sessions = new ConcurrentHashMap<>();

    public record McpResource(String uri, String name, String description, String mimeType, Supplier<String> reader) {
        public JsonObject toDescriptor() {
            JsonObject o = new JsonObject();
            o.addProperty("uri", uri);
            o.addProperty("name", name);
            o.addProperty("description", description);
            o.addProperty("mimeType", mimeType);
            return o;
        }
    }

    public record McpPrompt(String name, String description, JsonArray arguments, Function<JsonObject, JsonArray> messagesBuilder) {
        public JsonObject toDescriptor() {
            JsonObject o = new JsonObject();
            o.addProperty("name", name);
            o.addProperty("description", description);
            if (arguments != null) o.add("arguments", arguments);
            return o;
        }
    }

    private HttpServer server;
    private ExecutorService executor;
    private volatile boolean running;
    private volatile int boundPort;
    private volatile Path pidDiscoveryFile;

    public McpHttpServer(McpConfig config, SafetyGuard safetyGuard) {
        this.config = config;
        this.safetyGuard = safetyGuard;
    }

    public void registerTool(McpTool tool) {
        tools.put(tool.name(), tool);
    }

    public void registerResource(McpResource resource) {
        resources.put(resource.uri(), resource);
    }

    public void registerPrompt(McpPrompt prompt) {
        prompts.put(prompt.name(), prompt);
    }

    public McpTool getTool(String name) {
        return tools.get(name);
    }

    public List<String> suggestToolNames(String query, int maxSuggestions) {
        if (query == null || query.isBlank()) return List.of();
        String q = query.toLowerCase(Locale.ROOT);
        return tools.keySet().stream()
                .sorted(Comparator.comparingInt(k -> {
                    String lk = k.toLowerCase(Locale.ROOT);
                    if (lk.contains(q) || q.contains(lk)) return 0;
                    return levenshtein(q, lk);
                }))
                .limit(maxSuggestions)
                .toList();
    }

    private static int levenshtein(String a, String b) {
        int[] dp = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) dp[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int prev = dp[0];
            dp[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int temp = dp[j];
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                dp[j] = Math.min(Math.min(dp[j] + 1, dp[j - 1] + 1), prev + cost);
                prev = temp;
            }
        }
        return dp[b.length()];
    }

    public int getToolCount() {
        return tools.size();
    }

    public boolean isRunning() {
        return running;
    }

    public int getBoundPort() {
        return boundPort > 0 ? boundPort : config.port;
    }

    public String getEndpointUrl() {
        return "http://" + config.host + ":" + getBoundPort() + "/mcp";
    }

    public synchronized void start() throws IOException {
        if (running) return;
        IOException lastBindError = null;
        int basePort = config.port;
        for (int offset = 0; offset < 10; offset++) {
            int candidatePort = basePort + offset;
            if (candidatePort > 65535) break;
            try {
                InetSocketAddress addr = new InetSocketAddress(config.host, candidatePort);
                server = HttpServer.create(addr, 32);
                boundPort = candidatePort;
                lastBindError = null;
                break;
            } catch (BindException be) {
                lastBindError = be;
                LOGGER.warn("[mcmcp] Port {} already in use, trying next port...", candidatePort);
            }
        }
        if (server == null) {
            throw lastBindError != null ? lastBindError : new IOException("Could not bind any port starting at " + basePort);
        }
        executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);

        server.createContext("/mcp", this::handleMcp);
        server.createContext("/health", this::handleHealth);

        server.start();
        running = true;
        writeDiscoveryFiles();
        LOGGER.info("[mcmcp] Embedded MCP HTTP server listening on {} ({} tools registered)", getEndpointUrl(), tools.size());
    }

    public synchronized void stop() {
        running = false;
        cleanupDiscoveryFiles();
        if (server != null) {
            try {
                server.stop(1);
            } catch (Throwable ignored) {}
            server = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    private void writeDiscoveryFiles() {
        if (!config.writeDiscoveryFile) return;
        try {
            Path homeDir = Path.of(System.getProperty("user.home", "."), ".mcmcp");
            Path bridgesDir = homeDir.resolve("bridges");
            Files.createDirectories(bridgesDir);
            long pid = ProcessHandle.current().pid();
            String name = (config.instanceName != null && !config.instanceName.isBlank())
                    ? config.instanceName.trim()
                    : "mc-" + pid;
            JsonObject payload = new JsonObject();
            payload.addProperty("name", name);
            payload.addProperty("pid", pid);
            payload.addProperty("host", config.host);
            payload.addProperty("port", getBoundPort());
            payload.addProperty("url", getEndpointUrl());
            payload.addProperty("authToken", config.authToken);
            payload.addProperty("version", SERVER_VERSION);
            payload.addProperty("startedAtMs", System.currentTimeMillis());
            String json = JsonUtil.PRETTY_GSON.toJson(payload);
            Path perPid = bridgesDir.resolve(pid + ".json");
            Files.writeString(perPid, json, StandardCharsets.UTF_8);
            Files.writeString(homeDir.resolve("bridge.json"), json, StandardCharsets.UTF_8);
            this.pidDiscoveryFile = perPid;
        } catch (Throwable t) {
            LOGGER.warn("[mcmcp] Failed to write bridge discovery file: {}", t.getMessage());
        }
    }

    private void cleanupDiscoveryFiles() {
        Path f = this.pidDiscoveryFile;
        this.pidDiscoveryFile = null;
        if (f != null) {
            try {
                Files.deleteIfExists(f);
            } catch (Throwable ignored) {}
        }
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        if (!isLoopbackOriginValid(exchange)) {
            sendText(exchange, 403, "Forbidden origin");
            return;
        }
        JsonObject info = new JsonObject();
        info.addProperty("status", "ok");
        info.addProperty("server", SERVER_NAME);
        info.addProperty("version", SERVER_VERSION);
        info.addProperty("protocolVersion", PROTOCOL_VERSION);
        info.addProperty("tools", tools.size());
        info.addProperty("killSwitch", safetyGuard.isKillSwitchActive());
        info.addProperty("totalRequests", safetyGuard.getTotalRequests());
        sendJson(exchange, 200, info, null);
    }

    private void handleMcp(HttpExchange exchange) throws IOException {
        try {
            if (!isLoopbackOriginValid(exchange)) {
                sendText(exchange, 403, "Forbidden origin");
                return;
            }

            String method = exchange.getRequestMethod();
            if ("OPTIONS".equalsIgnoreCase(method)) {
                addCorsHeaders(exchange, exchange.getResponseHeaders());
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }

            if (!checkAuth(exchange)) {
                JsonObject err = jsonRpcError(JsonNull.INSTANCE, -32001, "Unauthorized: provide Authorization: Bearer <token> from config/mcmcp.json");
                sendJson(exchange, 401, err, null);
                return;
            }

            if ("DELETE".equalsIgnoreCase(method)) {
                String sid = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
                if (sid != null) {
                    sessions.remove(sid);
                    safetyGuard.revokeSessionLease(sid, "session_disconnected");
                }
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }

            if ("GET".equalsIgnoreCase(method)) {
                // Streamable HTTP optional GET info (no persistent SSE push required)
                JsonObject info = new JsonObject();
                info.addProperty("server", SERVER_NAME);
                info.addProperty("protocolVersion", PROTOCOL_VERSION);
                info.addProperty("endpoint", getEndpointUrl());
                info.addProperty("tools", tools.size());
                sendJson(exchange, 200, info, null);
                return;
            }

            if (!"POST".equalsIgnoreCase(method)) {
                sendText(exchange, 405, "Method Not Allowed");
                return;
            }

            long declaredLen = parseContentLength(exchange.getRequestHeaders().getFirst("Content-Length"));
            if (declaredLen > MAX_BODY_BYTES) {
                drainQuietly(exchange.getRequestBody(), MAX_BODY_BYTES * 2L);
                exchange.getResponseHeaders().set("Connection", "close");
                sendJson(exchange, 413, jsonRpcError(JsonNull.INSTANCE, -32600, "Request body exceeds max size (" + MAX_BODY_BYTES + " bytes)"), null);
                return;
            }

            String body;
            boolean bodyTooLarge = false;
            try (InputStream is = exchange.getRequestBody()) {
                byte[] raw = readBoundedBytes(is, MAX_BODY_BYTES);
                if (raw == null) {
                    drainQuietly(is, MAX_BODY_BYTES * 2L);
                    bodyTooLarge = true;
                    body = null;
                } else {
                    body = new String(raw, StandardCharsets.UTF_8);
                }
            }
            if (bodyTooLarge) {
                exchange.getResponseHeaders().set("Connection", "close");
                sendJson(exchange, 413, jsonRpcError(JsonNull.INSTANCE, -32600, "Request body exceeds max size (" + MAX_BODY_BYTES + " bytes)"), null);
                return;
            }
            if (body.isBlank()) {
                sendJson(exchange, 400, jsonRpcError(JsonNull.INSTANCE, -32700, "Empty JSON-RPC body"), null);
                return;
            }

            JsonElement parsed;
            try {
                parsed = JsonParser.parseString(body);
            } catch (Exception e) {
                sendJson(exchange, 400, jsonRpcError(JsonNull.INSTANCE, -32700, "Parse error: " + e.getMessage()), null);
                return;
            }

            String sessionId = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
            String leaseToken = exchange.getRequestHeaders().getFirst("X-Mcmcp-Lease-Token");
            if (sessionId != null && !sessionId.isBlank()) {
                sessions.computeIfPresent(sessionId, (k, v) -> System.currentTimeMillis());
            }

            if (parsed.isJsonArray()) {
                JsonArray batch = parsed.getAsJsonArray();
                JsonArray responses = new JsonArray();
                for (JsonElement item : batch) {
                    if (item.isJsonObject()) {
                        RpcOutcome out = processRpc(item.getAsJsonObject(), sessionId, leaseToken);
                        if (out.sessionId != null) sessionId = out.sessionId;
                        if (out.response != null) responses.add(out.response);
                    }
                }
                if (responses.isEmpty()) {
                    exchange.sendResponseHeaders(202, -1);
                    exchange.close();
                } else {
                    sendJson(exchange, 200, responses, sessionId);
                }
                return;
            }

            if (!parsed.isJsonObject()) {
                sendJson(exchange, 400, jsonRpcError(JsonNull.INSTANCE, -32600, "Invalid JSON-RPC request"), null);
                return;
            }

            RpcOutcome outcome = processRpc(parsed.getAsJsonObject(), sessionId, leaseToken);
            if (outcome.response == null) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
            } else {
                sendJson(exchange, 200, outcome.response, outcome.sessionId != null ? outcome.sessionId : sessionId);
            }
        } catch (Throwable t) {
            LOGGER.error("[mcmcp] HTTP handler error", t);
            try {
                sendJson(exchange, 500, jsonRpcError(JsonNull.INSTANCE, -32603, "Internal error: " + t.getMessage()), null);
            } catch (IOException ignored) {}
        }
    }

    private record RpcOutcome(JsonObject response, String sessionId) {}

    public boolean hasSession(String sessionId) {
        return sessionId != null && !sessionId.isBlank() && sessions.containsKey(sessionId);
    }

    /**
     * Single centralized tool execution funnel used by BOTH direct tools/call and batch_call sub-calls.
     * Enforces SafetyGuard centralized mutation authorization before invoking any tool handler.
     */
    public JsonElement invokeTool(String toolName, JsonObject args, SafetyGuard.InvocationContext ctx) {
        McpTool tool = tools.get(toolName);
        if (tool == null) {
            List<String> suggestions = suggestToolNames(toolName, 3);
            String hint = suggestions.isEmpty() ? "" : "Did you mean: " + String.join(", ", suggestions) + "?";
            return JsonUtil.errorWithCode("UNKNOWN_TOOL", "Unknown tool: '" + toolName + "'.", hint);
        }
        JsonObject safeArgs = args != null ? args : new JsonObject();
        SafetyGuard.InvocationContext baseCtx = ctx != null ? ctx : SafetyGuard.InvocationContext.EMPTY;
        String effectiveToken = (baseCtx.leaseToken() != null && !baseCtx.leaseToken().isBlank())
                ? baseCtx.leaseToken()
                : JsonUtil.getString(safeArgs, "_leaseToken", "");
        if (effectiveToken != null && effectiveToken.isBlank()) effectiveToken = null;
        SafetyGuard.InvocationContext effectiveCtx = new SafetyGuard.InvocationContext(
                baseCtx.sessionId(), effectiveToken, baseCtx.fromBatch()
        );

        SafetyGuard.AccessLevel accessLevel = tool.classifyAccess(safeArgs);
        SafetyGuard.AuthDecision decision = safetyGuard.authorizeMutation(toolName, accessLevel, effectiveCtx);
        if (!decision.allowed()) {
            JsonObject err = JsonUtil.errorWithCode(decision.errorCode(), decision.errorMessage(), decision.hint());
            err.addProperty("tool", toolName);
            if (decision.fatalLeaseLoss()) {
                err.addProperty("fatalLeaseLoss", true);
            }
            return err;
        }

        SafetyGuard.InvocationContext prevCtx = SafetyGuard.getCurrentContext();
        long prevLeaseId = SafetyGuard.getCurrentLeaseId();
        SafetyGuard.setCurrentContext(effectiveCtx, decision.leaseId());
        try {
            return tool.handler().apply(safeArgs);
        } finally {
            if (baseCtx.fromBatch()) {
                SafetyGuard.setCurrentContext(prevCtx, prevLeaseId);
            } else {
                SafetyGuard.clearCurrentContext();
            }
        }
    }

    private RpcOutcome processRpc(JsonObject req, String existingSessionId, String leaseToken) {
        safetyGuard.recordRequest();
        JsonElement id = req.has("id") ? req.get("id") : null;
        String rpcMethod = JsonUtil.getString(req, "method", "");
        JsonObject params = req.has("params") && req.get("params").isJsonObject()
                ? req.getAsJsonObject("params")
                : new JsonObject();

        // JSON-RPC notifications have no id
        boolean isNotification = (id == null || id.isJsonNull());

        return switch (rpcMethod) {
            case "initialize" -> {
                String requestedProto = JsonUtil.getString(params, "protocolVersion", PROTOCOL_VERSION);
                String negotiated = requestedProto.isBlank() ? PROTOCOL_VERSION : requestedProto;
                pruneSessions();
                String newSessionId = UUID.randomUUID().toString();
                sessions.put(newSessionId, System.currentTimeMillis());

                JsonObject result = new JsonObject();
                result.addProperty("protocolVersion", negotiated);

                JsonObject capabilities = new JsonObject();
                JsonObject toolsCap = new JsonObject();
                toolsCap.addProperty("listChanged", false);
                capabilities.add("tools", toolsCap);
                if (!resources.isEmpty()) {
                    JsonObject resCap = new JsonObject();
                    resCap.addProperty("subscribe", false);
                    resCap.addProperty("listChanged", false);
                    capabilities.add("resources", resCap);
                }
                if (!prompts.isEmpty()) {
                    JsonObject promptsCap = new JsonObject();
                    promptsCap.addProperty("listChanged", false);
                    capabilities.add("prompts", promptsCap);
                }
                result.add("capabilities", capabilities);

                JsonObject serverInfo = new JsonObject();
                serverInfo.addProperty("name", SERVER_NAME);
                serverInfo.addProperty("version", SERVER_VERSION);
                result.add("serverInfo", serverInfo);
                result.addProperty("instructions",
                        "Universal Minecraft 1.21.11 Fabric Client MCP v" + SERVER_VERSION + ". " +
                        "FAST START: Call get_snapshot first (sinceSeq delta mode & includeHud=true). " +
                        "EFFICIENCY: batch_call (max 15/RTT), wait_for (zero-polling), get_hud_context, local_map, move_to(pathfind=true), watch_blocks (tick block diff), screen_ui (mod GUI widgets), list_registry, session_control, record_actions, send_chat(localOnly=true), capture_screenshot(marks=true), query_logs(source='crash_reports'). " +
                        "DIAGNOSIS: diagnose_crash (crash reports/live errors/stacktrace + Mixin blame), query_error_groups (deduped exceptions), capture_thread_dump (freeze watchdog & deadlocks). " +
                        "REFLECTION: inspect_class, inspect_object & inspect_mixins accept Mojang/Yarn/Intermediary names and auto-symbolize Intermediary members. " +
                        McpSkillRegistry.COMPACT_SKILL_INDEX + " " +
                        "SAFETY: readOnlyHint=true tools never mutate state. Press F9 or safety_control(action='stop') for instant kill switch.");

                yield new RpcOutcome(jsonRpcResult(id, result), newSessionId);
            }
            case "notifications/initialized", "notifications/cancelled" -> new RpcOutcome(null, existingSessionId);
            case "ping" -> new RpcOutcome(isNotification ? null : jsonRpcResult(id, new JsonObject()), existingSessionId);
            case "tools/list" -> {
                JsonArray arr = new JsonArray();
                tools.values().stream()
                        .sorted((a, b) -> a.name().compareToIgnoreCase(b.name()))
                        .forEach(t -> arr.add(t.toDescriptor()));
                JsonObject result = new JsonObject();
                result.add("tools", arr);
                yield new RpcOutcome(jsonRpcResult(id, result), existingSessionId);
            }
            case "tools/call" -> {
                String toolName = JsonUtil.getString(params, "name", "");
                JsonObject args = params.has("arguments") && params.get("arguments").isJsonObject()
                        ? params.getAsJsonObject("arguments")
                        : new JsonObject();
                McpTool tool = tools.get(toolName);
                if (tool == null) {
                    List<String> suggestions = suggestToolNames(toolName, 3);
                    String hint = suggestions.isEmpty() ? "" : " Did you mean: " + String.join(", ", suggestions) + "?";
                    yield new RpcOutcome(jsonRpcError(id, -32602, "Unknown tool: '" + toolName + "'." + hint), existingSessionId);
                }

                JsonObject callResult = new JsonObject();
                JsonArray content = new JsonArray();
                JsonObject textBlock = new JsonObject();
                textBlock.addProperty("type", "text");
                try {
                    SafetyGuard.InvocationContext invCtx = new SafetyGuard.InvocationContext(existingSessionId, leaseToken, false);
                    JsonElement data = invokeTool(toolName, args, invCtx);
                    boolean toolError = isToolErrorPayload(data);
                    if (toolError && data.isJsonObject()) {
                        attachAutoHint(toolName, data.getAsJsonObject());
                    }
                    textBlock.addProperty("text", JsonUtil.COMPACT_GSON.toJson(data));
                    content.add(textBlock);
                    callResult.add("content", content);
                    callResult.addProperty("isError", toolError);
                } catch (Throwable t) {
                    LOGGER.warn("[mcmcp] Tool '{}' failed: {}", toolName, t.toString());
                    JsonObject errObj = new JsonObject();
                    errObj.addProperty("ok", false);
                    errObj.addProperty("tool", toolName);
                    errObj.addProperty("error", t.getClass().getSimpleName() + ": " + t.getMessage());
                    attachAutoHint(toolName, errObj);
                    textBlock.addProperty("text", JsonUtil.COMPACT_GSON.toJson(errObj));
                    content.add(textBlock);
                    callResult.add("content", content);
                    callResult.addProperty("isError", true);
                }
                yield new RpcOutcome(jsonRpcResult(id, callResult), existingSessionId);
            }
            case "resources/list" -> {
                JsonArray arr = new JsonArray();
                resources.values().stream()
                        .sorted(Comparator.comparing(McpResource::uri))
                        .forEach(r -> arr.add(r.toDescriptor()));
                JsonObject result = new JsonObject();
                result.add("resources", arr);
                yield new RpcOutcome(jsonRpcResult(id, result), existingSessionId);
            }
            case "resources/read" -> {
                String uri = JsonUtil.getString(params, "uri", "");
                McpResource res = resources.get(uri);
                if (res == null) {
                    yield new RpcOutcome(jsonRpcError(id, -32602, "Unknown resource URI: " + uri + " (available: " + String.join(", ", resources.keySet()) + ")"), existingSessionId);
                }
                try {
                    JsonObject item = new JsonObject();
                    item.addProperty("uri", res.uri());
                    item.addProperty("mimeType", res.mimeType());
                    item.addProperty("text", res.reader().get());
                    JsonArray contents = new JsonArray();
                    contents.add(item);
                    JsonObject result = new JsonObject();
                    result.add("contents", contents);
                    yield new RpcOutcome(jsonRpcResult(id, result), existingSessionId);
                } catch (Throwable t) {
                    yield new RpcOutcome(jsonRpcError(id, -32603, "Failed to read resource '" + uri + "': " + t.getMessage()), existingSessionId);
                }
            }
            case "prompts/list" -> {
                JsonArray arr = new JsonArray();
                prompts.values().stream()
                        .sorted(Comparator.comparing(McpPrompt::name))
                        .forEach(p -> arr.add(p.toDescriptor()));
                JsonObject result = new JsonObject();
                result.add("prompts", arr);
                yield new RpcOutcome(jsonRpcResult(id, result), existingSessionId);
            }
            case "prompts/get" -> {
                String name = JsonUtil.getString(params, "name", "");
                McpPrompt prompt = prompts.get(name);
                if (prompt == null) {
                    yield new RpcOutcome(jsonRpcError(id, -32602, "Unknown prompt: " + name + " (available: " + String.join(", ", prompts.keySet()) + ")"), existingSessionId);
                }
                JsonObject pArgs = params.has("arguments") && params.get("arguments").isJsonObject()
                        ? params.getAsJsonObject("arguments")
                        : new JsonObject();
                try {
                    JsonObject result = new JsonObject();
                    result.addProperty("description", prompt.description());
                    result.add("messages", prompt.messagesBuilder().apply(pArgs));
                    yield new RpcOutcome(jsonRpcResult(id, result), existingSessionId);
                } catch (Throwable t) {
                    yield new RpcOutcome(jsonRpcError(id, -32603, "Failed to render prompt '" + name + "': " + t.getMessage()), existingSessionId);
                }
            }
            default -> new RpcOutcome(
                    isNotification ? null : jsonRpcError(id, -32601, "Method not found: " + rpcMethod),
                    existingSessionId
            );
        };
    }

    public static boolean isToolErrorPayload(JsonElement data) {
        if (data != null && data.isJsonObject()) {
            JsonObject obj = data.getAsJsonObject();
            if (obj.has("ok") && obj.get("ok").isJsonPrimitive() && !obj.get("ok").getAsBoolean()) {
                return true;
            }
        }
        return false;
    }

    public static void attachAutoHint(String toolName, JsonObject errObj) {
        if (errObj == null || errObj.has("hint")) return;
        String msg = JsonUtil.getString(errObj, "error", "").toLowerCase(Locale.ROOT);
        if (msg.contains("not in a world")) {
            errObj.addProperty("hint", "Join a singleplayer world or multiplayer server first, or call get_world_info / inspect_gui / get_status which work on menu screens.");
        } else if (msg.contains("kill switch")) {
            errObj.addProperty("hint", "Emergency kill switch is active. Call safety_control(action='resume') or press F9 in Minecraft to resume.");
        } else if (msg.contains("disabled") && msg.contains("config")) {
            errObj.addProperty("hint", "Enable the required feature flag via safety_control(action='set_flags', ...).");
        } else if (msg.contains("class not found")) {
            errObj.addProperty("hint", "Use a short alias (Minecraft, Gui, GameRenderer, LevelRenderer, ClientLevel, LocalPlayer, Connection, Screen) or Intermediary class name like net.minecraft.class_310.");
        } else if (msg.contains("no screen") || msg.contains("no open")) {
            errObj.addProperty("hint", "No GUI screen is currently open. Call get_snapshot or inspect_gui to check activeScreen.");
        }
    }

    private boolean checkAuth(HttpExchange exchange) {
        if (!config.requireAuth) return true;
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (auth != null && auth.startsWith("Bearer ")) {
            String token = auth.substring("Bearer ".length()).trim();
            if (constantTimeEquals(token, config.authToken)) {
                return true;
            }
        }
        String alt = exchange.getRequestHeaders().getFirst("X-MCP-Token");
        return alt != null && constantTimeEquals(alt.trim(), config.authToken);
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) return false;
        int res = 0;
        for (int i = 0; i < a.length(); i++) {
            res |= a.charAt(i) ^ b.charAt(i);
        }
        return res == 0;
    }

    private void pruneSessions() {
        long now = System.currentTimeMillis();
        List<String> removed = new ArrayList<>();
        sessions.entrySet().removeIf(e -> {
            if ((now - e.getValue()) > SESSION_TTL_MS) {
                removed.add(e.getKey());
                return true;
            }
            return false;
        });
        while (sessions.size() >= MAX_SESSIONS) {
            String oldestKey = null;
            long oldestTs = Long.MAX_VALUE;
            for (Map.Entry<String, Long> e : sessions.entrySet()) {
                if (e.getValue() < oldestTs) {
                    oldestTs = e.getValue();
                    oldestKey = e.getKey();
                }
            }
            if (oldestKey == null) break;
            sessions.remove(oldestKey);
            removed.add(oldestKey);
        }
        for (String sid : removed) {
            safetyGuard.revokeSessionLease(sid, "session_pruned");
        }
    }

    private static long parseContentLength(String header) {
        if (header == null || header.isBlank()) return -1L;
        try {
            return Long.parseLong(header.trim());
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private static void drainQuietly(InputStream is, long maxDrainBytes) {
        if (is == null) return;
        byte[] buf = new byte[8192];
        long drained = 0L;
        try {
            int n;
            while (drained < maxDrainBytes && (n = is.read(buf)) != -1) {
                drained += n;
            }
        } catch (IOException ignored) {
            // Ignore client disconnects during bounded drain
        }
    }

    private static byte[] readBoundedBytes(InputStream is, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = is.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                return null;
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static boolean isLoopbackOriginValid(HttpExchange exchange) {
        return isValidLoopbackOrigin(exchange.getRequestHeaders().getFirst("Origin"));
    }

    public static boolean isValidLoopbackOrigin(String origin) {
        if (origin == null || origin.isBlank()) return true;
        try {
            URI uri = URI.create(origin.trim());
            String scheme = uri.getScheme();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
                return false;
            }
            String host = uri.getHost();
            if (host == null) return false;
            return "127.0.0.1".equals(host)
                    || "localhost".equalsIgnoreCase(host)
                    || "::1".equals(host)
                    || "[::1]".equals(host);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static void addCorsHeaders(HttpExchange exchange, Headers headers) {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        String allowedOrigin = (origin != null && !origin.isBlank() && isValidLoopbackOrigin(origin)) ? origin.trim() : "http://127.0.0.1";
        headers.set("Access-Control-Allow-Origin", allowedOrigin);
        headers.set("Vary", "Origin");
        headers.set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        headers.set("Access-Control-Allow-Headers", "Content-Type, Authorization, X-MCP-Token, Mcp-Session-Id, X-Mcmcp-Lease-Token");
        headers.set("Access-Control-Expose-Headers", "Mcp-Session-Id");
    }

    private static JsonObject jsonRpcResult(JsonElement id, JsonElement result) {
        JsonObject resp = new JsonObject();
        resp.addProperty("jsonrpc", "2.0");
        resp.add("id", id != null ? id : JsonNull.INSTANCE);
        resp.add("result", result);
        return resp;
    }

    private static JsonObject jsonRpcError(JsonElement id, int code, String message) {
        JsonObject resp = new JsonObject();
        resp.addProperty("jsonrpc", "2.0");
        resp.add("id", id != null ? id : JsonNull.INSTANCE);
        JsonObject err = new JsonObject();
        err.addProperty("code", code);
        err.addProperty("message", message);
        resp.add("error", err);
        return resp;
    }

    private static void sendJson(HttpExchange exchange, int status, JsonElement body, String sessionId) throws IOException {
        byte[] bytes = JsonUtil.GSON.toJson(body).getBytes(StandardCharsets.UTF_8);
        Headers h = exchange.getResponseHeaders();
        addCorsHeaders(exchange, h);
        h.set("Content-Type", "application/json; charset=utf-8");
        if (sessionId != null && !sessionId.isBlank()) {
            h.set("Mcp-Session-Id", sessionId);
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void sendText(HttpExchange exchange, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    public static String resolveServerVersion() {
        try {
            var opt = net.fabricmc.loader.api.FabricLoader.getInstance().getModContainer("mcmcp");
            if (opt.isPresent()) {
                String friendly = opt.get().getMetadata().getVersion().getFriendlyString();
                if (friendly != null && !friendly.isBlank() && !"${version}".equals(friendly)) {
                    return friendly;
                }
            }
        } catch (Throwable ignored) {
        }
        return FALLBACK_SERVER_VERSION;
    }
}