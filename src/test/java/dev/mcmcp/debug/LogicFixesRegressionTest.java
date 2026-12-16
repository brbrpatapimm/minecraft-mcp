package dev.mcmcp.debug;

import com.google.gson.JsonObject;
import dev.mcmcp.config.McpConfig;
import dev.mcmcp.core.SafetyGuard;
import dev.mcmcp.mcp.McpHttpServer;
import dev.mcmcp.script.ScriptEngineService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LogicFixesRegressionTest {

    public static final class FakeObfuscatedPlayer {
        public final String field_9001 = "Steve";

        public String method_9002() {
            return field_9001;
        }
    }

    public static final class FakeObfuscatedClient {
        public final FakeObfuscatedPlayer field_1724 = new FakeObfuscatedPlayer();
    }

    private static SymbolResolver createTestResolver(Path tempDir) throws Exception {
        String clientInternal = FakeObfuscatedClient.class.getName().replace('.', '/');
        String playerInternal = FakeObfuscatedPlayer.class.getName().replace('.', '/');
        String tiny = "tiny\t2\t0\tintermediary\tnamed\n"
                + "c\t" + clientInternal + "\tdev/mcmcp/debug/ReadableClient\n"
                + "\tf\tL" + playerInternal + ";\tfield_1724\tplayer\n"
                + "c\t" + playerInternal + "\tdev/mcmcp/debug/ReadablePlayer\n"
                + "\tf\tLjava/lang/String;\tfield_9001\tdisplayName\n"
                + "\tm\t()Ljava/lang/String;\tmethod_9002\tgetName\n";
        Path tinyFile = tempDir.resolve("test_mappings.tiny");
        Files.writeString(tinyFile, tiny);
        return new SymbolResolver(tinyFile);
    }

    @Test
    void extractModIdFromResourceUrlHandlesRegularAndNestedJars() {
        Map<String, String> index = Map.of(
                "sodium-fabric-0.6.jar", "sodium",
                "inner-lib-1.0.jar", "inner_lib",
                "outer-mod-2.0.jar", "outer_mod"
        );
        assertEquals(
                "sodium",
                ReflectionInspector.extractModIdFromResourceUrl(
                        "jar:file:/C:/Users/Test/mods/sodium-fabric-0.6.jar!/net/caffeinemc/mods/sodium/mixin/MinecraftMixin.class",
                        index
                )
        );
        assertEquals(
                "inner_lib",
                ReflectionInspector.extractModIdFromResourceUrl(
                        "jar:file:/C:/Users/Test/mods/outer-mod-2.0.jar!/META-INF/jars/inner-lib-1.0.jar!/com/example/Mixin.class",
                        index
                )
        );
        assertNull(
                ReflectionInspector.extractModIdFromResourceUrl(
                        "file:/C:/workspace/build/classes/java/main/dev/mcmcp/Test.class",
                        index
                )
        );
    }

    @Test
    void reflectionInspectorResolvesReadableFieldAndAnnotatesSerializedFields(@TempDir Path tempDir) throws Exception {
        SymbolResolver resolver = createTestResolver(tempDir);
        assertEquals("field_1724", resolver.toIntermediaryField(FakeObfuscatedClient.class.getName(), "player"));
        assertEquals(java.util.List.of("method_9002"), resolver.toIntermediaryMethods(FakeObfuscatedPlayer.class.getName(), "getName"));

        McpConfig cfg = new McpConfig();
        cfg.allowReflection = true;
        ReflectionInspector inspector = new ReflectionInspector(cfg, null, resolver);

        FakeObfuscatedClient fakeMc = new FakeObfuscatedClient();
        Object resolvedPlayer = inspector.readFieldOrIndex(fakeMc, fakeMc.getClass(), "player");
        assertSame(fakeMc.field_1724, resolvedPlayer);

        JsonObject serialized = inspector.serializeObject(fakeMc, 1, 20, false, new IdentityHashMap<>()).getAsJsonObject();
        assertEquals("dev.mcmcp.debug.ReadableClient", serialized.get("_readableType").getAsString());
        JsonObject fields = serialized.getAsJsonObject("fields");
        assertTrue(fields.has("player (field_1724)"), "Expected symbolized field key, got: " + fields);
    }

    @Test
    void visualOverlayRejectsInvalidKindAndAcceptsKindAndTtlAliases() {
        VisualOverlayRenderer renderer = new VisualOverlayRenderer(new McpConfig(), new SafetyGuard(), () -> 0);

        JsonObject invalid = new JsonObject();
        invalid.addProperty("type", "hud_line");
        JsonObject invalidRes = renderer.setOverlay(invalid);
        assertFalse(invalidRes.get("ok").getAsBoolean());
        assertTrue(invalidRes.get("error").getAsString().contains("Invalid overlay kind"));

        JsonObject validHud = new JsonObject();
        validHud.addProperty("id", "hud1");
        validHud.addProperty("kind", "hud");
        validHud.addProperty("text", "Hello HUD");
        validHud.addProperty("ttlMs", 5000);
        JsonObject hudRes = renderer.setOverlay(validHud);
        assertTrue(hudRes.get("ok").getAsBoolean());
        assertEquals("hud", hudRes.get("kind").getAsString());
    }

    @Test
    void rhinoScriptAutoResolvesMojangMembersViaSymbolResolver(@TempDir Path tempDir) throws Exception {
        SymbolResolver resolver = createTestResolver(tempDir);
        McpConfig cfg = new McpConfig();
        SafetyGuard guard = new SafetyGuard();
        ScriptEngineService engine = new ScriptEngineService(cfg, null, guard, null, null, null, null, null, null, null, null);

        FakeObfuscatedClient fakeMc = new FakeObfuscatedClient();
        JsonObject out = engine.evaluateIsolated(
                "mc.player.getName() + ':' + mc.player.displayName",
                2000,
                50_000,
                Map.of("mc", fakeMc),
                resolver
        );
        assertTrue(out.get("ok").getAsBoolean());
        assertEquals("Steve:Steve", out.get("result").getAsString());

        // Verify ClassShutter sandbox still blocks java.lang.Runtime/System with SymbolizedWrapFactory active
        assertThrows(Throwable.class, () -> engine.evaluateIsolated(
                "java.lang.Runtime.getRuntime()",
                2000,
                50_000,
                Map.of("mc", fakeMc),
                resolver
        ));
    }

    @Test
    void matchModIdFromConfigNamePrefersExactAndLongestPrefix() {
        java.util.List<String> mods = java.util.List.of("sodium", "sodium-extra", "nochatreports");
        assertEquals("sodium-extra", ReflectionInspector.matchModIdFromConfigName("sodium-extra.mixins.json", mods));
        assertEquals("sodium-extra", ReflectionInspector.matchModIdFromConfigName("sodium-extra-client.mixins.json", mods));
        assertEquals("sodium", ReflectionInspector.matchModIdFromConfigName("sodium-common.mixins.json", mods));
        assertEquals("nochatreports", ReflectionInspector.matchModIdFromConfigName("mixins/fabric/nochatreports-fabric.mixins.json", mods));
    }

    @Test
    void serverVersionIsResolvedAndNotHardcodedToOldVersion() {
        String ver = McpHttpServer.resolveServerVersion();
        assertNotNull(ver);
        assertFalse(ver.isBlank());
        assertNotEquals("1.4.0", ver);
    }
}