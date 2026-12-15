# Minecraft Universal MCP (Fabric 1.21.11)

Embedded **localhost MCP (Model Context Protocol 2025-03-26) Server** running inside the **Minecraft 1.21.11 Fabric** client. Gives AI agents fast, token-efficient live inspection, universal debugging, mod UI/session control, tick-level block watching, registry inspection, visual 3D overlays, action recording/E2E testing, and sandboxed JavaScript scripting without modifying server files.

## Architecture

```mermaid
flowchart LR
    Client["AI Client (Claude / Cursor / Bitter AI)"] -->|Direct Streamable HTTP| HTTP["http://127.0.0.1:25580/mcp (+0..+9 fallback)"]
    Client -->|Stdio MCP| Bridge["bridge/mcmcp_stdio_bridge.py"]
    Bridge -->|Auto-discovery ~/.mcmcp/bridge.json| HTTP
    HTTP --> Guard["Auth + Loopback Origin Guard + F9 Kill Switch"]
    Guard --> Fast["Agentic DX Layer (get_snapshot, batch_call, wait_for, Resources, Prompts)"]
    Fast --> Dispatch["MainThreadDispatcher (Safe Render-Thread Bridge)"]
    Dispatch --> Scan["World, HUD, GUI & Tick Block Watcher"]
    Dispatch --> Debug["Universal Debugger (Packets, Mixins, Logs/Crashes, Registries, Profiler, 3D Overlay)"]
    Dispatch --> Act["Action, Screen UI, Session & Recorder Controllers"]
    Dispatch --> JS["Sandboxed Rhino JS Engine (One-Shot + Persistent Tick/Packet Hooks)"]
```

## Key Highlights (v1.4.0)

- **1-Call Orientation & Delta Mode (`get_snapshot`)**: Fetch world, player, crosshair, GUI, nearby entities, optional compact HUD (`includeHud=true`), recent `WARN`/`ERROR` logs (auto-symbolized), and MCP safety flags — plus `sinceSeq` delta updates that send only changed keys.
- **Non-Container & Mod Screen Control (`screen_ui`)**: Inspect live widgets (buttons, `EditBox` inputs, sliders) on any vanilla or modded `Screen`, click by index or text with `before -> after` receipts, edit text fields, or close screens cleanly.
- **Session & Multi-Instance Discovery (`session_control`)**: List singleplayer saves and multiplayer servers, join/switch worlds or servers, disconnect cleanly via `mc.level.disconnect(...)` + saving/progress screens, and auto-discover live local client bridges (`~/.mcmcp/bridges/*.json`) with automatic dead-PID pruning and port fallback (`+0..+9`).
- **Tick-Level Block Watcher (`watch_blocks`) & Registry Inspector (`list_registry`)**: Watch bounded 3D regions (`<= 4,096` blocks, `<= 10s`) tick-by-tick for exact block state changes (ghost blocks, server generators), and query counts or IDs across 10 live vanilla/modded registries.
- **Action Recording & E2E Runner (`record_actions`, `scripts/mcp_e2e_runner.py`)**: Record live client flows into runnable JSON specs under `config/mcmcp_tests/` and run automated E2E verification with bridge auto-discovery and automatic failure screenshots.
- **Multiplayer HUD, Race-Free Wait & Local Feedback (`get_hud_context`, `wait_for`, `send_chat`)**: Read sanitized Chat HUD, Scoreboard Sidebar, Bossbars, and Actionbar/Titles via Loom-remapped Mixin `@Accessor`s; wait race-free on Java 21 Virtual Threads (`sinceSeq`/`sinceId`); and render client-only HUD feedback via `send_chat(localOnly=true, overlay=true)` without sending server packets.
- **Diagnostics, Symbolizer & Visual Markers (`query_logs`, `capture_screenshot`)**: Live Log4j2 capture with Intermediary-to-Mojang logger symbolization (`scripts/export_mappings.py` -> `config/mcmcp_mappings.tiny.gz`), `query_logs(source="crash_reports")` for recent crash dumps, and `capture_screenshot(marks=true)` saved under `screenshots/mcmcp/` with numbered entity overlays.
- **Spatial Awareness & 8-Dir Terrain A\* (`local_map`, `move_to(pathfind=true)`)**: Compact 2D ASCII walkability grid (`P . ^ v ! #`) and bounded 8-direction A* with corner-clearance, `VoxelShape` carpet/fence/wall/liquid awareness, smoothed yaw (`25°/tick`), and hazard avoidance.
- **2-Tier MCP Skill Mapping (`minecraft://skills/*`)**: Progressive-disclosure playbooks (`perf-audit`, `mixin-conflict`, `server-gui`, `packet-trace`, `rhino-script`, `multiplayer-mod-dev`) portable across every MCP client.
- **Hardened Local-Only Security**: Forced loopback binding (`127.0.0.1`), anti-spoofing `Origin` validation, constant-time Bearer token auth, 2 MB body cap, Rhino `ClassShutter` + instruction/timeout watchdog, and instant **F9** emergency kill switch.

## Build & Install

Requires **JDK 21** and **Fabric Loader + Fabric API (1.21.11)**.

```powershell
.\gradlew.bat build
```

Install the remapped JAR into your Fabric 1.21.11 `mods/` folder:
- `build/libs/minecraft-mcp-1.4.0.jar`

Optional full 1.21.11 Intermediary -> Mojang symbolizer (10k+ classes, 81k+ fields/methods, ~744 KB):
```powershell
python scripts/export_mappings.py --out "<instance>/config/mcmcp_mappings.tiny.gz"
```

## Configuration & Security

