![Minecraft MCP](assets/banner.png)

# Minecraft Universal MCP

[![Release](https://img.shields.io/github/v/release/brbrpatapimm/minecraft-mcp?label=release)](https://github.com/brbrpatapimm/minecraft-mcp/releases/latest)
[![Minecraft](https://img.shields.io/badge/Minecraft-1.21.11-52a535)](https://fabricmc.net/)
[![Fabric](https://img.shields.io/badge/Loader-Fabric%20%E2%89%A50.18.0-dbd0b4)](https://fabricmc.net/)
[![Java](https://img.shields.io/badge/Java-21-f89820)](https://adoptium.net/)
[![MCP](https://img.shields.io/badge/MCP-2025--03--26-0969da)](https://modelcontextprotocol.io/)
[![License](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

Embedded **localhost Model Context Protocol (`2025-03-26`) server** inside the **Minecraft 1.21.11 Fabric** client. Gives AI agents low-latency inspection, universal debugging, mod UI/session control, tick-level block watching, E2E testing, and sandboxed Rhino JS scripting — zero server modifications required.

## Capabilities

- **Token-Efficient State & Wait**: `get_snapshot` supports `sinceSeq` deltas + `includeHud=true`; `batch_call` executes up to 15 calls/RTT; `wait_for` blocks race-free on Java 21 Virtual Threads (`sinceSeq`/`sinceId`).
- **Multiplayer HUD & Diagnostics**: Loom-remapped Mixin `@Accessor` HUD reads (chat, scoreboard, bossbars, actionbar/titles), C2S/S2C packet & event ring buffers, Log4j2 + `crash_reports` queries, Intermediary -> Mojang symbolization, 10 live registries, and 3D world overlays.
- **Mod Screen, Session & Navigation**: Inspect/click/edit widgets on vanilla & modded `Screen`s (`screen_ui`), switch singleplayer/multiplayer sessions (`session_control`), bounded 8-dir `VoxelShape` A* (`move_to`), 2D ASCII walkability maps (`local_map`), and entity-marked screenshots (`capture_screenshot(marks=true)`).
- **Tick Block Watch & E2E Testing**: Per-tick 3D block-state diffing (`watch_blocks`, `<= 4,096` blocks / `<= 10s`), live action recording (`record_actions` -> `config/mcmcp_tests/*.json`), and stdlib E2E runner with failure screenshots (`scripts/mcp_e2e_runner.py`).
- **Sandboxed Rhino 1.8.0 JS**: One-shot evaluation and persistent tick/packet hooks behind `ClassShutter`, instruction quota (`2,000,000`), and timeout (`2,000 ms`).
- **Multi-Instance Auto-Discovery**: Writes `~/.mcmcp/bridge.json` + `~/.mcmcp/bridges/<pid>.json` with automatic port fallback (`25580..25589`) and dead-PID pruning.

## Quick Start

**Requirements:** Java 21 · Minecraft `1.21.11` · Fabric Loader `>=0.18.0` · Fabric API (`0.141.3+1.21.11`).

```powershell
# 1. Build (or grab the JAR from GitHub Releases)
.\gradlew.bat build
# Output: build/libs/minecraft-mcp-1.4.0.jar -> drop into <instance>/mods/

# 2. Optional: export full 1.21.11 Intermediary -> Mojang mappings (~744 KB)
python scripts/export_mappings.py --out "<instance>/config/mcmcp_mappings.tiny.gz"
```

### Connect an MCP Client

**Direct Streamable HTTP:** `POST http://127.0.0.1:25580/mcp` · Header `Authorization: Bearer <authToken>` · Health `GET /health`.

**Stdio Bridge (Claude Desktop / Cursor / Windsurf / Bitter AI):**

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

Auto-discovers `~/.mcmcp/bridge.json`, then falls back to `config/mcmcp.json` in `.minecraft`, Modrinth App, and Prism Launcher.
Overrides: `--url`, `--token`, `--config`, or env vars `MCMCP_URL`, `MCMCP_TOKEN`, `MCMCP_INSTANCE`, `MCMCP_CONFIG`, `MCMCP_TIMEOUT_SEC` (default `15`).

## MCP Surface (39 Tools · 10 Resources · 4 Prompts)

| Category | Count | Tools |
|---|---|---|
| Fast-Start, Batch & Wait | 3 | `get_snapshot` (`sinceSeq`, `includeHud`), `batch_call`, `wait_for` |
| Status & Safety | 2 | `get_status`, `safety_control` |
| World, HUD, GUI & Watch | 11 | `get_player_state`, `get_world_info`, `get_hud_context`, `local_map`, `scan_entities`, `scan_blocks`, `get_block_at`, `raycast`, `get_chunk_summary`, `inspect_gui`, `watch_blocks` |
| Debugger & Registries | 11 | `get_metrics`, `query_logs` (`live`, `crash_reports`), `query_packets`, `query_events`, `list_mods`, `list_registry`, `inspect_object`, `inspect_class`, `inspect_mixins`, `set_overlay`, `clear_overlay` |
| Action, UI & Session | 10 | `look_at`, `control_key`, `move_to`, `interact_world`, `interact_gui`, `screen_ui`, `session_control`, `record_actions`, `send_chat` (`localOnly`, `overlay`), `capture_screenshot` (`marks`) |
| Live JS Scripting | 2 | `run_script`, `manage_scripts` |

- **Resources (10):** `minecraft://snapshot`, `minecraft://status`, `minecraft://guide`, `minecraft://skills` + 6 playbooks (`perf-audit`, `mixin-conflict`, `server-gui`, `packet-trace`, `rhino-script`, `multiplayer-mod-dev`).
- **Prompts (4):** `debug_performance`, `debug_mixins_and_mods`, `inspect_network_packets`, `author_live_script`.

## Architecture

```mermaid
flowchart LR
    Client["MCP Client (HTTP or Stdio Bridge)"] --> HTTP["127.0.0.1:25580/mcp (+0..+9)"]
    HTTP --> Guard["Bearer Auth · Loopback Origin · 2 MB Cap · F9 Kill Switch"]
    Guard --> DX["Agentic Layer (Snapshot/Delta · Batch · Virtual-Thread Wait · Skills)"]
    DX --> Main["MainThreadDispatcher (Render-Thread Safe, 5s Timeout)"]
    Main --> Read["World / HUD / Mixin / Packet / Log / Registry Inspectors"]
    Main --> Write["Input / A* / Screen UI / Session / Recorder / Rhino JS Sandbox"]
```

## Configuration, Security & Commands

Generated on first launch at `config/mcmcp.json` (non-loopback `host` values are forcibly overridden to `127.0.0.1`):

| Key | Default | Purpose |
|---|---|---|
| `enabled` / `host` / `port` | `true` / `127.0.0.1` / `25580` | Server bind (auto-fallback `+0..+9`) |
| `requireAuth` / `authToken` | `true` / `mcmcp_<random>` | Constant-time Bearer token auth |
| `allowScripts` / `allowInputSimulation` / `allowReflection` / `allowUiControl` | `true` | Granular capability toggles |
| `writeDiscoveryFile` / `instanceName` / `showHudStatus` | `true` / `""` / `false` | Bridge discovery & optional HUD badge |
| `mainThreadTimeoutMs` / `scriptTimeoutMs` / `scriptInstructionLimit` | `5000` / `2000` / `2000000` | Thread & Rhino JS watchdog limits |
| `capturePacketFieldsByDefault` / `*BufferSize` (log, packet, event) | `false` / `2000` | Packet field capture & ring buffer caps |

- **Emergency Kill Switch:** Press **`F9`** in-game or call `safety_control(action="stop")` to halt all keys, movement, and scripts immediately.
- **Client Commands:** `/mcmcp status` · `/mcmcp stop` · `/mcmcp resume` · `/mcmcp token [regenerate]` · `/mcmcp clear`.

## Python Scripts (`scripts/`)

Stdlib-only utilities (no external `pip` packages):

- `mcp_client.py` — Reusable JSON-RPC client (`get_snapshot`, `batch_call`, `list_tools`, `call_tool`).
- `mcp_e2e_runner.py` — Run recorded/custom JSON E2E specs with auto-discovery & failure screenshots: `python scripts/mcp_e2e_runner.py config/mcmcp_tests/<spec>.json`.
- `export_mappings.py` — Export Loom 1.21.11 Intermediary -> Mojang Tiny v2 mappings.
- `debug_world_audit.py` · `debug_perf_profiler.py` · `debug_network_packets.py` · `debug_mixins_and_js.py` — Ready-to-run diagnostic audits.

## License

MIT — see [LICENSE](LICENSE).