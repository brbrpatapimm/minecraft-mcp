#!/usr/bin/env python3
"""
Java-to-Python Contract Tests for Minecraft Universal MCP.

Uses real JSON payload shapes captured directly from the live Fabric 1.21.11
mod (`minecraft-mcp-1.4.0.jar`) so schema drift between Java tools and the
Python Phase 2 testing engine is caught immediately in unit CI.
"""

from __future__ import annotations

import json
import sys
import unittest
from pathlib import Path
from typing import Any, Dict, List

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from mcp_client import MinecraftMcpClient
from mcp_runner_core import STATUS_EXIT_CODES, TestRunnerEngine, TestStatus
from test_mcp_phase2 import FlexibleMockMcpServer


def make_live_java_contract_handler(
    *,
    singleplayer: bool = False,
    dimension: str = "minecraft:skills-world",
    allow_input_simulation: bool = True,
    fail_on_tool: str | None = None,
) -> tuple[Dict[str, Any], Any]:
    """Return (state, tool_handler) mirroring exact Fabric 1.21.11 Java JSON schemas."""
    state: Dict[str, Any] = {
        "leaseActive": False,
        "leaseId": 0,
        "leaseEpoch": 0,
        "leaseToken": None,
        "overlays": {"user_existing_ov"},
        "scripts": {"user_existing_script"},
        "heldKeys": {"sprint": True},
        "clearedOverlays": [],
        "stoppedScripts": [],
        "releasedKeys": [],
        "cancelledMoves": [],
    }

    def handler(tool: str, args: Dict[str, Any], hdrs: Dict[str, str]) -> Dict[str, Any]:
        if fail_on_tool and tool == fail_on_tool:
            return {
                "ok": False,
                "errorCode": "SIMULATED_CONTRACT_FAILURE",
                "error": f"Simulated failure in {tool}",
                "_isError": True,
            }

        if tool == "safety_control":
            act = args.get("action")
            if act == "acquire_lease":
                if not hdrs.get("mcp-session-id"):
                    return {
                        "ok": False,
                        "error": "acquire_lease requires an active initialized Mcp-Session-Id.",
                        "errorCode": "SESSION_REQUIRED",
                    }
                if state["leaseActive"]:
                    return {
                        "ok": False,
                        "error": "Minecraft client is currently locked by another active test lease.",
                        "errorCode": "CLIENT_BUSY_TEST_LEASE",
                        "remainingMs": 5000,
                        "leaseEpoch": state["leaseEpoch"],
                    }
                state["leaseActive"] = True
                state["leaseId"] += 1
                state["leaseEpoch"] += 1
                state["leaseToken"] = f"tok-java-{state['leaseId']}"
                return {
                    "ok": True,
                    "action": "acquire_lease",
                    "leaseId": state["leaseId"],
                    "leaseEpoch": state["leaseEpoch"],
                    "leaseToken": state["leaseToken"],
                    "ttlMs": int(args.get("ttlMs", 8000)),
                    "remainingMs": int(args.get("ttlMs", 8000)),
                }
            if act == "renew_lease":
                return {
                    "ok": True,
                    "action": "renew_lease",
                    "leaseId": state["leaseId"],
                    "leaseEpoch": state["leaseEpoch"],
                    "ttlMs": int(args.get("ttlMs", 8000)),
                    "remainingMs": int(args.get("ttlMs", 8000)),
                }
            if act == "release_lease":
                state["leaseActive"] = False
                state["leaseToken"] = None
                return {"ok": True, "action": "release_lease", "released": True, "leaseId": state["leaseId"]}
            return {"ok": False, "error": f"Unknown safety_control action: {act}"}

        if tool == "get_status":
            return {
                "ok": True,
                "minecraftVersion": "1.21.11",
                "endpoint": "http://127.0.0.1:25580/mcp",
                "toolCount": 39,
                "killSwitch": False,
                "totalRequests": 42,
                "activeScripts": 0,
                "persistentScripts": 0,
                "packetCaptureEnabled": True,
                "packetFieldCaptureEnabled": False,
                "config": {
                    "allowInputSimulation": allow_input_simulation,
                    "allowScripts": True,
                    "allowReflection": True,
                    "showHudStatus": False,
                    "requireAuth": True,
                },
                "actionState": {
                    "allowInputSimulation": allow_input_simulation,
                    "moveStatus": "idle",
                    "heldKeys": dict(state["heldKeys"]),
                },
                "lease": {
                    "leaseEpoch": state["leaseEpoch"],
                    "active": state["leaseActive"],
                    "leaseId": state["leaseId"] if state["leaseActive"] else 0,
                    "remainingMs": 5000 if state["leaseActive"] else 0,
                },
            }

        if tool == "get_snapshot":
            # Exact live Java schema: world.singleplayer (NOT isSingleplayer), no top-level 'hud' key
            return {
                "ok": True,
                "seq": 10,
                "inWorld": True,
                "fps": 60,
                "world": {
                    "singleplayer": singleplayer,
                    "serverIp": "" if singleplayer else "cf.akumamc.net",
                    "ping": 0 if singleplayer else 221,
                    "dimension": dimension,
                    "dayTime": 6000,
                    "raining": False,
                    "thundering": False,
                    "entityCount": 120,
                    "loadedChunks": 169,
                    "onlinePlayerCount": 1 if singleplayer else 245,
                },
                "player": {
                    "name": "Legendaryyyyyyy",
                    "pos": {"x": -23.257, "y": -36.0, "z": 57.927},
                    "yaw": 111.9,
                    "pitch": 4.25,
                    "health": 20.0,
                    "maxHealth": 20.0,
                    "food": 20,
                    "onGround": True,
                    "selectedSlot": 0,
                    "mainHand": {"id": "minecraft:diamond_sword", "count": 1},
                    "activeEffects": [],
                },
                "nearbyEntities": [],
                "nearbyEntityTotal": 0,
                "recentErrors": [],
            }

        if tool == "get_hud_context":
            return {
                "ok": True,
                "latestChatSeq": 32,
                "oldestChatSeq": 1,
                "chatBuffered": 32,
                "chatCapacity": 200,
                "bufferEpoch": 2,
                "evictedCount": 0,
                "bufferGap": False,
                "chat": [],
            }

        if tool == "get_player_state":
            return {
                "ok": True,
                "name": "Legendaryyyyyyy",
                "dimension": dimension,
                "pos": {"x": -23.257, "y": -36.0, "z": 57.927},
                "blockPos": {"x": -24, "y": -36, "z": 57},
                "health": 20.0,
                "maxHealth": 20.0,
                "food": 20,
                "selectedSlot": 0,
                "inventory": [
                    {"empty": False, "id": "minecraft:diamond_sword", "count": 1, "name": "Champion Sword", "slot": 0},
                    {"empty": False, "id": "minecraft:diamond_axe", "count": 1, "name": "Champion Axe", "slot": 1},
                ],
            }

        if tool == "get_block_at":
            # Exact live Java schema: 'id' (NOT 'block')
            return {
                "ok": True,
                "pos": {"x": args.get("x", 0), "y": args.get("y", 0), "z": args.get("z", 0)},
                "id": "minecraft:iron_ore",
                "skyLight": 0,
                "blockLight": 0,
                "isSolid": True,
                "fluid": "minecraft:empty",
                "biome": "minecraft:plains",
            }

        if tool == "get_metrics":
            # Exact live Java schema: frameTimes.{avgMs,p95Ms,p99Ms} (NOT frameTimeMs.*)
            return {
                "ok": True,
                "fps": 48,
                "frameTimes": {
                    "samples": 240,
                    "avgMs": 8.057,
                    "minMs": 4.989,
                    "p50Ms": 7.161,
                    "p95Ms": 12.781,
                    "p99Ms": 24.699,
                    "maxMs": 27.935,
                },
            }

        if tool == "scan_entities":
            return {
                "ok": True,
                "radius": float(args.get("radius", 16)),
                "totalMatched": 1,
                "returned": 1,
                "entities": [
                    {
                        "id": 6680749,
                        "uuid": "2d14d9d3-d329-4923-a115-8324ae45cdf5",
                        "type": "minecraft:rabbit",
                        "class": "net.minecraft.class_1463",
                        "name": "Accelerator Pet",
                        "distance": 4.365,
                        "pos": {"x": -19.657, "y": -36.0, "z": 60.394},
                    }
                ],
            }

        if tool == "screen_ui":
            return {"ok": True, "allowUiControl": True, "hasScreen": False}

        if tool == "query_packets":
            return {
                "ok": True,
                "captureEnabled": True,
                "buffered": 2000,
                "capacity": 2000,
                "latestId": 56336,
                "oldestId": 54337,
                "bufferEpoch": 1,
                "evictedCount": 54336,
                "bufferGap": False,
                "packets": [
                    {
                        "id": 56336,
                        "timestampMs": 1797378124180,
                        "direction": "S2C",
                        "packetId": "minecraft:bundle",
                        "className": "net.minecraft.class_8042",
                    }
                ],
            }

        if tool == "query_logs":
            min_lvl = str(args.get("minLevel", "INFO")).upper()
            entries = (
                []
                if min_lvl == "FATAL"
                else [{"id": 197, "level": "WARN", "logger": "ChatComponent", "message": "Sample warn log"}]
            )
            return {
                "ok": True,
                "source": "live",
                "attached": True,
                "buffered": 197,
                "capacity": 2000,
                "latestId": 197,
                "oldestId": 1,
                "bufferEpoch": 1,
                "evictedCount": 0,
                "bufferGap": False,
                "entries": entries,
            }

        if tool == "query_events":
            return {
                "ok": True,
                "buffered": 500,
                "capacity": 2000,
                "latestId": 500,
                "oldestId": 1,
                "bufferEpoch": 1,
                "evictedCount": 0,
                "bufferGap": False,
                "events": [{"id": 500, "type": "game_message", "data": {"message": "hello"}}],
            }

        if tool == "wait_for":
            ev = args.get("event")
            if ev == "chat_match":
                return {
                    "ok": True,
                    "event": "chat_match",
                    "matched": False,
                    "timedOut": True,
                    "bufferEpoch": 2,
                    "bufferGap": False,
                }
            if ev == "move_done":
                return {
                    "ok": True,
                    "event": "move_done",
                    "matched": True,
                    "moveId": args.get("moveId"),
                    "moveStatus": "arrived",
                    "succeeded": True,
                    "terminal": True,
                }
            return {"ok": True, "matched": True}

        if tool == "move_to":
            if args.get("cancel"):
                state["cancelledMoves"].append(args.get("moveId"))
                return {"ok": True, "cancelled": True, "moveId": args.get("moveId")}
            return {"ok": True, "moveId": 77, "moveStatus": "moving"}

        if tool == "control_key":
            act = args.get("action")
            key = str(args.get("key", ""))
            if act == "hold":
                state["heldKeys"][key] = True
            elif act == "release":
                state["heldKeys"].pop(key, None)
                state["releasedKeys"].append(key)
            return {"ok": True, "action": act, "key": key}

        if tool == "set_overlay":
            ov_id = str(args.get("id", "default"))
            state["overlays"].add(ov_id)
            return {"ok": True, "message": "3D overlay set", "id": ov_id, "type": "BOX", "activeShapes": len(state["overlays"])}

        if tool == "clear_overlay":
            ov_id = args.get("id")
            if ov_id:
                removed = str(ov_id) in state["overlays"]
                state["overlays"].discard(str(ov_id))
                state["clearedOverlays"].append(str(ov_id))
                return {"ok": True, "removed": removed}
            state["overlays"].clear()
            return {"ok": True, "removed": True}

        if tool == "run_script":
            sid = str(args.get("name", "script_1"))
            if args.get("persistent"):
                state["scripts"].add(sid)
            return {"ok": True, "id": sid, "persistent": bool(args.get("persistent")), "running": bool(args.get("persistent"))}

        if tool == "manage_scripts":
            if args.get("action") == "stop":
                sid = str(args.get("id", ""))
                state["scripts"].discard(sid)
                state["stoppedScripts"].append(sid)
            return {"ok": True}

        if tool == "record_actions":
            if args.get("action") == "start":
                return {"ok": True, "recording": True}
            return {
                "ok": True,
                "recording": False,
                "name": "recorded_flow",
                "stepCount": 0,
                "maxSteps": 250,
                "truncated": False,
                "droppedSteps": 0,
                "steps": [],
                "wasRecording": True,
            }

        if tool == "query_error_groups":
            return {
                "ok": True,
                "totalGroups": 1,
                "totalOccurrences": 3,
                "matched": 1,
                "returned": 1,
                "groups": [
                    {
                        "fingerprint": "a1b2c3d4e5f6",
                        "level": "ERROR",
                        "count": 3,
                        "logger": "net.minecraft.class_757",
                        "readableLogger": "net.minecraft.client.renderer.GameRenderer",
                        "exceptionClass": "java.lang.NullPointerException",
                        "category": "MIXIN_CONFLICT_OR_INJECTION",
                        "suspectedMods": ["examplemod"],
                        "sampleMessage": "Render mixin hook threw NPE",
                    }
                ],
            }

        if tool == "diagnose_crash":
            return {
                "ok": True,
                "found": True,
                "sourceType": "live_errors",
                "category": "MIXIN_CONFLICT_OR_INJECTION",
                "rootCauseClass": "java.lang.NullPointerException",
                "rootCauseMessage": "Cannot invoke method on null",
                "suspectedMods": [{"modId": "examplemod", "score": 95, "confidence": "high"}],
                "summary": "[MIXIN_CONFLICT_OR_INJECTION] java.lang.NullPointerException | top suspect: examplemod",
                "recommendations": ["Inspect target class mixins with inspect_mixins"],
            }

        if tool == "capture_screenshot":
            return {"ok": True, "path": "screenshots/contract_fail.png"}

        return {"ok": True}

    return state, handler