On first launch, the mod creates `config/mcmcp.json` with an auto-generated bearer token (`mcmcp_...`) and writes discovery metadata to `~/.mcmcp/bridge.json` (plus `~/.mcmcp/bridges/<pid>.json`):

```json
{
  "enabled": true,
  "host": "127.0.0.1",
  "port": 25580,
  "authToken": "mcmcp_<auto-generated>",
  "requireAuth": true,
  "allowScripts": true,
  "allowInputSimulation": true,
  "allowReflection": true,
  "allowUiControl": true,
  "writeDiscoveryFile": true,
  "instanceName": "",
  "showHudStatus": false,
  "mainThreadTimeoutMs": 5000,
  "scriptInstructionLimit": 2000000,
  "scriptTimeoutMs": 2000
}
```

- **Loopback-only binding**: non-loopback hosts are forcibly overridden to `127.0.0.1`.
- **Emergency Kill Switch**: Press **`F9`** in-game or run **`/mcmcp stop`** to immediately halt all simulated keys, movement goals, and scripts. Run **`/mcmcp resume`** (or press **`F9`** again) to resume.
- **In-game Commands**:
  - `/mcmcp status` — Show endpoint URL, tool count, kill switch, and request count
  - `/mcmcp stop` — Activate emergency kill switch
  - `/mcmcp resume` — Resume MCP actions & scripts
  - `/mcmcp token` — Display current bearer token (`/mcmcp token regenerate` to rotate)
  - `/mcmcp clear` — Clear all 3D overlays and ring buffers

## Connecting an MCP Client

### Option A: Direct Streamable HTTP
- Endpoint: `http://127.0.0.1:25580/mcp` (or auto-discovered port in `~/.mcmcp/bridge.json`)
- Header: `Authorization: Bearer <authToken from config/mcmcp.json>`
- Health check: `GET http://127.0.0.1:25580/health`

### Option B: Stdio Bridge (Claude Desktop / Cursor / Bitter AI / Windsurf)

```json
{
  "mcpServers": {
    "minecraft": {
      "command": "python",
      "args": ["/path/to/minecraft-mcp/bridge/mcmcp_stdio_bridge.py"]
    }
  }
}
```

The bridge automatically discovers `~/.mcmcp/bridge.json` first, then falls back to `config/mcmcp.json` across `.minecraft`, Modrinth App profiles, and Prism Launcher instances (or override with `--url`, `--token`, `--config`, or `MCMCP_*` env vars).

## MCP Catalog (39 Tools, 10 Resources, 4 Prompts)

### Tools (39)

| Category | Tools |
|---|---|
| Agentic Fast-Start, Batching & Wait (3) | `get_snapshot` (`sinceSeq` & `includeHud`), `batch_call`, `wait_for` |
| Status & Safety (2) | `get_status`, `safety_control` |
| World / Entity / HUD / Spatial Scan (11) | `get_player_state`, `get_world_info`, `get_hud_context`, `local_map`, `scan_entities`, `scan_blocks`, `get_block_at`, `raycast`, `get_chunk_summary`, `inspect_gui`, `watch_blocks` |
| Universal Debugger & Registries (11) | `get_metrics`, `query_logs` (`live` & `crash_reports`), `query_packets`, `query_events`, `list_mods`, `list_registry`, `inspect_object`, `inspect_class`, `inspect_mixins`, `set_overlay`, `clear_overlay` |
| Action, Mod UI, Session & Recorder (10) | `look_at`, `control_key`, `move_to`, `interact_world`, `interact_gui`, `screen_ui`, `session_control`, `record_actions`, `send_chat` (`localOnly` & `overlay`), `capture_screenshot` (`marks`) |
| Live JS Scripting (2) | `run_script`, `manage_scripts` |

### Resources (10)
- `minecraft://snapshot` — Compact live JSON snapshot of world, player, crosshair, open GUI, nearby entities, and MCP flags
- `minecraft://status` — Current MCP server version, endpoint, safety flags, kill switch, and script counts
- `minecraft://guide` — Concise Markdown agent quickstart cheat sheet
- `minecraft://skills` — 2-tier skill catalog index (`minecraft://skills/perf-audit`, `mixin-conflict`, `server-gui`, `packet-trace`, `rhino-script`, `multiplayer-mod-dev`)

### Prompts (4)
- `debug_performance` — Fast multi-tool FPS, frame-time, chunk hotspot, and error log audit
- `debug_mixins_and_mods` — Inspect Fabric mods and SpongePowered Mixins on a target class
- `inspect_network_packets` — Capture and analyze live C2S/S2C packet rates safely
- `author_live_script` — Write and verify a sandboxed Rhino JS one-shot or persistent hook

## Python Scripts (`scripts/`)

Stdlib-only Python scripts:
- `scripts/mcp_client.py` — Reusable HTTP JSON-RPC client (`get_snapshot`, `batch_call`, `list_tools`, `call_tool`)
- `scripts/mcp_e2e_runner.py` — Automated E2E JSON test spec runner with bridge auto-discovery and failure screenshots
- `scripts/export_mappings.py` — Export 1.21.11 Loom Intermediary -> Mojang Tiny v2 mappings for `SymbolResolver`
- `scripts/debug_world_audit.py` — World, player, entity, block-entity, raycast, GUI, and chunk hotspot audit
- `scripts/debug_perf_profiler.py` — Multi-sample FPS, heap/GC churn, event, and error log profiler
- `scripts/debug_network_packets.py` — Live C2S/S2C packet rate & hotspot analyzer
- `scripts/debug_mixins_and_js.py` — Mixin conflict auditor + Rhino JS sandbox & persistent tick monitor check

## License

MIT — see [LICENSE](LICENSE).