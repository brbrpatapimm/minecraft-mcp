# Changelog

All notable changes to **Minecraft Universal MCP (Fabric 1.21.11)** are documented in this file.

## [1.6.2] - 2026-12-16

### Deep Smoke-Test Logic Fixes & Runtime Hardening
- **Live Mixin Config & Owner Resolution (`ReflectionInspector`)**: Read active/pending `MixinConfig` entries from `MixinEnvironment -> ActiveTransformer -> MixinProcessor` (solving `configuredMixinCount: 0` after startup queue drain), extract mod IDs from `IMixinConfig.getSource()`, resolve unloaded `@Mixin` classes via `ClassLoader.getResource(.class)` (including nested JiJ JAR segments), and prioritize exact + longest-prefix matches in `matchModIdFromConfigName()` (fixing `sodium-extra` vs `sodium`).
- **Intermediary-Aware Object Inspection (`ReflectionInspector`, `SymbolResolver`)**: Added reverse field/method lookup (`toIntermediaryField`, `toIntermediaryMethods`) so `inspect_object("minecraft.player"|"minecraft.options")` and `class:<MojangFQCN>` resolve seamlessly in production Intermediary runtimes, with readable `_readableType` and `readableName (field_xxx)` field annotations.
- **Rhino Production Auto-Symbolization (`ScriptEngineService`)**: Added `SymbolizedWrapFactory` / `SymbolizedNativeJavaObject` with defense-in-depth `isClassAllowed` guards so `run_script` / `manage_scripts` can access Mojang field & method names (e.g. `mc.player.getName().getString()`) in Intermediary production while preserving `ClassShutter` sandbox isolation.
- **Crash Diagnosis Precision (`CrashAnalyzer`)**: Deduplicated identical `mixinClues` (preventing spurious `"Multiple mixin clues detected"` warnings) and capped passive `applied_mixin_on_stack_target` accumulation at score `45` (`low` confidence) so shared-class mixins do not overshadow active crash suspects.
- **Snapshot Projection, Dynamic Versioning & Strict Enum Validation (`McpToolRegistrar`, `VisualOverlayRenderer`, `McpHttpServer`, `McpSkillRegistry`)**: Auto-enabled `hud`, `recentErrors`, `inventory`, and `nearbyEntities` when requested in `get_snapshot(sections=[...])`; exposed dynamic mod version in `get_status`, `initialize.serverInfo`, discovery files, and skill index; aligned `set_overlay` `kind`/`ttlMs` parameters; rejected invalid enum values strictly across `query_logs`, `set_overlay`, `clear_overlay`, `diagnose_crash`, and `query_error_groups`.
- **Tests**: Added `LogicFixesRegressionTest.java` and expanded `CrashDiagnosisTest.java` and `McpCoreSecurityAndEngineTest.java`.

## [1.6.1] - 2026-12-16

### Live-Audit Bug Fixes & Ergonomics
- **Mixin Owner Attribution (`ReflectionInspector`)**: Fixed `buildModJarIndex()` and `resolveOwnerMod()` where Fabric ZipFS root paths (`"/"`) and uncaught `UnsupportedOperationException` on nested/JiJ `ModOrigin` entries caused mixins to be misattributed to an arbitrary mod (eliminating false-positive crash suspects in `diagnose_crash` and `inspect_mixins`).
- **Error Group Sorting & Thread Safety (`ErrorFingerprinter`)**: Fixed inverted `.reversed().thenComparingLong(...).reversed()` comparators so `sortBy="lastSeen"` and `sortBy="count"` strictly sort descending; snapshotted `ErrorGroup` state under `synchronized (groups)` to prevent concurrent `TimSort` data races; added normalization for prefixed hex IDs (e.g., `cnpc_7fffbff9` -> `cnpc_<HEX>`) and `0x...` literals.
- **Fabric/Sponge Mixin Crash Clues (`CrashAnalyzer`)**: Added detection for `Mixin [cfg:Class from mod id]` / `-> cfg:Class from mod id` clues and `Mixin transformation of <class> failed` target extraction; skipped empty `Fabric Mods` / `Mod Launcher` lines in `systemDetails`.
- **Tool Ergonomics (`RegistryInspector`, `WorldScanner`)**: Stripped optional `minecraft:` prefix in `list_registry` (accepting both `item` and `minecraft:item`), and added `limit` as an alias for `maxResults` in `scan_blocks` and `scan_entities`.
- **Tests**: Added live-audit regression tests in `CrashDiagnosisTest.java`.

