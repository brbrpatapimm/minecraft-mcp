# Minecraft MCP v1.4.0 - Universal Client Toolkit

## Overview
Universal MCP v1.4.0 is the definitive client-side toolkit for Minecraft Fabric 1.21.11, providing 34+ production-grade tools for mod development, debugging, and server interaction. Built on Fabric's client API with native Java 21 Virtual Threads, it delivers zero-overhead access to Minecraft's internals while maintaining safety and performance.

## Key Features
- **Efficient Snapshot & Delta**: `get_snapshot(sinceSeq)` with compact delta responses
- **Zero-Polling Event Wait**: `wait_for(event=...)` with zero-polling via Java 21 Virtual Threads
- **HUD & Chat Context**: `get_hud_context` for scoreboard, bossbar, chat, and title inspection
- **Smart Pathfinding**: `move_to(pathfind=true)` with A* and 8-directional movement
- **Auto-Symbolizer**: `inspect_class`/`inspect_mixins` with lazy `.tiny`/`.gz` mappings
- **Action Recording**: `record_actions` with E2E test spec export
- **Multi-Instance Discovery**: `session_control` with bridge discovery and server management
- **Block Change Watcher**: `watch_blocks` for anti-cheat and anti-ghost block detection
- **Registry Inspector**: `list_registry` for deep registry inspection
- **Screen UI Control**: `screen_ui` for inspecting and interacting with mod GUIs

## Quick Start
1. **Start MCP Server**:
   ```bash
   npx wingo-ui@latest add mcmcp
   npx wingo-ui@latest login  # Get Bearer token
   npx wingo-ui@latest start mcmcp
   ```

2. **Connect via MCP**:
   - Use `mcp` command in chat or via `mcp` tool
   - Connect to `http://localhost:25580/mcp` (or auto-discovered port)

3. **Key Tools**:
   - `get_snapshot(includeHud=true)` - Compact world/player snapshot
   - `wait_for(event="chat_match", filter="...", timeoutMs=5000)` - Zero-polling
   - `watch_blocks(x1=0,y1=60,z1=0,x2=16,z2=128,z2=16,durationMs=5000)` - Anti-ghost block detection
   - `screen_ui(action="inspect")` - Inspect mod GUIs
   - `record_actions(start="session1", stop=true)` - Record and export test specs

## Advanced Usage
- **Symbol Resolution**: `inspect_class(net.minecraft.class_1234)` → `net.minecraft.client.TestCustomScreen`
- **Delta Analysis**: `get_snapshot(includeHud=true, sinceSeq=12345)` - See only changed keys
- **E2E Testing**: Use `mcp_e2e_runner.py` with `record_actions` to validate mod workflows
- **Session Management**: `session_control(action="list_worlds")` to discover bridges and servers

## Safety & Security
- **Kill Switch**: `safety_control(action="stop")` for instant termination
- **Read-Only Mode**: `config.readOnlyHint=true` prevents state mutations
- **Token Management**: Secure token handling via `mcmcp_token` environment variable
- **Resource Limits**: Per-tool timeouts and memory guards prevent abuse

## Support & Documentation
- [GitHub Repository](https://github.com/brbrpatapimm/minecraft-mcp)
- [MCP Skill Mapping Index](minecraft://skills)
- [E2E Test Runner Documentation](scripts/mcp_e2e_runner.py)
- [Troubleshooting Guide](docs/troubleshooting.md)