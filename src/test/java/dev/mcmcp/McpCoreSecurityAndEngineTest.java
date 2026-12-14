package dev.mcmcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.mcmcp.config.McpConfig;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.SafetyGuard;
import dev.mcmcp.debug.PacketInspector;
import dev.mcmcp.mcp.McpHttpServer;
import dev.mcmcp.mcp.McpTool;
import dev.mcmcp.script.ScriptEngineService;
import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class McpCoreSecurityAndEngineTest {

    @Test
    void loopbackOriginValidationBlocksSubdomainSpoofing() {
        assertTrue(McpHttpServer.isValidLoopbackOrigin(null));
        assertTrue(McpHttpServer.isValidLoopbackOrigin(""));
        assertTrue(McpHttpServer.isValidLoopbackOrigin("http://127.0.0.1"));
        assertTrue(McpHttpServer.isValidLoopbackOrigin("http://127.0.0.1:25580"));
        assertTrue(McpHttpServer.isValidLoopbackOrigin("http://localhost:5173"));
        assertTrue(McpHttpServer.isValidLoopbackOrigin("http://[::1]:8080"));

        assertFalse(McpHttpServer.isValidLoopbackOrigin("http://localhost.evil.com"));
        assertFalse(McpHttpServer.isValidLoopbackOrigin("http://127.0.0.1.attacker.io"));
        assertFalse(McpHttpServer.isValidLoopbackOrigin("https://example.com"));
        assertFalse(McpHttpServer.isValidLoopbackOrigin("javascript:alert(1)"));
        assertFalse(McpHttpServer.isValidLoopbackOrigin("not a valid uri"));
    }

    @Test
    void mcpHttpServerAuthOriginBodyLimitAndRpcDispatch() throws Exception {
        int port;
        try (ServerSocket ss = new ServerSocket(0)) {
            port = ss.getLocalPort();
        }

        McpConfig cfg = new McpConfig();
        cfg.host = "127.0.0.1";
        cfg.port = port;
        cfg.requireAuth = true;
        cfg.authToken = "test_secret_token_123";

        SafetyGuard guard = new SafetyGuard();
        McpHttpServer server = new McpHttpServer(cfg, guard);
        server.registerTool(new McpTool(
                "echo_tool",
                "Echo test tool",
                JsonUtil.schema(Map.of("msg", JsonUtil.prop("string", "Message"))),
                args -> {
                    String msg = JsonUtil.getString(args, "msg", "");
                    if ("fail_world".equals(msg)) {
                        return JsonUtil.error("Not in a world");
                    }
                    JsonObject o = new JsonObject();
                    o.addProperty("echo", msg);
                    return o;
                },
                McpTool.Annotations.READ_ONLY
        ));
        server.registerResource(new McpHttpServer.McpResource(
                "minecraft://test",
                "Test Resource",
                "Test resource description",
                "application/json",
                () -> "{\"ok\":true}"
        ));
        server.registerPrompt(new McpHttpServer.McpPrompt(
                "test_prompt",
                "Test prompt description",
                new com.google.gson.JsonArray(),
                pArgs -> {
                    com.google.gson.JsonArray msgs = new com.google.gson.JsonArray();
                    JsonObject m = new JsonObject();
                    m.addProperty("role", "user");
                    JsonObject c = new JsonObject();
                    c.addProperty("type", "text");
                    c.addProperty("text", "hello prompt");
                    m.add("content", c);
                    msgs.add(m);
                    return msgs;
                }
        ));
        server.start();

        HttpClient client = HttpClient.newHttpClient();
        URI uri = URI.create("http://127.0.0.1:" + port + "/mcp");
        try {
            // 1. Spoofed origin -> 403
            HttpResponse<String> spoofRes = client.send(
                    HttpRequest.newBuilder(uri)
                            .header("Origin", "http://localhost.evil.com")
                            .header("Authorization", "Bearer " + cfg.authToken)
                            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(403, spoofRes.statusCode());

            // 2. Missing auth -> 401
            HttpResponse<String> unauthRes = client.send(
                    HttpRequest.newBuilder(uri)
                            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(401, unauthRes.statusCode());

            // 3. Valid initialize + dynamic localhost CORS echo
            HttpResponse<String> initRes = client.send(
                    HttpRequest.newBuilder(uri)
                            .header("Origin", "http://localhost:5173")
                            .header("Authorization", "Bearer " + cfg.authToken)
                            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, initRes.statusCode());
            assertEquals("http://localhost:5173", initRes.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
            assertTrue(initRes.headers().firstValue("Mcp-Session-Id").isPresent());
            JsonObject initJson = JsonParser.parseString(initRes.body()).getAsJsonObject();
            JsonObject initResult = initJson.getAsJsonObject("result");
            assertEquals("1.2.0", initResult.getAsJsonObject("serverInfo").get("version").getAsString());
            assertTrue(initResult.has("instructions") && initResult.get("instructions").getAsString().contains("get_snapshot"));
            assertTrue(initResult.getAsJsonObject("capabilities").has("resources"));
            assertTrue(initResult.getAsJsonObject("capabilities").has("prompts"));

            // 3b. tools/list exposes annotations
            HttpResponse<String> listRes = client.send(
                    HttpRequest.newBuilder(uri)
                            .header("Authorization", "Bearer " + cfg.authToken)
                            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"tools/list\",\"params\":{}}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, listRes.statusCode());
            assertTrue(listRes.body().contains("readOnlyHint"));

            // 3c. resources/list, resources/read, prompts/list, prompts/get
            HttpResponse<String> resRead = client.send(
                    HttpRequest.newBuilder(uri)
                            .header("Authorization", "Bearer " + cfg.authToken)
                            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"resources/read\",\"params\":{\"uri\":\"minecraft://test\"}}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, resRead.statusCode());
            assertTrue(resRead.body().contains("minecraft://test"));

            HttpResponse<String> promptGet = client.send(
                    HttpRequest.newBuilder(uri)
                            .header("Authorization", "Bearer " + cfg.authToken)
                            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":13,\"method\":\"prompts/get\",\"params\":{\"name\":\"test_prompt\",\"arguments\":{}}}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, promptGet.statusCode());
            assertTrue(promptGet.body().contains("hello prompt"));

            // 3d. Unknown tool fuzzy suggestion + auto-hint on isError
            HttpResponse<String> typoRes = client.send(
                    HttpRequest.newBuilder(uri)
                            .header("Authorization", "Bearer " + cfg.authToken)
                            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":14,\"method\":\"tools/call\",\"params\":{\"name\":\"echo_tol\",\"arguments\":{}}}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, typoRes.statusCode());
            assertTrue(typoRes.body().contains("Did you mean: echo_tool"));

            HttpResponse<String> errHintRes = client.send(
                    HttpRequest.newBuilder(uri)
                            .header("Authorization", "Bearer " + cfg.authToken)
                            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":15,\"method\":\"tools/call\",\"params\":{\"name\":\"echo_tool\",\"arguments\":{\"msg\":\"fail_world\"}}}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, errHintRes.statusCode());
            JsonObject errCallResult = JsonParser.parseString(errHintRes.body()).getAsJsonObject().getAsJsonObject("result");
            assertTrue(errCallResult.get("isError").getAsBoolean());
            assertTrue(errHintRes.body().contains("hint"));

            // 4. Valid tools/call
            HttpResponse<String> callRes = client.send(
                    HttpRequest.newBuilder(uri)
                            .header("Authorization", "Bearer " + cfg.authToken)
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"echo_tool\",\"arguments\":{\"msg\":\"hello\"}}}"
                            ))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, callRes.statusCode());
            assertTrue(callRes.body().contains("hello"));

            // 5. Oversized body (> 2MB) -> 413
            String bigPayload = "a".repeat(McpHttpServer.MAX_BODY_BYTES + 128);
            HttpResponse<String> bigRes = client.send(
                    HttpRequest.newBuilder(uri)
                            .header("Authorization", "Bearer " + cfg.authToken)
                            .POST(HttpRequest.BodyPublishers.ofString(bigPayload))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(413, bigRes.statusCode());
        } finally {
            server.stop();
        }
    }

    @Test
    void packetInspectorDefaultsToZeroReflectionFieldCapture() {
        PacketInspector inspector = new PacketInspector(500);
        assertTrue(inspector.isCaptureEnabled());
        assertFalse(inspector.isCaptureFieldsEnabled(), "Field reflection capture should be disabled by default for hot-path performance");

        inspector.setCaptureFields(true);
        assertTrue(inspector.isCaptureFieldsEnabled());
    }

    @Test
    void rhinoSandboxBlocksDangerousClassesAndAbortsInfiniteLoops() {
        assertFalse(ScriptEngineService.isClassAllowed("java.lang.Runtime"));
        assertFalse(ScriptEngineService.isClassAllowed("java.lang.ProcessBuilder"));
        assertFalse(ScriptEngineService.isClassAllowed("java.lang.Class"));
        assertFalse(ScriptEngineService.isClassAllowed("java.lang.ClassLoader"));
        assertFalse(ScriptEngineService.isClassAllowed("java.lang.reflect.Method"));
        assertFalse(ScriptEngineService.isClassAllowed("java.nio.file.Files"));
        assertFalse(ScriptEngineService.isClassAllowed("org.spongepowered.asm.mixin.Mixins"));
        assertTrue(ScriptEngineService.isClassAllowed("java.lang.String"));

        McpConfig cfg = new McpConfig();
        SafetyGuard guard = new SafetyGuard();
        ScriptEngineService engine = new ScriptEngineService(
                cfg, null, guard, null, null, null, null, null, null, null, null
        );

        // Basic eval + console capture
        JsonObject ok = engine.evaluateIsolated("console.log('ping'); return 6 * 7;", 1000, 100_000);
        assertEquals(42, ok.get("result").getAsInt());
        assertEquals("ping", ok.getAsJsonArray("console").get(0).getAsString());

        // Watchdog kills infinite loop
        SecurityException loopEx = assertThrows(
                SecurityException.class,
                () -> engine.evaluateIsolated("while (true) {}", 500, 50_000)
        );
        assertTrue(loopEx.getMessage().contains("Script aborted"));

        // Persistent script registration, list, stop, and kill-switch enforcement
        JsonObject reg = engine.registerPersistentScript("watch_pos", "tick", "return ctx.tick;", 20, "", 15);
        assertTrue(reg.get("ok").getAsBoolean());
        assertEquals(1, engine.getPersistentScriptCount());
        assertEquals(1, engine.listPersistentScripts().get("count").getAsInt());

        assertTrue(engine.stopPersistentScript("watch_pos").get("removed").getAsBoolean());
        assertEquals(0, engine.getPersistentScriptCount());

        guard.emergencyStopAll();
        assertThrows(
                IllegalStateException.class,
                () -> engine.registerPersistentScript("blocked", "tick", "return 1;", 20, "", 15)
        );
    }
}