## [1.6.0] - 2026-12-16

### Intelligent Crash & Bug Diagnosis
- **Structured Crash & Stacktrace Analyzer (`CrashAnalyzer`)**: Parses Minecraft crash reports (`crash-reports/*.txt`), live log throwables, fingerprinted error groups, and raw stacktraces; extracts root-cause exception chains, deobfuscates Intermediary classes/members via `SymbolResolver`, detects Fabric/SpongeMixin handler frames (`handler$...$<modId>$...`) and `Mixin apply for mod ... failed` errors, cross-checks live applied mixins via `ReflectionInspector`, classifies failure archetypes, ranks `suspectedMods` with evidence/confidence, and emits targeted recommendations.
- **Error Fingerprinting & Pre-Error Context Correlation (`ErrorFingerprinter`)**: Hooks into `LogCaptureAppender` to deduplicate recurring `WARN`/`ERROR`/`FATAL` logs and exceptions via stable normalized SHA-256 fingerprints, tracking occurrence counts, severity upgrades, suspected mods, and non-blocking snapshots of preceding `EventMonitor` events, `PacketInspector` packets, and active screen state.
- **Render-Thread Freeze Watchdog & Thread Dumper (`FreezeWatchdog`)**: Tracks `MinecraftMcpMod.onClientTick` heartbeats with a daemon watchdog (`freezeWatchdogEnabled`, `freezeWatchdogThresholdMs=3000` in `McpConfig`) that automatically captures deobfuscated thread dumps, JVM deadlocks, lock owners, and suspected-mod attribution on stalls and emits `client_freeze_detected` events.
- **New MCP Tools, Prompt & Triage Hook**: Added `diagnose_crash`, `query_error_groups`, `capture_thread_dump`, and prompt `debug_crash` in `McpToolRegistrar`; integrated `query_error_groups` and off-thread `diagnose_crash(source='live_errors')` directly into the single-`batch_call` failure-triage bundle in `scripts/mcp_runner_core.py`.
- **Tests**: Added `CrashDiagnosisTest.java` (JUnit) and expanded `scripts/test_mcp_contracts.py` for failure-triage crash diagnosis contracts.

## [1.5.0] - 2026-12-16

### Architecture Hardening (Phase 1), Universal E2E Testing Engine (Phase 2) & Efficiency Upgrades
- **Centralized Mutation Gate & Exclusive TTL Test Leases (`SafetyGuard` + `McpHttpServer`)**: Added `acquire_lease`, `renew_lease`, `release_lease`, `X-Mcmcp-Lease-Token` enforcement (`CLIENT_BUSY_TEST_LEASE`), `SESSION_REQUIRED` guard, and automatic lease-expiry cleanup hooks.
- **Ring Buffer Integrity (`BufferIntegrity`)**: Added monotonic `bufferEpoch`, `oldestId`/`latestId`, `evictedCount`, and explicit `bufferGap`/`gapReason` (`ring_overflow`, `explicit_clear`) across `PacketInspector`, `EventMonitor`, `LogCaptureAppender`, and `HudContextScanner`.
- **Deterministic Movement & Navigation (`ActionSimulator` + `LocalPathfinder`)**: Added monotonic `moveId` propagation, rolling-horizon A* segment replanning beyond 32 blocks, fail-fast `GOAL_BLOCKED` pre-check on loaded chunks, and 40-tick stuck watchdog (`moveState="stuck"`).
- **Token-Efficient Diagnostics (`get_snapshot` + `query_packets`)**: Added `compact=true` and `sections=[...]` projection on `get_snapshot` (plus `hud.bufferEpoch`), and `compact=true` mode on `query_packets`.
- **Phase 2 Universal E2E Runner & Pytest Bridge (`scripts/mcp_*.py`, `specs/`)**: Added canonical v2 compiler, generic predicate operators & subset epsilon matching, multi-buffer watermark auto-injection, buffer-gap truth table, 4-layer `expectError`, preflight `SKIP`/`BLOCKED`, ownership-scoped cleanup (moves, keys, GUI, overlays, persistent scripts), single-`batch_call` auto failure-triage bundle, local PID lock, `--repeat` latency stats, native `pytest --junitxml` bridge, Java-to-Python contract tests (`scripts/test_mcp_contracts.py`), and preset specs (`specs/smoke_readonly.json`, `specs/smoke_singleplayer.json`).

