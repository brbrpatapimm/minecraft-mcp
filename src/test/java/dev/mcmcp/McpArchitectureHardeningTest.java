package dev.mcmcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.mcmcp.action.ActionRecorder;
import dev.mcmcp.action.ActionSimulator;
import dev.mcmcp.config.McpConfig;
import dev.mcmcp.core.BufferIntegrity;
import dev.mcmcp.core.EventWaiter;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.MainThreadDispatcher;
import dev.mcmcp.core.SafetyGuard;
import dev.mcmcp.debug.LogCaptureAppender;
import dev.mcmcp.debug.PacketInspector;
import dev.mcmcp.mcp.McpHttpServer;
import dev.mcmcp.mcp.McpTool;
import dev.mcmcp.scan.HudContextScanner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class McpArchitectureHardeningTest {

    @AfterEach
    void cleanupStatics() {
        ActionSimulator.clearAllVirtualInputsForTest();
        SafetyGuard.clearCurrentContext();
    }

    @Test
    void phase1A_centralizedMutationGateLeaseLifecycleAndBatchEnforcement() throws Exception {
        AtomicLong fakeNano = new AtomicLong(1_000_000_000L);
        SafetyGuard guard = new SafetyGuard(fakeNano::get);

        int port;
        try (ServerSocket ss = new ServerSocket(0)) {
            port = ss.getLocalPort();
        }
        McpConfig cfg = new McpConfig();
        cfg.host = "127.0.0.1";
        cfg.port = port;
        cfg.requireAuth = true;
        cfg.authToken = "hardening_token";
        cfg.writeDiscoveryFile = false;

        McpHttpServer server = new McpHttpServer(cfg, guard);
        AtomicInteger mutatingExecutions = new AtomicInteger(0);

        server.registerTool(new McpTool(
                "ping_ro",
                "Read-only probe",
                JsonUtil.schema(Map.of()),
                args -> JsonUtil.ok("pong"),
                McpTool.Annotations.READ_ONLY
        ));
        server.registerTool(new McpTool(
                "mutate_op",
                "Mutating test tool",
                JsonUtil.schema(Map.of()),
                args -> {
                    int n = mutatingExecutions.incrementAndGet();
                    JsonObject o = JsonUtil.ok("mutated");
                    o.addProperty("count", n);
                    o.addProperty("leaseId", SafetyGuard.getCurrentLeaseId());
                    return o;
                },
                McpTool.Annotations.WORLD_ACTION
        ));
        server.registerTool(new McpTool(
                "safety_control",
                "Lease & kill switch control",
                JsonUtil.schema(Map.of("action", JsonUtil.prop("string", "action"))),
                args -> {
                    String act = JsonUtil.getString(args, "action", "status");
                    SafetyGuard.InvocationContext ctx = SafetyGuard.getCurrentContext();
                    String tok = JsonUtil.getString(args, "leaseToken", "");
                    if (tok.isBlank() && ctx.leaseToken() != null) tok = ctx.leaseToken();
                    return switch (act) {
                        case "acquire_lease" -> guard.acquireLease(ctx.sessionId(), JsonUtil.getLong(args, "ttlMs", 5_000L));
                        case "renew_lease" -> guard.renewLease(ctx.sessionId(), tok, null);
                        case "release_lease" -> guard.releaseLease(ctx.sessionId(), tok);
                        case "stop" -> {
                            guard.emergencyStopAll();
                            yield JsonUtil.ok("stopped");
                        }
                        case "resume" -> {
                            guard.resume();
                            yield JsonUtil.ok("resumed");
                        }
                        default -> JsonUtil.ok("status");
                    };
                },
                McpTool.Annotations.LOCAL_STATE,
                args -> switch (JsonUtil.getString(args, "action", "status")) {
                    case "status" -> SafetyGuard.AccessLevel.READ_ONLY;
                    case "stop" -> SafetyGuard.AccessLevel.EMERGENCY_STOP;
                    case "resume" -> SafetyGuard.AccessLevel.SAFETY_RESUME;
                    case "acquire_lease", "renew_lease", "release_lease" -> SafetyGuard.AccessLevel.LEASE_CONTROL;
                    default -> SafetyGuard.AccessLevel.MUTATING;
                }
        ));
        server.registerTool(new McpTool(
                "batch_call",
                "Batch dispatcher through centralized funnel",
                JsonUtil.schema(Map.of("calls", JsonUtil.prop("array", "calls"))),
                args -> {
                    JsonArray calls = args.getAsJsonArray("calls");
                    JsonArray results = new JsonArray();
                    SafetyGuard.InvocationContext parentCtx = SafetyGuard.getCurrentContext();
                    for (JsonElement el : calls) {
                        JsonObject item = el.getAsJsonObject();
                        String name = JsonUtil.getString(item, "name", "");
                        JsonObject subArgs = item.has("arguments") ? item.getAsJsonObject("arguments") : new JsonObject();
                        JsonElement out = server.invokeTool(name, subArgs, new SafetyGuard.InvocationContext(
                                parentCtx.sessionId(), parentCtx.leaseToken(), true
                        ));
                        results.add(out);
                    }
                    JsonObject res = new JsonObject();
                    res.addProperty("ok", true);
                    res.add("results", results);
                    return res;
                },
                McpTool.Annotations.READ_ONLY
        ));

        server.start();
        URI uri = URI.create("http://127.0.0.1:" + port + "/mcp");
        try (HttpClient http = HttpClient.newHttpClient()) {
            String sessionA = initSession(http, uri, cfg.authToken);
            String sessionB = initSession(http, uri, cfg.authToken);

            // 1. Session A acquires exclusive lease (5s TTL)
            JsonObject acq = callToolHttp(http, uri, cfg.authToken, sessionA, null, "safety_control",
                    Map.of("action", "acquire_lease", "ttlMs", 5000));
            assertTrue(acq.get("ok").getAsBoolean());
            String tokenA = acq.get("leaseToken").getAsString();
            long leaseIdA = acq.get("leaseId").getAsLong();
            assertTrue(leaseIdA > 0);

            // 2. Session B cannot acquire lease while A holds it
            JsonObject conflict = callToolHttp(http, uri, cfg.authToken, sessionB, null, "safety_control",
                    Map.of("action", "acquire_lease", "ttlMs", 5000));
            assertFalse(conflict.get("ok").getAsBoolean());
            assertEquals("CLIENT_BUSY_TEST_LEASE", conflict.get("errorCode").getAsString());

            // 3. Session B cannot smuggle mutating tool via batch_call, but read-only succeeds
            JsonObject smugglePayload = JsonParser.parseString(
                    "{\"calls\":[{\"name\":\"ping_ro\",\"arguments\":{}},{\"name\":\"mutate_op\",\"arguments\":{}}]}"
            ).getAsJsonObject();
            JsonObject smuggleRes = callToolRawArgs(http, uri, cfg.authToken, sessionB, null, "batch_call", smugglePayload);
            JsonArray subResults = smuggleRes.getAsJsonArray("results");
            assertTrue(subResults.get(0).getAsJsonObject().get("ok").getAsBoolean());
            JsonObject blockedSub = subResults.get(1).getAsJsonObject();
            assertFalse(blockedSub.get("ok").getAsBoolean());
            assertEquals("CLIENT_BUSY_TEST_LEASE", blockedSub.get("errorCode").getAsString());
            assertEquals(0, mutatingExecutions.get());

            // 4. Session A with X-Mcmcp-Lease-Token succeeds via direct call and batch_call
            JsonObject okMut = callToolHttp(http, uri, cfg.authToken, sessionA, tokenA, "mutate_op", Map.of());
            assertTrue(okMut.get("ok").getAsBoolean());
            assertEquals(leaseIdA, okMut.get("leaseId").getAsLong());
            assertEquals(1, mutatingExecutions.get());

            // 5. Advance fake clock past 5s TTL -> hard fence rejects A's stale token with LEASE_EXPIRED + fatalLeaseLoss
            fakeNano.addAndGet(6_000_000_000L);
            JsonObject expiredMut = callToolHttp(http, uri, cfg.authToken, sessionA, tokenA, "mutate_op", Map.of());
            assertFalse(expiredMut.get("ok").getAsBoolean());
            assertEquals("LEASE_EXPIRED", expiredMut.get("errorCode").getAsString());
            assertTrue(expiredMut.get("fatalLeaseLoss").getAsBoolean());
            assertEquals(1, mutatingExecutions.get());

            // 6. Kill switch blocks mutating calls with KILL_SWITCH_ACTIVE
            callToolHttp(http, uri, cfg.authToken, sessionA, null, "safety_control", Map.of("action", "stop"));
            JsonObject ksBlocked = callToolHttp(http, uri, cfg.authToken, sessionA, null, "mutate_op", Map.of());
            assertFalse(ksBlocked.get("ok").getAsBoolean());
            assertEquals("KILL_SWITCH_ACTIVE", ksBlocked.get("errorCode").getAsString());
        } finally {
            server.stop();
        }
    }

    @Test
    void phase1B_bufferIntegrityEpochAndGapPropagation() {
        // PacketInspector eviction + clear epoch bump
        PacketInspector packets = new PacketInspector(200, false);
        long initialEpoch = packets.getBufferSnapshot().bufferEpoch();
        for (int i = 0; i < 205; i++) {
            packets.recordRaw("S2C", "test:pkt_" + i, "TestPkt", null);
        }
        BufferIntegrity.BufferSnapshot snap = packets.getBufferSnapshot();
        assertEquals(205L, snap.latestId());
        assertEquals(6L, snap.oldestId());
        assertEquals(5L, snap.evictedCount());

        // Querying sinceId=1 (already evicted) must flag bufferGap=true (ring_overflow)
        JsonObject gapQuery = packets.query("ALL", null, null, 1L, 10, false, initialEpoch);
        assertTrue(gapQuery.get("bufferGap").getAsBoolean());
        assertEquals("ring_overflow", gapQuery.get("gapReason").getAsString());

        // Querying with wrong expectedEpoch must flag bufferGap=true (explicit_clear)
        JsonObject epochMismatch = packets.query("ALL", null, null, 200L, 10, false, initialEpoch + 99);
        assertTrue(epochMismatch.get("bufferGap").getAsBoolean());
        assertEquals("explicit_clear", epochMismatch.get("gapReason").getAsString());

        // Clearing bumps bufferEpoch
        packets.clear();
        assertEquals(initialEpoch + 1, packets.getBufferSnapshot().bufferEpoch());

        // HudContextScanner + EventWaiter gap propagation (capacity floor is 20)
        MainThreadDispatcher dispatcher = new MainThreadDispatcher(5000);
        HudContextScanner hud = new HudContextScanner(dispatcher, 20);
        for (int i = 0; i < 25; i++) {
            hud.recordChat("game", "line_" + i);
        }
        SafetyGuard guard = new SafetyGuard();
        McpConfig cfg = new McpConfig();
        ActionSimulator sim = new ActionSimulator(cfg, dispatcher, guard);
        EventWaiter waiter = new EventWaiter(dispatcher, guard, hud, packets, sim);

        JsonObject waitArgs = new JsonObject();
        waitArgs.addProperty("event", "chat_match");
        waitArgs.addProperty("filter", "never_seen_line");
        waitArgs.addProperty("sinceSeq", 1L);
        waitArgs.addProperty("timeoutMs", 250);
        JsonObject waitRes = waiter.waitFor(waitArgs);
        assertTrue(waitRes.get("bufferGap").getAsBoolean());
        assertFalse(waitRes.get("matched").getAsBoolean());

        // LogCaptureAppender epoch & gap tracking
        LogCaptureAppender logs = new LogCaptureAppender(200);
        long logEpoch0 = logs.query("INFO", null, null, 0L, 10, false, null).get("bufferEpoch").getAsLong();
        logs.clear();
        JsonObject logAfterClear = logs.query("INFO", null, null, 0L, 10, false, logEpoch0);
        assertEquals(logEpoch0 + 1, logAfterClear.get("bufferEpoch").getAsLong());
        assertTrue(logAfterClear.get("bufferGap").getAsBoolean());
    }

    @Test
    void phase1C_movementConcurrencyTerminalStatesAndLeaseWatchdog() throws Exception {
        AtomicLong fakeNano = new AtomicLong(10_000_000_000L);
        SafetyGuard guard = new SafetyGuard(fakeNano::get);
        McpConfig cfg = new McpConfig();
        cfg.allowInputSimulation = true;
        ActionSimulator sim = new ActionSimulator(cfg, new MainThreadDispatcher(5000), guard);

        // Acquire lease 1 and set context
        JsonObject acq1 = guard.acquireLease("sess-1", 5_000L);
        long lease1 = acq1.get("leaseId").getAsLong();
        String tok1 = acq1.get("leaseToken").getAsString();
        SafetyGuard.setCurrentContext(new SafetyGuard.InvocationContext("sess-1", tok1, false), lease1);

        // Start move 1, then supersede with move 2
        JsonObject m1 = sim.moveTo(10, 64, 0, 1.0, 20, true, false, false, false);
        long moveId1 = m1.get("moveId").getAsLong();
        JsonObject m2 = sim.moveTo(20, 64, 0, 1.0, 20, true, false, false, false);
        long moveId2 = m2.get("moveId").getAsLong();
        assertTrue(moveId2 > moveId1);
        assertEquals(moveId1, m2.get("supersededMoveId").getAsLong());

        // Awaiting moveId1 immediately resolves with superseded
        JsonObject wait1 = sim.awaitMoveTerminal(moveId1, 500, System.currentTimeMillis(), guard::isKillSwitchActive);
        assertTrue(wait1.get("matched").getAsBoolean());
        assertEquals("superseded", wait1.get("moveState").getAsString());
        assertFalse(wait1.get("arrived").getAsBoolean());

        // Unknown moveId returns MOVE_ID_NOT_FOUND
        JsonObject unknownWait = sim.awaitMoveTerminal(99999L, 200, System.currentTimeMillis(), guard::isKillSwitchActive);
        assertFalse(unknownWait.get("ok").getAsBoolean());
        assertEquals("MOVE_ID_NOT_FOUND", unknownWait.get("errorCode").getAsString());

        // Async await on moveId2 completes when tickMoveStepForTest arrives at destination
        CompletableFuture<JsonObject> waiterFuture = new CompletableFuture<>();
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        Thread waiterThread = new Thread(() -> {
            started.countDown();
            waiterFuture.complete(sim.awaitMoveTerminal(moveId2, 3_000, System.currentTimeMillis(), guard::isKillSwitchActive));
        }, "test-move-waiter");
        waiterThread.setDaemon(true);
        waiterThread.start();
        assertTrue(started.await(2, TimeUnit.SECONDS));
        Thread.sleep(20);
        sim.tickMoveStepForTest(20.0, 64.0, 0.0);
        JsonObject wait2 = waiterFuture.get(5, TimeUnit.SECONDS);
        assertTrue(wait2.get("matched").getAsBoolean());
        assertEquals("arrived", wait2.get("moveState").getAsString());
        assertTrue(wait2.get("arrived").getAsBoolean());

        // Lease watchdog releases ONLY keys/moves owned by expired lease, preserving non-leased keys
        SafetyGuard.setCurrentContext(SafetyGuard.InvocationContext.EMPTY, 0L);
        sim.controlKey("hold", "sneak", 100);
        assertTrue(ActionSimulator.isVirtualKeyDown("key.sneak"));

        SafetyGuard.setCurrentContext(new SafetyGuard.InvocationContext("sess-1", tok1, false), lease1);
        sim.controlKey("hold", "forward", 100);
        JsonObject m3 = sim.moveTo(50, 64, 0, 1.0, 50, false, false, false, false);
        long moveId3 = m3.get("moveId").getAsLong();
        assertTrue(ActionSimulator.isVirtualKeyDown("key.forward"));

        // Expire lease 1 and run watchdog tick
        fakeNano.addAndGet(6_000_000_000L);
        sim.tickWatchdogAndKeysForTest();

        assertFalse(ActionSimulator.isVirtualKeyDown("key.forward"), "Expired lease key must be released");
        assertTrue(ActionSimulator.isVirtualKeyDown("key.sneak"), "Non-leased key must be preserved");
        ActionSimulator.MoveTerminal term3 = sim.getMoveTerminal(moveId3);
        assertNotNull(term3);
        assertEquals("lease_expired", term3.state());
    }

    @Test
    void phase1D_actionRecorderHardeningCapSanitizationAndExport(@TempDir Path tempDir) throws Exception {
        ActionRecorder recorder = new ActionRecorder(null, tempDir, 3);
        JsonObject started = recorder.start("../../evil/name");
        assertTrue(started.get("ok").getAsBoolean());
        String sanitized = started.get("name").getAsString();
        assertFalse(sanitized.contains(".."));
        assertFalse(sanitized.contains("/"));

        // Add 5 steps -> cap at 3, truncated=true, droppedSteps=2
        for (int i = 0; i < 5; i++) {
            JsonObject d = new JsonObject();
            d.addProperty("toSlot", i);
            recorder.addStepForTest("select_slot", d);
        }
        JsonObject stopped = recorder.stop(true);
        assertTrue(stopped.get("ok").getAsBoolean());
        assertEquals(3, stopped.get("stepCount").getAsInt());
        assertTrue(stopped.get("truncated").getAsBoolean());
        assertEquals(2, stopped.get("droppedSteps").getAsInt());
        assertTrue(stopped.has("exportedPath"));

        Path exported = Path.of(stopped.get("exportedPath").getAsString());
        assertTrue(Files.isRegularFile(exported));
        assertTrue(exported.toAbsolutePath().normalize().startsWith(tempDir.toAbsolutePath().normalize()));

        JsonObject spec = JsonParser.parseString(Files.readString(exported)).getAsJsonObject();
        assertEquals(1, spec.get("schemaVersion").getAsInt());
        assertEquals("recorded_draft", spec.get("specKind").getAsString());
        assertTrue(spec.get("truncated").getAsBoolean());
        assertEquals(2, spec.get("droppedSteps").getAsInt());
        assertEquals(3, spec.getAsJsonArray("steps").size());
    }

    private static String initSession(HttpClient http, URI uri, String authToken) throws Exception {
        HttpResponse<String> res = http.send(
                HttpRequest.newBuilder(uri)
                        .header("Authorization", "Bearer " + authToken)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, res.statusCode());
        return res.headers().firstValue("Mcp-Session-Id").orElseThrow();
    }

    private static JsonObject callToolHttp(
            HttpClient http, URI uri, String authToken, String sessionId, String leaseToken,
            String toolName, Map<String, Object> arguments
    ) throws Exception {
        JsonObject argsObj = new JsonObject();
        for (Map.Entry<String, Object> e : arguments.entrySet()) {
            if (e.getValue() instanceof Number n) argsObj.addProperty(e.getKey(), n);
            else if (e.getValue() instanceof Boolean b) argsObj.addProperty(e.getKey(), b);
            else argsObj.addProperty(e.getKey(), String.valueOf(e.getValue()));
        }
        return callToolRawArgs(http, uri, authToken, sessionId, leaseToken, toolName, argsObj);
    }

    private static JsonObject callToolRawArgs(
            HttpClient http, URI uri, String authToken, String sessionId, String leaseToken,
            String toolName, JsonObject argsObj
    ) throws Exception {
        JsonObject rpc = new JsonObject();
        rpc.addProperty("jsonrpc", "2.0");
        rpc.addProperty("id", 2);
        rpc.addProperty("method", "tools/call");
        JsonObject params = new JsonObject();
        params.addProperty("name", toolName);
        params.add("arguments", argsObj);
        rpc.add("params", params);

        HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                .header("Authorization", "Bearer " + authToken)
                .header("Content-Type", "application/json")
                .header("Mcp-Session-Id", sessionId);
        if (leaseToken != null) {
            req.header("X-Mcmcp-Lease-Token", leaseToken);
        }
        HttpResponse<String> res = http.send(
                req.POST(HttpRequest.BodyPublishers.ofString(rpc.toString())).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, res.statusCode());
        JsonObject root = JsonParser.parseString(res.body()).getAsJsonObject();
        String text = root.getAsJsonObject("result")
                .getAsJsonArray("content").get(0).getAsJsonObject()
                .get("text").getAsString();
        return JsonParser.parseString(text).getAsJsonObject();
    }
}