class TestJavaPythonContracts(unittest.TestCase):
    def test_preset_specs_against_real_java_schemas(self) -> None:
        readonly_spec = json.loads((REPO_ROOT / "specs" / "smoke_readonly.json").read_text(encoding="utf-8"))
        sp_spec = json.loads((REPO_ROOT / "specs" / "smoke_singleplayer.json").read_text(encoding="utf-8"))

        # 1. Readonly spec on live multiplayer contract -> PASS + auto-clears ONLY its owned overlay
        state_mp, handler_mp = make_live_java_contract_handler(singleplayer=False)
        with FlexibleMockMcpServer(handler_mp) as srv:
            client = MinecraftMcpClient(url=srv.url, token="t")
            rep = TestRunnerEngine(client).run_spec(readonly_spec)
            self.assertEqual(rep["status"], TestStatus.PASS, rep)
            self.assertEqual(rep["bufferCursors"]["chatSeq"], 32)
            self.assertEqual(rep["bufferCursors"]["chatEpoch"], 2)
            self.assertIn("mcmcp_smoke_readonly_ov", state_mp["clearedOverlays"])
            self.assertIn("user_existing_ov", state_mp["overlays"])
            self.assertTrue(rep["cleanup"]["performed"])

            # 2. Singleplayer spec on live multiplayer contract -> SKIP without acquiring lease
            skip_rep = TestRunnerEngine(MinecraftMcpClient(url=srv.url, token="t")).run_spec(sp_spec)
            self.assertEqual(skip_rep["status"], TestStatus.SKIP, skip_rep)
            self.assertEqual(skip_rep["exitCode"], 0)
            self.assertFalse(skip_rep["lease"]["acquired"])

        # 3. Singleplayer spec on singleplayer contract -> PASS + auto-releases sneak & clears overlay, preserves sprint
        state_sp, handler_sp = make_live_java_contract_handler(singleplayer=True, dimension="minecraft:overworld")
        with FlexibleMockMcpServer(handler_sp) as srv:
            rep = TestRunnerEngine(MinecraftMcpClient(url=srv.url, token="t")).run_spec(sp_spec)
            self.assertEqual(rep["status"], TestStatus.PASS, rep)
            self.assertIn("sneak", state_sp["releasedKeys"])
            self.assertNotIn("sprint", state_sp["releasedKeys"])
            self.assertIn("mcmcp_smoke_sp_ov", state_sp["clearedOverlays"])
            self.assertIn("user_existing_ov", state_sp["overlays"])

    def test_preflight_enforces_nested_config_flags(self) -> None:
        _state, handler = make_live_java_contract_handler(allow_input_simulation=False)
        with FlexibleMockMcpServer(handler) as srv:
            rep = TestRunnerEngine(MinecraftMcpClient(url=srv.url, token="t")).run_spec({
                "schemaVersion": 2,
                "name": "nested_config_block",
                "preflight": {"requireInputSimulation": True},
                "steps": [{"tool": "get_status"}],
            })
            self.assertEqual(rep["status"], TestStatus.BLOCKED, rep)
            self.assertEqual(rep["exitCode"], STATUS_EXIT_CODES[TestStatus.BLOCKED])
            self.assertTrue(any("allowInputSimulation=False" in f for f in rep["preflight"]["failures"]))

    def test_ownership_cleanup_tracks_overlays_and_persistent_scripts(self) -> None:
        state, handler = make_live_java_contract_handler(singleplayer=True)
        with FlexibleMockMcpServer(handler) as srv:
            rep = TestRunnerEngine(MinecraftMcpClient(url=srv.url, token="t")).run_spec({
                "schemaVersion": 2,
                "name": "overlay_and_script_cleanup",
                "steps": [
                    {"tool": "set_overlay", "arguments": {"id": "owned_ov_1", "text": "x"}},
                    {"tool": "run_script", "arguments": {"name": "owned_script_1", "code": "1", "persistent": True}},
                ],
            })
            self.assertEqual(rep["status"], TestStatus.PASS, rep)
            self.assertEqual(state["clearedOverlays"], ["owned_ov_1"])
            self.assertEqual(state["stoppedScripts"], ["owned_script_1"])
            self.assertIn("user_existing_ov", state["overlays"])
            self.assertIn("user_existing_script", state["scripts"])

    def test_single_batch_auto_failure_triage_bundle(self) -> None:
        _state, handler = make_live_java_contract_handler(singleplayer=False, fail_on_tool="get_block_at")
        with FlexibleMockMcpServer(handler) as srv:
            rep = TestRunnerEngine(MinecraftMcpClient(url=srv.url, token="t")).run_spec({
                "schemaVersion": 2,
                "name": "failure_triage_bundle",
                "screenshotOnFailure": True,
                "steps": [{"assertBlock": {"x": 0, "y": 64, "z": 0, "block": "minecraft:stone"}}],
            })
            self.assertEqual(rep["status"], TestStatus.ERROR, rep)
            ev = rep["results"][0].get("failureEvidence") or {}
            self.assertEqual(ev.get("screenshot"), "screenshots/contract_fail.png")
            self.assertTrue(ev.get("recentWarnLogs"))
            self.assertTrue(ev.get("recentEvents"))
            self.assertTrue(ev.get("recentPackets"))
            self.assertEqual(ev.get("recentPackets")[0].get("packetId"), "minecraft:bundle")
            self.assertEqual(ev.get("screen", {}).get("hasScreen"), False)
            self.assertEqual(ev.get("world", {}).get("singleplayer"), False)
            self.assertEqual(ev.get("player", {}).get("name"), "Legendaryyyyyyy")
            self.assertEqual(ev.get("fps"), 60)
            self.assertTrue(ev.get("errorGroups"))
            self.assertEqual(ev.get("errorGroups")[0].get("fingerprint"), "a1b2c3d4e5f6")
            self.assertEqual(ev.get("crashDiagnosis", {}).get("category"), "MIXIN_CONFLICT_OR_INJECTION")
            self.assertEqual(ev.get("crashDiagnosis", {}).get("suspectedMods")[0].get("modId"), "examplemod")

            # Confirm triage evidence used a single batch_call (not 5 separate HTTP tool calls)
            batch_calls = [c for c in srv.recorded_calls if c["tool"] == "batch_call"]
            self.assertGreaterEqual(len(batch_calls), 2)  # 1 seed + 1 failure triage


if __name__ == "__main__":
    unittest.main()