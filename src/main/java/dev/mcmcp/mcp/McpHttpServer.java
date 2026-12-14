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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class McpHttpServer {
    private static final Logger LOGGER = LoggerFactory.getLogger("mcmcp");
    private static final String PROTOCOL_VERSION = "2025-03-26";
    private static final String SERVER_NAME = "minecraft-universal-mcp";
    private static final String SERVER_VERSION = "1.0.0";

    private final McpConfig config;
    private final SafetyGuard safetyGuard;
    private final Map<String, McpTool> tools = new ConcurrentHashMap<>();
    private final Map<String, Long> sessions = new ConcurrentHashMap<>();

    private HttpServer server;
    private ExecutorService executor;
    private volatile boolean running;

    public McpHttpServer(McpConfig config, SafetyGuard safetyGuard) {
        this.config = config;
        this.safetyGuard = safetyGuard;
    }

    public void registerTool(McpTool tool) {
        tools.put(tool.name(), tool);
    }

    public int getToolCount() {
        return tools.size();
    }

    public boolean isRunning() {
        return running;
    }

    public String getEndpointUrl() {
        return "http://" + config.host + ":" + config.port + "/mcp";
    }

    public synchronized void start() throws IOException {
        if (running) return;
        InetSocketAddress addr = new InetSocketAddress(config.host, config.port);
        server = HttpServer.create(addr, 32);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);

        server.createContext("/mcp", this::handleMcp);
        server.createContext("/health", this::handleHealth);

        server.start();
        running = true;
        LOGGER.info("[mcmcp] Embedded MCP HTTP server listening on {} ({} tools registered)", getEndpointUrl(), tools.size());
    }

    public synchronized void stop() {
        running = false;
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
                addCorsHeaders(exchange.getResponseHeaders());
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
                if (sid != null) sessions.remove(sid);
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

            String body;
            try (InputStream is = exchange.getRequestBody()) {
                body = new String(is.readAllBytes(), StandardCharsets.UTF_8);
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

            if (parsed.isJsonArray()) {
                JsonArray batch = parsed.getAsJsonArray();
                JsonArray responses = new JsonArray();
                for (JsonElement item : batch) {
                    if (item.isJsonObject()) {
                        RpcOutcome out = processRpc(item.getAsJsonObject(), sessionId);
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

            RpcOutcome outcome = processRpc(parsed.getAsJsonObject(), sessionId);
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

    private RpcOutcome processRpc(JsonObject req, String existingSessionId) {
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
                String newSessionId = UUID.randomUUID().toString();
                sessions.put(newSessionId, System.currentTimeMillis());

                JsonObject result = new JsonObject();
                result.addProperty("protocolVersion", negotiated);

                JsonObject capabilities = new JsonObject();
                JsonObject toolsCap = new JsonObject();
                toolsCap.addProperty("listChanged", false);
                capabilities.add("tools", toolsCap);
                result.add("capabilities", capabilities);

                JsonObject serverInfo = new JsonObject();
                serverInfo.addProperty("name", SERVER_NAME);
                serverInfo.addProperty("version", SERVER_VERSION);
                result.add("serverInfo", serverInfo);
                result.addProperty("instructions",
                        "Universal Minecraft 1.21.11 Fabric Client MCP. Use scan_* for world/entity/block/GUI state, " +
                        "debug_* / inspect_object / get_packets / tail_logs / get_events / get_metrics for deep debugging, " +
                        "overlay_* for 3D/HUD visuals, sim_* / gui_action for client control, and script_* for live JS scripting.");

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
                    yield new RpcOutcome(jsonRpcError(id, -32602, "Unknown tool: " + toolName), existingSessionId);
                }

                JsonObject callResult = new JsonObject();
                JsonArray content = new JsonArray();
                JsonObject textBlock = new JsonObject();
                textBlock.addProperty("type", "text");
                try {
                    JsonElement data = tool.handler().apply(args);
                    textBlock.addProperty("text", JsonUtil.GSON.toJson(data));
                    content.add(textBlock);
                    callResult.add("content", content);
                    callResult.addProperty("isError", false);
                } catch (Throwable t) {
                    LOGGER.warn("[mcmcp] Tool '{}' failed: {}", toolName, t.toString());
                    JsonObject errObj = new JsonObject();
                    errObj.addProperty("ok", false);
                    errObj.addProperty("tool", toolName);
                    errObj.addProperty("error", t.getClass().getSimpleName() + ": " + t.getMessage());
                    textBlock.addProperty("text", JsonUtil.GSON.toJson(errObj));
                    content.add(textBlock);
                    callResult.add("content", content);
                    callResult.addProperty("isError", true);
                }
                yield new RpcOutcome(jsonRpcResult(id, callResult), existingSessionId);
            }
            case "resources/list" -> {
                JsonObject result = new JsonObject();
                result.add("resources", new JsonArray());
                yield new RpcOutcome(jsonRpcResult(id, result), existingSessionId);
            }
            case "prompts/list" -> {
                JsonObject result = new JsonObject();
                result.add("prompts", new JsonArray());
                yield new RpcOutcome(jsonRpcResult(id, result), existingSessionId);
            }
            default -> new RpcOutcome(
                    isNotification ? null : jsonRpcError(id, -32601, "Method not found: " + rpcMethod),
                    existingSessionId
            );
        };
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

    private static boolean isLoopbackOriginValid(HttpExchange exchange) {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin == null || origin.isBlank()) return true;
        return origin.startsWith("http://127.0.0.1")
                || origin.startsWith("http://localhost")
                || origin.startsWith("http://[::1]");
    }

    private static void addCorsHeaders(Headers headers) {
        headers.set("Access-Control-Allow-Origin", "http://127.0.0.1");
        headers.set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        headers.set("Access-Control-Allow-Headers", "Content-Type, Authorization, X-MCP-Token, Mcp-Session-Id");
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
        addCorsHeaders(h);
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
}