## [1.4.0] - 2026-12-15

### Full Mod UI Control, Session Orchestration, Tick Block Watcher, Registries & E2E Runner
- **Non-Container & Mod Screen Controller (`screen_ui`)**: Inspect live widgets (buttons, EditBoxes, sliders) on any vanilla or mod `Screen`, click by index or text with `before -> after` receipts, edit text fields, or close screens cleanly.
- **Session & Multi-Instance Control (`session_control`)**: List singleplayer saves and multiplayer servers, join/switch worlds or servers, disconnect safely via `mc.level.disconnect(...)` + saving/progress screens, and auto-discover live local client instances (`~/.mcmcp/bridges/*.json`) with automatic stale-PID pruning.
- **Tick-Level Block Watcher (`watch_blocks`)**: Observe bounded 3D regions (`<= 4,096` blocks, `<= 10s`) tick-by-tick and return exact block state transitions for ghost-block and generator debugging.
- **Registry Inspector (`list_registry`)**: Inspect counts and search IDs across 10 live Minecraft/modded registries (`block`, `item`, `entity_type`, `mob_effect`, `sound_event`, `particle_type`, `menu`, `block_entity_type`, `fluid`, `attribute`).
- **Action Recorder & E2E Test Runner (`record_actions` + `scripts/mcp_e2e_runner.py`)**: Record live flows into runnable JSON specs and execute automated E2E specs with bridge auto-discovery and automatic failure screenshots.
- **Enhanced Diagnostics & Local HUD Feedback**:
  - `query_logs` now symbolizes Intermediary logger names and supports `source="crash_reports"` to read recent crash reports directly.
  - `send_chat` supports `localOnly=true` (and `overlay=true` for actionbar) to render client-only feedback without sending server packets.
  - `capture_screenshot` saves under `screenshots/mcmcp/` and supports `marks=true` numbered entity overlays.
  - `manage_scripts` returns explicit error hints on unknown actions; `McpHttpServer` writes PID discovery bridges with automatic port fallback (`+0..+9`).

## [1.3.1] - 2026-12-15

### Hardening, Mixin Accessors, Race-Free Wait & Full 1.21.11 Symbolizer
- **Compile-Time Verified HUD Mixin `@Accessor`s**: Replaced fragile reflection in `HudContextScanner` with Loom-remapped `GuiAccessor` (`title`, `subtitle`, `titleTime`, `overlayMessageString`, `overlayMessageTime`) and `BossHealthOverlayAccessor` (`events`) so titles, actionbar, and bossbars work reliably on Minecraft 1.21.11 with zero modpack collisions.
- **Race-Free `wait_for(sinceSeq)` / `sinceId`**: `EventWaiter` now registers its listener before scanning `HudContextScanner` / `PacketInspector` ring buffers (including `sinceSeq=0`), eliminating missed replies between `send_chat` and `wait_for`, and returns `fromBuffer` plus `latestChatSeq` / `latestPacketId`.
- **Action Receipts Across `interact_gui` & `send_chat`**: Both tools now attach `receipt` metadata (`beforeScreen`, `afterScreen`, `screenChanged`, `beforeContainerId`, `afterContainerId`, `containerChanged`, `carried`, and `chatSeqBefore` for direct handoff to `wait_for`).
- **Schema ↔ Handler Parity Fix**: Fixed action name mismatches so `interact_world` accepts `select_slot`, `attack_entity`, `break_block`, `use_entity` and `interact_gui` accepts `click_pos`, `press_key` alongside legacy aliases.
- **Terrain-Aware 8-Direction A\* (`LocalPathfinder` + `WorldScanner`)**: Upgraded to 8-direction octile A* with strict diagonal corner-clearance, `VoxelShape` height awareness (passable carpets/pressure plates `<= 0.15`, unjumpable fences/walls `> 1.05`), and liquid movement penalty.
- **Full 1.21.11 Symbolizer + Exporter (`scripts/export_mappings.py`)**: `SymbolResolver` now resolves `FabricLoader.getConfigDir()/mcmcp_mappings.tiny.gz` with class-qualified member lookup (`toReadableMember`), annotating fields, methods, objects, and `@MixinMerged` members across `ReflectionInspector`, and exposing stats in `get_status`.
- **Expanded JUnit Suite (13/13 Tests)**: Added tests for race-free `wait_for(sinceSeq)`, 8-dir diagonal A* + fence barrier avoidance, and qualified Tiny v2 member resolution.

