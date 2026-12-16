package dev.mcmcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.mcmcp.action.ActionSimulator;
import dev.mcmcp.action.LocalPathfinder;
import dev.mcmcp.config.McpConfig;
import dev.mcmcp.core.EventWaiter;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.SafetyGuard;
import dev.mcmcp.debug.PacketInspector;
import dev.mcmcp.debug.SymbolResolver;
import dev.mcmcp.mcp.McpHttpServer;
import dev.mcmcp.mcp.McpSkillRegistry;
import dev.mcmcp.mcp.McpTool;
import dev.mcmcp.scan.HudContextScanner;
import dev.mcmcp.scan.WorldScanner;
import dev.mcmcp.script.ScriptEngineService;
import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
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
        cfg.writeDiscoveryFile = false;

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
            assertEquals(McpHttpServer.resolveServerVersion(), initResult.getAsJsonObject("serverInfo").get("version").getAsString());
            assertTrue(initResult.has("instructions") && initResult.get("instructions").getAsString().contains("get_snapshot"));
            assertTrue(initResult.get("instructions").getAsString().contains("diagnose_crash"));
            assertTrue(initResult.get("instructions").getAsString().contains("minecraft://skills"));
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

    @Test
    void symbolResolverTranslatesCoreAndTinyV2Mappings() throws Exception {
        Path tmp = Files.createTempFile("mcmcp_map_", ".tiny");
        try {
            Files.writeString(tmp, "tiny\t2\t0\tintermediary\tnamed\n" +
                    "c\tnet/minecraft/class_9999\tnet/minecraft/client/TestCustomScreen\n" +
                    "\tf\tI\tfield_9999\tcustomCounter\n");
            SymbolResolver resolver = new SymbolResolver(tmp);
            assertEquals("net.minecraft.client.Minecraft", resolver.toReadable("net.minecraft.class_310"));
            assertEquals("net.minecraft.class_3255 (PackResources)", resolver.annotateLogger("net.minecraft.class_3255"));
            assertEquals("net.minecraft.client.TestCustomScreen", resolver.toReadable("net.minecraft.class_9999"));
            assertEquals("customCounter", resolver.toReadable("field_9999"));
            assertEquals("net.minecraft.class_310", resolver.toIntermediary("net.minecraft.client.Minecraft"));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Test
    void localPathfinderRoutesAroundWallsAndAvoidsHazards() {
        // Flat floor at y=63, wall at x=2 (z=-2..2), lava hazard at (2,64,3)
        LocalPathfinder.GridAccess grid = new LocalPathfinder.GridAccess() {
            @Override
            public boolean isSolid(int x, int y, int z) {
                if (y <= 63) return true;
                if (x == 2 && z >= -2 && z <= 2 && (y == 64 || y == 65)) return true;
                return false;
            }
            @Override
            public boolean isHazard(int x, int y, int z) {
                return x == 2 && y == 64 && z == 3;
            }
        };

        LocalPathfinder.PathResult res = LocalPathfinder.findPath(
                grid,
                new LocalPathfinder.NodePos(0, 64, 0),
                new LocalPathfinder.NodePos(4, 64, 0),
                16, 1500
        );
        assertTrue(res.found(), "A* should route around wall & hazard");
        assertFalse(res.waypoints().isEmpty());
        for (LocalPathfinder.NodePos wp : res.waypoints()) {
            assertFalse(grid.isHazard(wp.x(), wp.y(), wp.z()), "Path must not step on hazard");
        }

        JsonObject map = LocalPathfinder.buildLocalMap(grid, 0, 64, 0, 4);
        assertTrue(map.get("ok").getAsBoolean());
        assertEquals(9, map.getAsJsonArray("grid").size());
        assertTrue(map.get("hazardCells").getAsInt() >= 1);
        assertTrue(map.getAsJsonArray("grid").get(4).getAsString().charAt(4) == 'P');
    }

    @Test
    void snapshotDeltaReturnsOnlyChangedKeys() {
        WorldScanner scanner = new WorldScanner(null);
        JsonObject s1 = new JsonObject();
        s1.addProperty("ok", true);
        s1.addProperty("fps", 60);
        s1.addProperty("dimension", "minecraft:overworld");

        JsonObject r1 = scanner.applySnapshotDelta(s1, 0L);
        assertFalse(r1.get("delta").getAsBoolean());
        long seq1 = r1.get("seq").getAsLong();

        JsonObject s2 = new JsonObject();
        s2.addProperty("ok", true);
        s2.addProperty("fps", 144);
        s2.addProperty("dimension", "minecraft:overworld");

        JsonObject r2 = scanner.applySnapshotDelta(s2, seq1);
        assertTrue(r2.get("delta").getAsBoolean());
        assertEquals(seq1, r2.get("sinceSeq").getAsLong());
        assertEquals(144, r2.getAsJsonObject("changed").get("fps").getAsInt());
        assertFalse(r2.getAsJsonObject("changed").has("dimension"));
        JsonArray unchanged = r2.getAsJsonArray("unchangedKeys");
        assertTrue(unchanged.toString().contains("dimension"));
    }

    @Test
    void hudContextSanitizesLegacyFormattingAndEventWaiterMatchesChat() {
        assertEquals("Balance: $50,000", HudContextScanner.sanitizeText("§a§lBalance:  §e$50,000\n"));

        SafetyGuard guard = new SafetyGuard();
        HudContextScanner hud = new HudContextScanner(null, 50);
        PacketInspector packets = new PacketInspector(200);
        EventWaiter waiter = new EventWaiter(null, guard, hud, packets, null);

        Thread.ofVirtual().start(() -> {
            try { Thread.sleep(60); } catch (InterruptedException ignored) {}
            hud.recordChat("game", "§6[Server] §aWarp teleport complete!");
        });

        JsonObject args = new JsonObject();
        args.addProperty("event", "chat_match");
        args.addProperty("filter", "teleport complete");
        args.addProperty("timeoutMs", 2000);
        JsonObject waited = waiter.waitFor(args);
        assertTrue(waited.get("ok").getAsBoolean());
        assertTrue(waited.get("matched").getAsBoolean());
        assertTrue(waited.getAsJsonObject("data").get("text").getAsString().contains("Warp teleport complete!"));
    }

    @Test
    void skillRegistryRegistersTwoTierProgressiveDisclosureResources() throws Exception {
        int port;
        try (ServerSocket ss = new ServerSocket(0)) {
            port = ss.getLocalPort();
        }
        McpConfig cfg = new McpConfig();
        cfg.host = "127.0.0.1";
        cfg.port = port;
        cfg.requireAuth = false;
        McpHttpServer server = new McpHttpServer(cfg, new SafetyGuard());
        McpSkillRegistry.registerAll(server);
        server.start();
        try {
            HttpClient client = HttpClient.newHttpClient();
            URI uri = URI.create("http://127.0.0.1:" + port + "/mcp");
            HttpResponse<String> idxRes = client.send(
                    HttpRequest.newBuilder(uri)
                            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"resources/read\",\"params\":{\"uri\":\"minecraft://skills\"}}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, idxRes.statusCode());
            assertTrue(idxRes.body().contains("minecraft://skills/multiplayer-mod-dev"));

            HttpResponse<String> skillRes = client.send(
                    HttpRequest.newBuilder(uri)
                            .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"resources/read\",\"params\":{\"uri\":\"minecraft://skills/server-gui\"}}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertEquals(200, skillRes.statusCode());
            assertTrue(skillRes.body().contains("get_hud_context"));
        } finally {
            server.stop();
        }
    }

    @Test
    void smoothAngleStepRespectsMaxTurnPerTick() {
        float next = ActionSimulator.stepAngleToward(170.0f, -170.0f, 10.0f);
        assertEquals(180.0f, next, 0.01f);
        float exact = ActionSimulator.stepAngleToward(10.0f, 22.0f, 25.0f);
        assertEquals(22.0f, exact, 0.01f);
    }

    @Test
    void eventWaiterSinceSeqEliminatesChatAndPacketRaceCondition() {
        SafetyGuard guard = new SafetyGuard();
        HudContextScanner hud = new HudContextScanner(null, 50);
        PacketInspector packets = new PacketInspector(200, false);
        EventWaiter waiter = new EventWaiter(null, guard, hud, packets, null);

        long seqBefore = hud.getLatestChatSeq();
        hud.recordChat("game", "§a[AkumaMC] Teleported to farm!");
        assertTrue(hud.getLatestChatSeq() > seqBefore);

        // Even though message arrived BEFORE wait_for was called, sinceSeq finds it immediately in buffer
        JsonObject chatArgs = new JsonObject();
        chatArgs.addProperty("event", "chat_match");
        chatArgs.addProperty("filter", "Teleported to farm");
        chatArgs.addProperty("sinceSeq", seqBefore);
        chatArgs.addProperty("timeoutMs", 500);

        JsonObject chatRes = waiter.waitFor(chatArgs);
        assertTrue(chatRes.get("matched").getAsBoolean());
        assertTrue(chatRes.get("fromBuffer").getAsBoolean());
        assertTrue(chatRes.getAsJsonObject("data").get("text").getAsString().contains("Teleported to farm"));

        // Using latest seq skips already-seen message and times out cleanly
        JsonObject afterArgs = new JsonObject();
        afterArgs.addProperty("event", "chat_match");
        afterArgs.addProperty("filter", "Teleported to farm");
        afterArgs.addProperty("sinceSeq", hud.getLatestChatSeq());
        afterArgs.addProperty("timeoutMs", 150);
        JsonObject afterRes = waiter.waitFor(afterArgs);
        assertFalse(afterRes.get("matched").getAsBoolean());
        assertTrue(afterRes.get("timedOut").getAsBoolean());
    }

    @Test
    void localPathfinderDiagonalAndTallBarrierFenceRespect() {
        // Flat floor y=63, fence wall across x=3 from z=-3..3 except gap at z=4
        LocalPathfinder.GridAccess grid = new LocalPathfinder.GridAccess() {
            @Override
            public boolean isSolid(int x, int y, int z) {
                if (y == 63) return true;
                return x == 3 && y == 64 && z >= -3 && z <= 3;
            }

            @Override
            public boolean isTallBarrier(int x, int y, int z) {
                return x == 3 && y == 64 && z >= -3 && z <= 3;
            }

            @Override
            public boolean isHazard(int x, int y, int z) {
                return false;
            }
        };

        LocalPathfinder.PathResult res = LocalPathfinder.findPath(
                grid,
                new LocalPathfinder.NodePos(0, 64, 0),
                new LocalPathfinder.NodePos(6, 64, 0),
                16,
                1000
        );
        assertTrue(res.found(), "Should route around fence barrier via gap");
        // Verify no waypoint lands on top of the 1.5-tall fence (x=3, y=65)
        for (LocalPathfinder.NodePos wp : res.waypoints()) {
            assertFalse(wp.x() == 3 && wp.y() == 65 && wp.z() >= -3 && wp.z() <= 3,
                    "Path must not attempt to jump onto tall fence barrier");
        }

        // Diagonal open floor should reach (4, 64, 4) in very few waypoints
        LocalPathfinder.GridAccess open = new LocalPathfinder.GridAccess() {
            @Override public boolean isSolid(int x, int y, int z) { return y == 63; }
            @Override public boolean isHazard(int x, int y, int z) { return false; }
        };
        LocalPathfinder.PathResult diag = LocalPathfinder.findPath(
                open,
                new LocalPathfinder.NodePos(0, 64, 0),
                new LocalPathfinder.NodePos(5, 64, 5),
                12,
                500
        );
        assertTrue(diag.found());
        assertTrue(diag.waypoints().size() <= 3, "Diagonal straight line should simplify to <=3 waypoints");
    }

    @Test
    void symbolResolverQualifiedMemberLookupFromTinyV2() throws Exception {
        Path tmp = Files.createTempFile("mcmcp_map_", ".tiny");
        try {
            Files.writeString(tmp, "tiny\t2\t0\tintermediary\tnamed\n"
                    + "c\tnet/minecraft/class_329\tnet/minecraft/client/gui/Gui\n"
                    + "\tf\t_\tfield_2023\ttitleTime\n"
                    + "\tm\t_\tmethod_1753\trender\n");
            SymbolResolver resolver = new SymbolResolver(tmp);
            assertEquals("titleTime", resolver.toReadableMember("net.minecraft.class_329", "field_2023"));
            assertEquals("render", resolver.toReadableMember("net.minecraft.class_329", "method_1753"));
            assertNull(resolver.toReadableMember("net.minecraft.class_329", "alreadyReadable"));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}