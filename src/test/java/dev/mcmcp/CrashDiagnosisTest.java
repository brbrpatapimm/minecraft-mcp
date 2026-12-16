package dev.mcmcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.debug.CrashAnalyzer;
import dev.mcmcp.debug.ErrorFingerprinter;
import dev.mcmcp.debug.EventMonitor;
import dev.mcmcp.debug.FreezeWatchdog;
import dev.mcmcp.debug.LogCaptureAppender;
import dev.mcmcp.debug.PacketInspector;
import dev.mcmcp.debug.SymbolResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class CrashDiagnosisTest {

    private static List<CrashAnalyzer.ModDescriptor> sampleMods() {
        return List.of(
                new CrashAnalyzer.ModDescriptor("badrender", "Bad Render Mod", "2.1.0", List.of("badrender-2.1.0.jar"), List.of("com.example.badrender.")),
                new CrashAnalyzer.ModDescriptor("sodium", "Sodium", "0.6.0", List.of("sodium-fabric.jar"), List.of("net.caffeinemc.mods.sodium.")),
                new CrashAnalyzer.ModDescriptor("minecraft", "Minecraft", "1.21.11", List.of("minecraft.jar"), List.of("net.minecraft."))
        );
    }

    @Test
    void crashAnalyzerParsesMixinHandlerDeobfuscatesAndRanksSuspects(@TempDir Path tempDir) throws Exception {
        String report = """
                ---- Minecraft Crash Report ----
                Time: 2026-12-16 15:40:00
                Description: Rendering screen

                java.lang.RuntimeException: Mixin transformation of net.minecraft.class_757 failed
                \tat knot//org.spongepowered.asm.mixin.transformer.MixinProcessor.applyMixins(MixinProcessor.java:392)
                Caused by: java.lang.NullPointerException: Cannot invoke "Object.hashCode()" because "hud" is null
                \tat knot//net.minecraft.class_757.handler$zba000$badrender$onRenderHud(class_757.java:1420)
                \tat knot//net.minecraft.class_757.method_3192(class_757.java:880)
                \tat knot//com.example.badrender.client.HudHook.render(HudHook.java:42)
                \tat knot//net.minecraft.class_310.method_1523(class_310.java:1200)

                -- System Details --
                Details:
                \tMinecraft Version: 1.21.11
                \tfabricloader: 0.20.1
                """;

        Path crashDir = tempDir.resolve("crash-reports");
        Files.createDirectories(crashDir);
        Files.writeString(crashDir.resolve("crash-2026-12-16_15.40.00-client.txt"), report, StandardCharsets.UTF_8);

        CrashAnalyzer analyzer = new CrashAnalyzer(new SymbolResolver(), sampleMods(), cls -> {
            JsonObject res = new JsonObject();
            JsonArray applied = new JsonArray();
            JsonObject m = new JsonObject();
            m.addProperty("mixinClass", "com.example.badrender.mixin.GameRendererMixin");
            m.addProperty("ownerMod", "badrender");
            applied.add(m);
            res.add("appliedMixins", applied);
            return res;
        });

        JsonObject res = analyzer.analyzeLatestCrashReport(tempDir, "", false, true);
        assertTrue(res.get("ok").getAsBoolean());
        assertTrue(res.get("found").getAsBoolean());
        assertEquals("MIXIN_CONFLICT_OR_INJECTION", res.get("category").getAsString());
        assertEquals("Rendering screen", res.get("description").getAsString());
        assertEquals("1.21.11", res.get("minecraftVersion").getAsString());
        assertEquals("java.lang.NullPointerException", res.get("rootCauseClass").getAsString());

        JsonObject topFrame = res.getAsJsonObject("rootCauseTopFrame");
        assertEquals("net.minecraft.client.renderer.GameRenderer", topFrame.get("readableClassName").getAsString());
        assertTrue(topFrame.get("mixinFrame").getAsBoolean());
        assertEquals("badrender", topFrame.get("mixinModHint").getAsString());

        JsonArray suspects = res.getAsJsonArray("suspectedMods");
        assertFalse(suspects.isEmpty());
        assertEquals("badrender", suspects.get(0).getAsJsonObject().get("modId").getAsString());
        assertEquals("high", suspects.get(0).getAsJsonObject().get("confidence").getAsString());
        assertTrue(res.has("involvedAppliedMixins"));
        assertFalse(res.getAsJsonArray("recommendations").isEmpty());
    }

    @Test
    void crashAnalyzerDetectsMixinApplyFailureAndBinaryIncompatibility() {
        CrashAnalyzer analyzer = new CrashAnalyzer(new SymbolResolver(), sampleMods(), null);

        String mixinErr = """
                org.spongepowered.asm.mixin.transformer.throwables.MixinTransformerError: An unexpected critical error was encountered
                Caused by: org.spongepowered.asm.mixin.throwables.MixinApplyError: Mixin apply for mod sodium failed sodium.mixins.json:WorldRendererMixin -> net.minecraft.class_761: InvalidInjectionException
                \tat org.spongepowered.asm.mixin.transformer.MixinPreProcessorStandard.attach(MixinPreProcessorStandard.java:636)
                """;
        JsonObject mixDiag = analyzer.analyzeStacktrace(mixinErr, null, false);
        assertEquals("MIXIN_CONFLICT_OR_INJECTION", mixDiag.get("category").getAsString());
        assertEquals("sodium", mixDiag.getAsJsonArray("suspectedMods").get(0).getAsJsonObject().get("modId").getAsString());
        assertEquals(1, mixDiag.get("mixinClueCount").getAsInt());

        String compatErr = """
                java.lang.NoSuchMethodError: 'void net.minecraft.class_332.drawSomething()'
                \tat com.example.badrender.gui.Panel.draw(Panel.java:19)
                """;
        JsonObject compatDiag = analyzer.analyzeStacktrace(compatErr, null, false);
        assertEquals("BINARY_INCOMPATIBILITY", compatDiag.get("category").getAsString());
        assertEquals("badrender", compatDiag.getAsJsonArray("suspectedMods").get(0).getAsJsonObject().get("modId").getAsString());
    }

    @Test
    void errorFingerprinterDeduplicatesAndCorrelatesPreErrorContext() {
        SymbolResolver resolver = new SymbolResolver();
        CrashAnalyzer analyzer = new CrashAnalyzer(resolver, sampleMods(), null);
        EventMonitor events = new EventMonitor(100);
        PacketInspector packets = new PacketInspector(100, false);
        LogCaptureAppender logs = new LogCaptureAppender(200);
        ErrorFingerprinter fp = new ErrorFingerprinter(64);
        fp.setSymbolResolver(resolver);
        fp.setCrashAnalyzer(analyzer);
        fp.setContextProvider(() -> {
            JsonObject ctx = new JsonObject();
            ctx.add("recentEvents", events.getRecentCompact(5));
            ctx.add("recentPackets", packets.getRecentCompact(5));
            return ctx;
        });
        logs.setErrorFingerprinter(fp);

        events.emit("screen_change", new JsonObject());
        packets.recordRaw("S2C", "minecraft:open_screen", "net.minecraft.OpenScreenPacket", null);

        String stackA = """
                java.lang.NullPointerException: Missing texture at (12.5, 64.0, -3.2)
                \tat com.example.badrender.client.TextureHook.bind(TextureHook.java:51)
                \tat net.minecraft.class_757.method_3192(class_757.java:800)
                """;
        String stackB = """
                java.lang.NullPointerException: Missing texture at (99.1, 70.0, 14.8)
                \tat com.example.badrender.client.TextureHook.bind(TextureHook.java:51)
                \tat net.minecraft.class_757.method_3192(class_757.java:800)
                """;

        logs.recordEntry(1000L, "INFO", "net.minecraft.class_310", "Render thread", "Ignored info log", null);
        logs.recordEntry(1001L, "WARN", "net.minecraft.class_757", "Render thread", "Texture failed at 12.5 64.0", stackA);
        logs.recordEntry(1002L, "ERROR", "net.minecraft.class_757", "Render thread", "Texture failed at 99.1 70.0", stackB);
        logs.recordEntry(1003L, "WARN", "com.example.badrender.Audio", "Render thread", "Missing sound id 42 for 550e8400-e29b-41d4-a716-446655440000", null);
        logs.recordEntry(1004L, "WARN", "com.example.badrender.Audio", "Render thread", "Missing sound id 99 for 11111111-2222-3333-4444-555555555555", null);

        JsonObject res = fp.query("WARN", 1, "", "count", 10, true, false);
        assertEquals(2, res.get("totalGroups").getAsInt());
        assertEquals(4, res.get("totalOccurrences").getAsLong());

        JsonArray groups = res.getAsJsonArray("groups");
        JsonObject first = groups.get(0).getAsJsonObject();
        assertEquals(2L, first.get("count").getAsLong());

        // Find the throwable group and verify severity upgrade WARN -> ERROR, suspect, and pre-error context
        JsonObject npeGroup = null;
        for (int i = 0; i < groups.size(); i++) {
            JsonObject g = groups.get(i).getAsJsonObject();
            if (g.has("exceptionClass")) npeGroup = g;
        }
        assertNotNull(npeGroup);
        assertEquals("ERROR", npeGroup.get("level").getAsString());
        assertEquals("net.minecraft.client.renderer.GameRenderer", npeGroup.get("readableLogger").getAsString());
        assertEquals("badrender", npeGroup.getAsJsonArray("suspectedMods").get(0).getAsString());
        JsonObject preCtx = npeGroup.getAsJsonObject("preErrorContext");
        assertNotNull(preCtx);
        assertEquals(1, preCtx.getAsJsonArray("recentEvents").size());
        assertEquals(1, preCtx.getAsJsonArray("recentPackets").size());
        assertEquals(2, logs.getRecentErrorEntries(10, true).size());
    }

    @Test
    void freezeWatchdogDetectsStallAndCapturesThreadDump() throws Exception {
        SymbolResolver resolver = new SymbolResolver();
        CrashAnalyzer analyzer = new CrashAnalyzer(resolver, sampleMods(), null);
        FreezeWatchdog watchdog = new FreezeWatchdog(resolver, analyzer, 500L, 50L);
        AtomicReference<JsonObject> capturedIncident = new AtomicReference<>();
        watchdog.setOnFreezeDetected(capturedIncident::set);

        // Before first heartbeat, evaluateFreezeNow must not false-trigger
        assertNull(watchdog.evaluateFreezeNow());

        watchdog.heartbeat(Thread.currentThread(), "net.minecraft.client.gui.screens.PauseScreen");
        assertNull(watchdog.evaluateFreezeNow());

        Thread.sleep(560L);
        JsonObject incident = watchdog.evaluateFreezeNow();
        assertNotNull(incident);
        assertNotNull(capturedIncident.get());
        assertTrue(incident.get("stalledMs").getAsLong() >= 500L);
        assertEquals("net.minecraft.client.gui.screens.PauseScreen", incident.get("lastScreen").getAsString());
        assertTrue(incident.has("renderThread"));

        JsonObject dump = watchdog.captureThreadDump(false, false, 20);
        assertTrue(dump.get("ok").getAsBoolean());
        assertTrue(dump.get("currentlyFrozen").getAsBoolean());
        assertEquals(1, dump.get("recordedFreezeCount").getAsInt());
        assertTrue(dump.has("renderThread"));
        assertTrue(dump.getAsJsonObject("renderThread").getAsJsonArray("frames").size() > 0);
    }

    @Test
    void errorFingerprinterSortsDescendingByLastSeenAndCountAndNormalizesHexIds() {
        ErrorFingerprinter fp = new ErrorFingerprinter(64);
        // Group A: oldest, count=1
        fp.record(1L, 1000L, "WARN", "LoggerA", "Render thread", "Startup warning A", null);
        // Group B: middle timestamp, count=5 (varying prefixed hex IDs must collapse into 1 group)
        fp.record(2L, 2000L, "WARN", "net.minecraft.class_269", "Render thread", "Requested creation of existing team 'cnpc_7fffbff9'", null);
        fp.record(3L, 2010L, "WARN", "net.minecraft.class_269", "Render thread", "Requested creation of existing team 'cnpc_7fffbff6'", null);
        fp.record(4L, 2020L, "WARN", "net.minecraft.class_269", "Render thread", "Requested creation of existing team 'cnpc_7fffbfe4'", null);
        fp.record(5L, 2030L, "WARN", "net.minecraft.class_269", "Render thread", "Requested creation of existing team 'cnpc_7fffbff3'", null);
        fp.record(6L, 2040L, "WARN", "net.minecraft.class_269", "Render thread", "Requested creation of existing team 'cnpc_7fffbf24'", null);
        // Group C: newest timestamp, count=2
        fp.record(7L, 3000L, "ERROR", "LoggerC", "Render thread", "Latest error C", null);
        fp.record(8L, 3050L, "ERROR", "LoggerC", "Render thread", "Latest error C", null);

        JsonObject byLastSeen = fp.query("WARN", 1, "", "lastSeen", 10, false, false);
        assertEquals(3, byLastSeen.get("totalGroups").getAsInt());
        JsonArray seenArr = byLastSeen.getAsJsonArray("groups");
        assertEquals(3050L, seenArr.get(0).getAsJsonObject().get("lastSeenMs").getAsLong());
        assertEquals(2040L, seenArr.get(1).getAsJsonObject().get("lastSeenMs").getAsLong());
        assertEquals(1000L, seenArr.get(2).getAsJsonObject().get("lastSeenMs").getAsLong());

        JsonObject byCount = fp.query("WARN", 1, "", "count", 10, false, false);
        JsonArray countArr = byCount.getAsJsonArray("groups");
        assertEquals(5L, countArr.get(0).getAsJsonObject().get("count").getAsLong());
        assertEquals(2L, countArr.get(1).getAsJsonObject().get("count").getAsLong());
        assertEquals(1L, countArr.get(2).getAsJsonObject().get("count").getAsLong());
    }

    @Test
    void crashAnalyzerExtractsBracketMixinClueAndTransformationTarget() {
        List<String> inspectedTargets = new java.util.ArrayList<>();
        CrashAnalyzer analyzer = new CrashAnalyzer(new SymbolResolver(), List.of(
                new CrashAnalyzer.ModDescriptor("rainremove", "Rain Remove", "1.0.0", List.of("rainremove.jar"), List.of("com.rainremove."))
        ), cls -> {
            inspectedTargets.add(cls);
            JsonObject res = new JsonObject();
            res.add("appliedMixins", new JsonArray());
            return res;
        });

        String report = """
                ---- Minecraft Crash Report ----
                Time: 2026-12-12 01:26:25
                Description: Initializing game

                java.lang.RuntimeException: Mixin transformation of net.minecraft.class_9976 failed
                \tat net.fabricmc.loader.impl.launch.knot.KnotClassDelegate.getPostMixinClassByteArray(KnotClassDelegate.java:441)
                Caused by: org.spongepowered.asm.mixin.injection.throwables.InvalidInjectionException: Critical injection failure: [INJECT_PREPARE_LEGACY -> rainremove.client.mixins.json:WeatherRenderingMixin from mod rainremove -> Validate]
                \tat org.spongepowered.asm.mixin.injection.selectors.TargetSelectors.validate(TargetSelectors.java:423)

                -- System Details --
                Details:
                \tMinecraft Version: 1.21.11
                \tFabric Mods:
                """;

        JsonObject res = analyzer.analyzeCrashReportText(report, "crash-test.txt", false, true);
        assertEquals("MIXIN_CONFLICT_OR_INJECTION", res.get("category").getAsString());
        assertEquals(1, res.get("mixinClueCount").getAsInt());
        assertEquals("rainremove", res.getAsJsonArray("suspectedMods").get(0).getAsJsonObject().get("modId").getAsString());
        assertTrue(inspectedTargets.contains("net.minecraft.class_9976"));
        assertFalse(res.getAsJsonObject("systemDetails").has("Fabric Mods"));
    }

    @Test
    void crashAnalyzerDeduplicatesIdenticalMixinCluesAcrossRepeatedLines() {
        CrashAnalyzer analyzer = new CrashAnalyzer(new SymbolResolver(), List.of(
                new CrashAnalyzer.ModDescriptor("rainremove", "Rain Remove", "1.0.0", List.of("rainremove.jar"), List.of("com.rainremove."))
        ), null);

        String report = """
                ---- Minecraft Crash Report ----
                Description: Initializing game

                org.spongepowered.asm.mixin.transformer.throwables.MixinTransformerError: An unexpected critical error was encountered
                Caused by: org.spongepowered.asm.mixin.injection.throwables.InvalidInjectionException: [INJECT_PREPARE_LEGACY -> rainremove.client.mixins.json:WeatherRenderingMixin from mod rainremove -> Validate]
                Caused by: org.spongepowered.asm.mixin.injection.throwables.InvalidInjectionException: [INJECT_PREPARE_LEGACY -> rainremove.client.mixins.json:WeatherRenderingMixin from mod rainremove -> Validate]
                \tat org.spongepowered.asm.mixin.injection.selectors.TargetSelectors.validate(TargetSelectors.java:423)
                """;

        JsonObject res = analyzer.analyzeCrashReportText(report, "crash-dup.txt", false, false);
        assertEquals(1, res.get("mixinClueCount").getAsInt());
        String recs = res.getAsJsonArray("recommendations").toString();
        assertFalse(recs.contains("Multiple mixin clues detected"), "Duplicate clues must not trigger multi-mixin warning: " + recs);
    }

    @Test
    void crashAnalyzerCapsPassiveAppliedMixinSuspectScore() {
        CrashAnalyzer analyzer = new CrashAnalyzer(new SymbolResolver(), List.of(
                new CrashAnalyzer.ModDescriptor("rainremove", "Rain Remove", "1.0.0", List.of("rainremove.jar"), List.of("com.rainremove.")),
                new CrashAnalyzer.ModDescriptor("sodium", "Sodium", "0.6.0", List.of("sodium.jar"), List.of("net.caffeinemc."))
        ), cls -> {
            JsonObject res = new JsonObject();
            JsonArray arr = new JsonArray();
            for (int i = 0; i < 6; i++) {
                JsonObject m = new JsonObject();
                m.addProperty("ownerMod", "sodium");
                m.addProperty("mixinClass", "net.caffeinemc.Mixin" + i);
                arr.add(m);
            }
            res.add("appliedMixins", arr);
            return res;
        });

        String report = """
                ---- Minecraft Crash Report ----
                Description: Initializing game

                java.lang.RuntimeException: Mixin transformation of net.minecraft.class_9976 failed
                Caused by: org.spongepowered.asm.mixin.injection.throwables.InvalidInjectionException: [INJECT_PREPARE_LEGACY -> rainremove.client.mixins.json:WeatherRenderingMixin from mod rainremove -> Validate]
                \tat org.spongepowered.asm.mixin.injection.selectors.TargetSelectors.validate(TargetSelectors.java:423)
                """;

        JsonObject res = analyzer.analyzeCrashReportText(report, "crash-passive.txt", false, true);
        JsonArray suspects = res.getAsJsonArray("suspectedMods");
        assertEquals("rainremove", suspects.get(0).getAsJsonObject().get("modId").getAsString());
        JsonObject sodium = suspects.get(1).getAsJsonObject();
        assertEquals("sodium", sodium.get("modId").getAsString());
        assertTrue(sodium.get("score").getAsInt() <= 45, "Passive applied mixins must stay capped <=45, got: " + sodium);
        assertEquals("low", sodium.get("confidence").getAsString());
    }

}