## [1.3.0] - 2026-12-15

### Multiplayer Agentic Autonomy, Zero-Polling, Delta State & Skill Mapping
- **Structured Multiplayer HUD & Chat (`get_hud_context`)**: Read sanitized Chat HUD messages (120-entry ring buffer via `ClientReceiveMessageEvents`), Scoreboard Sidebar lines, active Bossbars, and Actionbar/Title text without screenshots. Also available as an opt-in summary inside `get_snapshot(includeHud=true)`.
- **Zero-Polling Event Wait (`wait_for`)**: Event-driven wait running strictly on Java 21 Virtual Threads (never blocking the Minecraft render thread) supporting `gui_open`, `gui_close`, `chat_match` (substring/regex), `packet_seen`, `move_done`, and `world_change`, with immediate `F9` kill-switch abort.
- **Delta Snapshot Mode (`get_snapshot(sinceSeq=N)`)**: Every snapshot now carries a monotonic `seq`. Passing `sinceSeq` returns only changed top-level keys (`changed` + `unchangedKeys`), cutting recurring session token usage by 60–80%.
- **Action Receipts (`before -> after`)**: `interact_world` now attaches a compact `receipt` (`beforeScreen`, `afterScreen`, `screenChanged`, `afterTitle`, `slotChanged`) so agents verify action outcomes in 1 round-trip.
- **2-Tier MCP Skill Mapping (`minecraft://skills/*`)**: Progressive-disclosure playbook registry (`minecraft://skills` index + `perf-audit`, `mixin-conflict`, `server-gui`, `packet-trace`, `rhino-script`, `multiplayer-mod-dev`) with a compact 1-line index in `initialize.instructions` for all MCP clients.
- **Spatial Awareness & Local A\* Pathfinding**: Added `local_map` (compact 2D ASCII walkability/hazard grid `P . ^ v ! #`) and `move_to(pathfind=true)` backed by a bounded 3D A* pathfinder (`<= 2,000` node budget, hazard avoidance) with smoothed camera yaw interpolation (`25°/tick`) for multiplayer anti-cheat safety.
- **Auto-Symbolizer (`1.21.11` Intermediary ↔ Mojang)**: Added `SymbolResolver` with a lightweight core table + optional lazy Tiny v2 (`.tiny`/`.tiny.gz`) loader, annotating `inspect_class`, `inspect_mixins`, and `recentErrors` loggers automatically.
- **Expanded JUnit Suite (10/10 Tests)**: Added unit tests for `SymbolResolver`, `LocalPathfinder`, snapshot delta `sinceSeq`, `HudContextScanner` + `EventWaiter`, `McpSkillRegistry`, and smoothed angle stepping.

## [1.2.0] - 2026-12-14

### Agentic AI DX (10/10 Efficiency & Usability)
- **1-Call Situational Snapshot (`get_snapshot`)**: Combined world/dimension/weather/FPS, player position/rotation/HP/food/held items, crosshair target, open GUI summary, nearest entities, recent `WARN`/`ERROR` logs, and MCP safety/script flags into a single compact (~400-token) response.
- **Multi-Tool Batching (`batch_call`)**: Execute up to 15 MCP tools sequentially in a single HTTP round-trip with per-call `ok`, `elapsedMs`, and `data` results, `stopOnError` support, and nested-batch protection.
- **Compact Default Payloads**: Switched JSON serialization to `COMPACT_GSON`. `get_world_info` now omits `onlinePlayers` by default (`includePlayers=true` to include); `get_player_state` omits raw item components by default (`includeRawComponents=true` to include).
- **MCP 2025-03-26 Full Capabilities**:
  - `initialize` now returns agent `instructions` plus `resources` and `prompts` capabilities.
  - All 31 tools now include MCP `annotations` (`readOnlyHint`, `destructiveHint`, `idempotentHint`, `openWorldHint`).
  - Added 3 MCP Resources (`resources/list`, `resources/read`): `minecraft://snapshot`, `minecraft://status`, `minecraft://guide`.
  - Added 4 MCP Prompts (`prompts/list`, `prompts/get`): `debug_performance`, `debug_mixins_and_mods`, `inspect_network_packets`, `author_live_script`.
