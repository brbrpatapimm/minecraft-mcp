package dev.mcmcp.mcp;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 2-Tier Progressive Disclosure Skill Mapping inside minecraft-mcp.
 * Tier 1: Compact 1-line index in initialize.instructions (~120 tokens).
 * Tier 2: Detailed task-specific playbooks loaded on demand via resources/read (minecraft://skills/*).
 */
public final class McpSkillRegistry {
    private McpSkillRegistry() {}

    public static final String COMPACT_SKILL_INDEX =
            "SKILLS (read on-demand via resources/read): " +
            "minecraft://skills (index), " +
            "minecraft://skills/perf-audit (FPS/GC/entity/packet lag), " +
            "minecraft://skills/mixin-conflict (modpack conflicts & Intermediary), " +
            "minecraft://skills/server-gui (multiplayer HUD/chat/scoreboard/chest menus), " +
            "minecraft://skills/packet-trace (S2C/C2S protocol & kick debugging), " +
            "minecraft://skills/rhino-script (live tick/packet JS prototyping), " +
            "minecraft://skills/multiplayer-mod-dev (end-to-end client mod workflow).";

    public static void registerAll(McpHttpServer server) {
        Map<String, SkillDoc> skills = buildSkills();
        StringBuilder indexMd = new StringBuilder("# Minecraft MCP v").append(McpHttpServer.resolveServerVersion()).append(" — Skill Mapping Index\n\n");
        indexMd.append("Read a specific skill URI via `resources/read` only when needed to keep context compact.\n\n");
        for (SkillDoc doc : skills.values()) {
            indexMd.append("- `").append(doc.uri()).append("` — **").append(doc.title()).append("**: ").append(doc.summary()).append("\n");
        }

        server.registerResource(new McpHttpServer.McpResource(
                "minecraft://skills",
                "MCP Skill Mapping Index",
                "2-Tier Progressive Disclosure index of Minecraft MCP playbooks.",
                "text/markdown",
                indexMd::toString
        ));

        for (SkillDoc doc : skills.values()) {
            server.registerResource(new McpHttpServer.McpResource(
                    doc.uri(),
                    doc.title(),
                    doc.summary(),
                    "text/markdown",
                    doc::body
            ));
        }
    }

    private record SkillDoc(String uri, String title, String summary, String body) {}

    private static Map<String, SkillDoc> buildSkills() {
        Map<String, SkillDoc> m = new LinkedHashMap<>();

        m.put("perf-audit", new SkillDoc(
                "minecraft://skills/perf-audit",
                "Performance & Lag Audit",
                "Diagnose FPS drops, GC churn, entity density, and packet floods in 1 batch_call.",
                """
                # Skill: Performance & Lag Audit
                1. **1-Call Batch**: `batch_call` with:
                   - `get_metrics` (check `frameTimes` avg/p95/max + `G1 Old Generation` GC)
                   - `get_chunk_summary`
                   - `scan_entities(radius=128, maxResults=50)`
                   - `query_packets(limit=25)`
                   - `query_logs(minLevel="WARN", limit=15)`
                2. **Pitfall Guardrails**:
                   - `fps: 15` with `frameTimes.avg < 10ms` and `windowFocused=false` is **Dynamic FPS throttling**, NOT lag.
                   - High Young-Gen churn with `G1 Old GC == 0` is normal S2C packet object allocation, not a memory leak.
                   - Keep `captureFields=false` when traffic > 500 pkt/s to avoid Netty reflection stutter.
                """
        ));

        m.put("mixin-conflict", new SkillDoc(
                "minecraft://skills/mixin-conflict",
                "Mixin & Modpack Conflict Diagnosis",
                "Trace conflicting Mixins, priorities, and Intermediary symbols in large modpacks.",
                """
                # Skill: Mixin & Modpack Conflict Diagnosis
                1. **Use Short Aliases**: Pass `Minecraft`, `Gui`, `GameRenderer`, `LevelRenderer`, `ClientLevel`, `LocalPlayer`, `Connection`, `Screen` to `inspect_mixins` & `inspect_class`.
                2. **Batch Recipe**: `batch_call([inspect_mixins(className, includeMergedMembers=true), query_logs(minLevel="WARN", limit=20)])`.
                3. **Reading Output**:
                   - Check `appliedMixins` (from `@MixinMerged` bytecode) when running in Intermediary production.
                   - Flag non-default priorities (`!= 1000`, e.g., `1001`, `1100`, `10000`) as prime conflict candidates.
                   - Use `inspect_object` on live fields to confirm state corruption before writing a compat patch.
                """
        ));

        m.put("server-gui", new SkillDoc(
                "minecraft://skills/server-gui",
                "Multiplayer HUD, Chat & Server GUI Automation",
                "Read scoreboard/chat/bossbar and interact with server chest menus without polling.",
                """
                # Skill: Multiplayer HUD, Chat & Server GUI
                1. **Prefer Text over Screenshots**: Call `get_hud_context` (chat, scoreboard, bossbars, actionbar/titles) instead of `capture_screenshot` to save tokens.
                2. **Zero-Polling Menu & Chat Flow**:
                   - Trigger command/NPC (`send_chat` or `interact_world(action="interact_entity", entityId=...)`).
                   - For chat replies, pass `receipt.chatSeqBefore` as `sinceSeq` to `wait_for(event="chat_match", sinceSeq=..., timeoutMs=4000)` (zero race condition).
                   - For server menus, call `wait_for(event="gui_open", timeoutMs=4000)` instead of polling `get_snapshot`.
                   - For container menus: `inspect_gui(includeEmptySlots=false)` -> `interact_gui(action="click_slot", slotIndex=...)`.
                   - For mod/non-container screens: `screen_ui(action="inspect")` -> `screen_ui(action="click_widget"|"set_text_field", ...)`.
                   - Read the returned `receipt` (`beforeScreen -> afterScreen`, `containerChanged`) to verify the click in 1 step.
                   3. **Local Status Feedback**: Use `send_chat(message="...", localOnly=true)` to notify the user on screen without sending server chat.
                   4. **Delta Updates**: On subsequent checks, pass `sinceSeq` to `get_snapshot` to fetch only changes.
                """
        ));

        m.put("packet-trace", new SkillDoc(
                "minecraft://skills/packet-trace",
                "Network Protocol & Packet Kick Debugging",
                "Analyze S2C/C2S traffic, packet kicks, and server mechanics safely.",
                """
                # Skill: Network Protocol & Packet Trace
                1. Start with `query_packets(limit=50)` (metadata only, zero reflection overhead).
                2. Watch specific packets without polling via `wait_for(event="packet_seen", filter="...", direction="S2C", timeoutMs=5000)`.
                3. Only enable `captureFields=true` temporarily with a narrow filter; disable it immediately afterward on busy servers.
                4. For PacketGuard / anti-cheat kicks, correlate `query_logs(search="Packet")` with C2S packet rate bursts.
                """
        ));

        m.put("rhino-script", new SkillDoc(
                "minecraft://skills/rhino-script",
                "Sandboxed Live Rhino JS Prototyping",
                "Prototype tick/packet hooks live before converting logic into a permanent Fabric mod.",
                """
                # Skill: Live Rhino JS Prototyping
                1. **Globals**: `mc, player, level, screen, world, gui, packets, events, logs, profiler, overlay, reflect, console`.
                2. **Intermediary Auto-Resolution**: Mojang/readable Minecraft field & method names (e.g. `mc.player`, `mc.options`, `player.getName().getString()`) are automatically resolved via `SymbolResolver` in Intermediary production runtimes; raw Intermediary names and MCP helpers (`world`, `gui`, `reflect`) also work directly.
                3. **Persistent Hooks**: `manage_scripts(action="register", id="...", trigger="tick"|"packet", intervalTicks=20, budgetMs=15, code="...")`.
                4. **Enriched `ctx`**: Always contains `{scriptId, trigger, tick, runCount, timestampMs}` (+ packet fields on `packet` trigger).
                5. **Sandbox Rules**: `java.lang.Runtime`, `Process*`, `Class`, `ClassLoader`, `java.lang.reflect.*`, `java.io.File`, `java.net.*` are blocked. Always stop test scripts with `manage_scripts(action="stop", id="...")`.
                """
        ));

        m.put("multiplayer-mod-dev", new SkillDoc(
                "minecraft://skills/multiplayer-mod-dev",
                "End-to-End Multiplayer Client Mod Development",
                "Observe live server -> prototype in Rhino/overlay -> build Fabric mod -> verify.",
                """
                # Skill: Multiplayer Client Mod Development
                1. **Observe Live**: `batch_call([get_snapshot(includeHud=true), get_hud_context(chatLimit=20), scan_entities(radius=64, maxResults=25)])`.
                2. **Map Server Mechanics**: Inspect chest GUIs (`inspect_gui`), mod UI widgets (`screen_ui`), registries (`list_registry`), tick-level block changes/ghost blocks (`watch_blocks`), holograms, scoreboard lines, and S2C packets.
                3. **Prototype Without Restart**: Test logic via `run_script` / `manage_scripts`, visualize geometry via `set_overlay`, and display local debug notices via `send_chat(localOnly=true)`.
                4. **Anti-Cheat Safety**: Use smoothed camera rotation, natural `KeyMapping` inputs, and packet rate limits.
                5. **Verify Built Mod & E2E**: Check `inspect_mixins` + `get_metrics` + `query_logs(minLevel="WARN")` + `query_logs(source="crash_reports")` + `capture_screenshot(marks=true)` + `record_actions` / `scripts/mcp_e2e_runner.py` + `session_control(action="join_world")`.
                """
        ));

        return m;
    }
}