- **Self-Healing Errors & Fuzzy Tool Suggestions**: Unknown tool calls return Levenshtein/substring `Did you mean: ...` hints; error payloads automatically set `isError: true` and attach actionable recovery `hint` messages.
- **Reflection Short Aliases**: `inspect_class` and `inspect_mixins` resolve common short aliases (`Minecraft`, `Gui`, `GameRenderer`, `LevelRenderer`, `ClientLevel`, `LocalPlayer`, `Connection`, `Screen`, `Entity`, `Player`) in addition to Mojang/Yarn/Intermediary FQCNs.
- **Python Client & Stdio Bridge Upgrades**: Added `get_snapshot()`, `batch_call()`, and `list_tools()` helpers in `scripts/mcp_client.py`, fixed `host`/`bindHost` config discovery fallback, and added `Origin: http://127.0.0.1` header in `bridge/mcmcp_stdio_bridge.py`.
- **Expanded JUnit Verification**: Added tests covering `initialize.instructions`, tool `annotations`, `resources/read`, `prompts/get`, fuzzy tool typo suggestions, and `isError` auto-hints.

## [1.1.0] - 2026-12-14

### Security, Debugging, Scripting & Clean In-Game UX
- **Security Hardening**: Strict loopback `Origin` validation blocking subdomain spoofing (e.g., `localhost.evil.com`, `127.0.0.1.attacker.io`), constant-time Bearer token verification, 2 MB HTTP body limit (`413`), and session pruning.
- **Persistent Sandboxed JS Scripts (`manage_scripts`)**: Register, list, view logs, and stop persistent tick-based and packet-triggered Rhino JS hooks with enriched `ctx` metadata, `ClassShutter` sandbox enforcement, and instruction/timeout watchdogs.
- **Mixin Inspector (`inspect_mixins`)**: Audit SpongePowered Mixins applied to target Minecraft classes and inspect loaded Fabric mods.
- **Zero-HUD Clean Gameplay**: Disabled the in-game MCP HUD overlay by default (`showHudStatus: false`) so gameplay stays unobstructed while keeping 3D debug gizmos opt-in via `set_overlay`.
- **Packet Inspector Optimization**: Zero-reflection field capture by default on the network hot path (`captureFields=false`) for minimal latency overhead.
- **Emergency Kill Switch (`F9`)**: Instant client-side kill switch hotkey (`F9`) plus `/mcmcp stop` and `/mcmcp resume` commands.
- **Automated Test & Python Debugger Suite**: Added JUnit 5 `McpCoreSecurityAndEngineTest` and standalone Python live debuggers (`scripts/mcp_client.py`, `debug_world_audit.py`, `debug_perf_profiler.py`, `debug_network_packets.py`, `debug_mixins_and_js.py`).

## [1.0.0] - 2026-12-14

### Initial Release
- Embedded localhost Streamable HTTP MCP Server (`http://127.0.0.1:25580/mcp`) inside Minecraft 1.21.11 Fabric client.
- 26 initial MCP tools spanning World/Entity/Block/Chunk/GUI scanning, Universal Debugging (packets, logs, metrics, events, reflection, 3D overlays), Client Action Simulation (`look_at`, `control_key`, `move_to`, `interact_world`, `interact_gui`, `send_chat`, `capture_screenshot`), and sandboxed Mozilla Rhino JS execution (`run_script`).
- Stdio-to-HTTP Python bridge (`bridge/mcmcp_stdio_bridge.py`) with auto-discovery of `config/mcmcp.json` across `.minecraft`, Modrinth App, and Prism Launcher.
- Main-thread safe dispatcher (`MainThreadDispatcher`) with timeout protection and auto-generated Bearer token auth.