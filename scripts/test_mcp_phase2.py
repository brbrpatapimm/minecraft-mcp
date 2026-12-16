#!/usr/bin/env python3
"""Comprehensive unit & mock-HTTP tests for Phase 2 Testing Engine & Pytest Bridge."""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import threading
import unittest
import xml.etree.ElementTree as ET
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from mcp_client import MinecraftMcpClient
from mcp_e2e_runner import run_spec_repeated
from mcp_predicates import (
    PredicateValidationError,
    evaluate_expectations,
    normalize_expectations,
    validate_expect_error,
)
from mcp_pytest_bridge import discover_spec_files, run_and_assert_spec
from mcp_runner_core import (
    STATUS_EXIT_CODES,
    LocalClientLock,
    SpecValidationError,
    TestRunnerEngine,
    TestStatus,
    compile_spec,
)


class FlexibleMockMcpServer:
    """Mock MCP HTTP server supporting tools, JSON-RPC errors, HTTP errors, and batch_call."""

    def __init__(
        self,
        tool_handler: Callable[[str, Dict[str, Any], Dict[str, str]], Dict[str, Any]],
        *,
        rpc_override: Optional[Callable[[Dict[str, Any], Dict[str, str]], Optional[tuple[int, Dict[str, Any]]]]] = None,
    ) -> None:
        self.tool_handler = tool_handler
        self.rpc_override = rpc_override
        self.recorded_calls: List[Dict[str, Any]] = []
        self.lock = threading.Lock()
        self._session_counter = 0
        self._server = ThreadingHTTPServer(("127.0.0.1", 0), self._make_handler())
        self.port = self._server.server_address[1]
        self.url = f"http://127.0.0.1:{self.port}/mcp"
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)

    def _make_handler(self):
        parent = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, fmt: str, *args: Any) -> None:
                return

            def do_POST(self) -> None:
                length = int(self.headers.get("Content-Length", "0"))
                raw = self.rfile.read(length).decode("utf-8")
                req = json.loads(raw)
                method = req.get("method")
                req_id = req.get("id")
                hdrs = {k.lower(): v for k, v in self.headers.items()}

                if parent.rpc_override is not None:
                    overridden = parent.rpc_override(req, hdrs)
                    if overridden is not None:
                        code, body_obj = overridden
                        body = json.dumps(body_obj).encode("utf-8")
                        self.send_response(code)
                        self.send_header("Content-Type", "application/json")
                        self.send_header("Content-Length", str(len(body)))
                        self.end_headers()
                        self.wfile.write(body)
                        return

                resp_headers: Dict[str, str] = {"Content-Type": "application/json"}
                if method == "initialize":
                    with parent.lock:
                        parent._session_counter += 1
                        sid = f"mock-p2-{parent._session_counter}"
                    resp_headers["Mcp-Session-Id"] = sid
                    result: Dict[str, Any] = {
                        "protocolVersion": "2025-03-26",
                        "serverInfo": {"name": "mock-mcmcp", "version": "1.5.0"},
                        "capabilities": {"tools": {}},
                    }
                elif method == "tools/call":
                    params = req.get("params", {})
                    tname = params.get("name", "")
                    targs = params.get("arguments", {})
                    with parent.lock:
                        parent.recorded_calls.append({
                            "tool": tname,
                            "arguments": targs,
                            "sessionId": hdrs.get("mcp-session-id"),
                            "leaseToken": hdrs.get("x-mcmcp-lease-token"),
                        })
                    if tname == "batch_call" and isinstance(targs.get("calls"), list):
                        batch_results = []
                        for i, c in enumerate(targs["calls"]):
                            sub_out = parent.tool_handler(c["name"], c.get("arguments", {}), hdrs)
                            batch_results.append({
                                "index": i,
                                "name": c["name"],
                                "ok": bool(sub_out.get("ok", True)),
                                "data": sub_out,
                            })
                        payload: Dict[str, Any] = {"ok": True, "results": batch_results}
                    else:
                        payload = parent.tool_handler(tname, targs, hdrs)
                    result = {
                        "content": [{"type": "text", "text": json.dumps(payload)}],
                        "isError": not bool(payload.get("ok", True)),
                    }
                else:
                    result = {}

                body = json.dumps({"jsonrpc": "2.0", "id": req_id, "result": result}).encode("utf-8")
                self.send_response(200)
                for k, v in resp_headers.items():
                    self.send_header(k, v)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        return Handler

    def __enter__(self) -> "FlexibleMockMcpServer":
        self._thread.start()
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self._server.shutdown()
        self._server.server_close()


def _base_lease_handler(tool: str, args: Dict[str, Any], _hdrs: Dict[str, str]) -> Optional[Dict[str, Any]]:
    if tool == "safety_control":
        act = args.get("action")
        if act == "acquire_lease":
            return {"ok": True, "leaseId": 11, "leaseEpoch": 1, "leaseToken": "tok-p2", "ttlMs": 5000}
        if act == "renew_lease":
            return {"ok": True, "leaseId": 11, "ttlMs": 5000}
        if act == "release_lease":
            return {"ok": True, "released": True}
    return None


class TestGenericPredicates(unittest.TestCase):
    def test_all_operators_and_normalized_subset(self) -> None:
        payload = {
            "player": {"name": "Steve", "health": 19.8, "x": 10.02, "y": 64.0, "timestamp": 123456},
            "tags": ["alpha", "beta", "gamma"],
            "entities": [
                {"type": "minecraft:cow", "dist": 4.2, "uuid": "u1"},
                {"type": "minecraft:zombie", "dist": 12.5, "uuid": "u2"},
            ],
            "status": "READY_OK_42",
        }
        rules = normalize_expectations([
            {"path": "player.name", "op": "eq", "value": "Steve"},
            {"path": "player.name", "op": "neq", "value": "Alex"},
            {"path": "player.name", "op": "contains", "value": "tev"},
            {"path": "player.name", "op": "not_contains", "value": "herobrine"},
            {"path": "status", "op": "regex", "value": r"^READY_OK_\d+$"},
            {"path": "player.health", "op": "gt", "value": 15},
            {"path": "player.health", "op": "gte", "value": 19.8},
            {"path": "player.health", "op": "lt", "value": 21},
            {"path": "player.health", "op": "lte", "value": 20},
            {"path": "player.x", "op": "approx", "value": 10.0, "epsilon": 0.05},
            {"path": "player.missing", "op": "exists", "value": False},
            {"path": "tags", "op": "len_eq", "value": 3},
            {"path": "tags", "op": "len_gte", "value": 2},
            {"path": "tags", "op": "len_lte", "value": 5},
            {
                "path": "player",
                "op": "subset",
                "value": {"name": "Steve", "x": 10.0},
                "allowlist": ["name", "x"],
                "ignoreFields": ["timestamp"],
                "epsilon": 0.05,
            },
            {
                "path": "entities",
                "op": "anyItem",
                "value": {"type": "minecraft:zombie", "dist": 12.4},
                "epsilon": 0.2,
            },
        ], 0)
        ok, failures = evaluate_expectations(payload, rules)
        self.assertTrue(ok, failures)

        # Verify approx & subset fail when outside epsilon
        bad_ok, bad_fails = evaluate_expectations(
            payload,
            [{"path": "player.x", "op": "approx", "value": 11.0, "epsilon": 0.1}],
        )
        self.assertFalse(bad_ok)
        self.assertTrue(any("epsilon" in f for f in bad_fails))

    def test_strict_validation_rejects_empty_and_unknown(self) -> None:
        with self.assertRaises(SpecValidationError):
            compile_spec({"name": "empty", "steps": []})
        with self.assertRaises(SpecValidationError):
            compile_spec({"name": "bad_root", "bogusKey": 1, "steps": [{"sleepMs": 1}]})
        with self.assertRaises(SpecValidationError):
            compile_spec({"name": "bad_step_key", "steps": [{"tool": "get_status", "typoArg": 1}]})
        with self.assertRaises(PredicateValidationError):
            validate_expect_error(True, 0)
        with self.assertRaises(PredicateValidationError):
            validate_expect_error({}, 0)
        with self.assertRaises(PredicateValidationError):
            normalize_expectations([{"path": "a", "op": "bogus_op", "value": 1}], 0)

    def test_disabled_spec_and_recorded_draft_normalizer(self) -> None:
        disabled = compile_spec({"name": "off", "enabled": False, "steps": []})
        self.assertFalse(disabled.enabled)

        draft = compile_spec({
            "name": "draft_1",
            "specKind": "recorded_draft",
            "truncated": True,
            "droppedSteps": 7,
            "steps": [
                {"tool": "get_status", "arguments": {}, "recordedAtMs": 12345, "tick": 9, "note": "auto"},
            ],
        })
        self.assertEqual(len(draft.steps), 1)
        self.assertTrue(any("truncated" in w for w in draft.warnings))


class TestPhase2LifecycleAndSemantics(unittest.TestCase):
    def test_preflight_blocked_and_mode_skip(self) -> None:
        def handler(tool: str, args: Dict[str, Any], hdrs: Dict[str, str]) -> Dict[str, Any]:
            if tool == "get_status":
                return {"ok": True, "killSwitch": True, "allowInputSimulation": False, "activeScripts": 1}
            if tool == "get_snapshot":
                return {"ok": True, "world": {"dimension": "minecraft:the_nether", "isSingleplayer": False}}
            return {"ok": True}

        with FlexibleMockMcpServer(handler) as srv:
            client = MinecraftMcpClient(url=srv.url, token="t")
            rep = TestRunnerEngine(client).run_spec({
                "schemaVersion": 2,
                "name": "preflight_block",
                "preflight": {
                    "requireInputSimulation": True,
                    "requireNoPersistentScripts": True,
                    "requireDimension": "minecraft:overworld",
                },
                "steps": [{"tool": "get_status"}],
            })
            self.assertEqual(rep["status"], TestStatus.BLOCKED)
            self.assertEqual(rep["exitCode"], STATUS_EXIT_CODES[TestStatus.BLOCKED])
            self.assertFalse(rep["lease"]["acquired"])
            self.assertGreaterEqual(len(rep["preflight"]["failures"]), 3)

        # Singleplayer-only test running on multiplayer -> SKIP
        def mp_handler(tool: str, args: Dict[str, Any], hdrs: Dict[str, str]) -> Dict[str, Any]:
            if tool == "get_status":
                return {"ok": True, "killSwitch": False}
            if tool == "get_snapshot":
                return {"ok": True, "world": {"isSingleplayer": False}, "player": {"name": "P"}}
            return {"ok": True}

        with FlexibleMockMcpServer(mp_handler) as srv:
            client = MinecraftMcpClient(url=srv.url, token="t")
            rep = TestRunnerEngine(client).run_spec({
                "schemaVersion": 2,
                "name": "sp_only",
                "preflight": {"requireMode": "singleplayer", "skipOnModeMismatch": True},
                "steps": [{"tool": "get_status"}],
            })
            self.assertEqual(rep["status"], TestStatus.SKIP)
            self.assertEqual(rep["exitCode"], 0)

    def test_all_thin_macros_and_multi_buffer_watermarks(self) -> None:
        def handler(tool: str, args: Dict[str, Any], hdrs: Dict[str, str]) -> Dict[str, Any]:
            base = _base_lease_handler(tool, args, hdrs)
            if base is not None:
                return base
            if tool == "get_snapshot":
                return {
                    "ok": True,
                    "hud": {"latestChatSeq": 100, "chatBufferEpoch": 2},
                    "player": {"x": 5.01, "y": 64.0, "z": -2.99, "health": 20.0},
                    "volatileTs": 99999,
                }
            if tool == "query_packets":
                if args.get("limit") == 1 and "sinceId" not in args:
                    return {"ok": True, "latestId": 500, "bufferEpoch": 4, "packets": []}
                return {
                    "ok": True,
                    "latestId": 502,
                    "bufferEpoch": 4,
                    "bufferGap": False,
                    "packets": [{"id": 501, "name": "ClientboundSystemChatPacket"}],
                }
            if tool == "query_logs":
                if args.get("limit") == 1 and "sinceId" not in args:
                    return {"ok": True, "latestId": 300, "bufferEpoch": 1, "entries": []}
                return {"ok": True, "latestId": 300, "bufferEpoch": 1, "bufferGap": False, "entries": []}
            if tool == "query_events":
                if args.get("limit") == 1 and "sinceId" not in args:
                    return {"ok": True, "latestId": 50, "bufferEpoch": 1, "events": []}
                return {"ok": True, "latestId": 51, "bufferEpoch": 1, "bufferGap": False, "events": [{"id": 51, "type": "screen_change"}]}
            if tool == "get_block_at":
                return {"ok": True, "block": "minecraft:chest", "properties": {"facing": "north"}}
            if tool == "get_player_state":
                return {"ok": True, "inventory": [{"slot": 0, "id": "minecraft:diamond_sword", "count": 1}]}
            if tool == "scan_entities":
                return {"ok": True, "entities": [{"type": "minecraft:villager", "name": "Librarian", "dist": 3.05}]}
            if tool == "screen_ui":
                return {"ok": True, "simpleName": "ChestScreen"}
            if tool == "get_metrics":
                return {"ok": True, "fps": 120, "frameTimeMs": {"avg": 8.1, "p95": 11.4, "p99": 14.0}}
            if tool == "get_status":
                return {"ok": True, "killSwitch": False, "heldKeys": []}
            return {"ok": True}

        with FlexibleMockMcpServer(handler) as srv:
            client = MinecraftMcpClient(url=srv.url, token="t")
            rep = TestRunnerEngine(client).run_spec({
                "schemaVersion": 2,
                "name": "all_macros",
                "steps": [
                    {"assertBlock": {"x": 1, "y": 64, "z": 2, "block": "chest", "properties": {"facing": "north"}}},
                    {"assertInventory": {"item": "diamond_sword", "minCount": 1}},
                    {"assertEntity": {"type": "minecraft:villager", "nameContains": "librarian", "anyMatch": {"dist": 3.0}, "epsilon": 0.1}},
                    {"assertScreen": "ChestScreen"},
                    {"assertPacket": {"name": "SystemChat", "minCount": 1}},
                    {"assertLog": {"minLevel": "ERROR", "negative": True}},
                    {"assertEvent": {"type": "screen_change", "minCount": 1}},
                    {"assertMetrics": {"minFps": 60, "maxP95FrameMs": 16.0}},
                    {"assertSnapshot": {"subset": {"player": {"x": 5.0, "z": -3.0}}, "allowlist": ["player"], "epsilon": 0.05}},
                ],
            })
            self.assertEqual(rep["status"], TestStatus.PASS, rep)
            # Verify watermarks were auto-injected into query_packets / query_logs / query_events
            pkt_step = next(r for r in rep["results"] if r["kind"] == "assert_packet")
            self.assertEqual(pkt_step["arguments"]["sinceId"], 500)
            self.assertEqual(pkt_step["arguments"]["expectedEpoch"], 4)
            log_step = next(r for r in rep["results"] if r["kind"] == "assert_log")
            self.assertEqual(log_step["arguments"]["sinceId"], 300)
            self.assertEqual(log_step["arguments"]["expectedEpoch"], 1)

    def test_buffer_gap_truth_table(self) -> None:
        cases = [
            # (negative, has_match, buffer_gap, expected_status)
            (False, False, True, TestStatus.INCONCLUSIVE),
            (False, True, True, TestStatus.PASS),
            (False, False, False, TestStatus.FAIL),
            (True, True, True, TestStatus.FAIL),
            (True, False, False, TestStatus.PASS),
            (True, False, True, TestStatus.INCONCLUSIVE),
        ]
        for negative, has_match, buffer_gap, expected_status in cases:
            with self.subTest(negative=negative, has_match=has_match, buffer_gap=buffer_gap):
                def handler(tool: str, args: Dict[str, Any], hdrs: Dict[str, str]) -> Dict[str, Any]:
                    base = _base_lease_handler(tool, args, hdrs)
                    if base is not None:
                        return base
                    if tool == "query_logs":
                        if args.get("limit") == 1 and "sinceId" not in args:
                            return {"ok": True, "latestId": 10, "bufferEpoch": 1, "entries": []}
                        return {
                            "ok": True,
                            "latestId": 5000,
                            "bufferEpoch": 1,
                            "bufferGap": buffer_gap,
                            "gapReason": "ring_overflow",
                            "entries": ([{"id": 4999, "message": "Boom ERROR"}] if has_match else []),
                        }
                    return {"ok": True}

                with FlexibleMockMcpServer(handler) as srv:
                    client = MinecraftMcpClient(url=srv.url, token="t")
                    rep = TestRunnerEngine(client).run_spec({
                        "schemaVersion": 2,
                        "name": "gap_matrix",
                        "screenshotOnFailure": False,
                        "steps": [{"assertLog": {"minLevel": "ERROR", "negative": negative}}],
                    })
                    self.assertEqual(rep["status"], expected_status, rep)
                    if expected_status == TestStatus.PASS and buffer_gap:
                        self.assertTrue(any("bufferGap" in w for w in rep["warnings"]))

    def test_expected_error_four_layers(self) -> None:
        def handler(tool: str, args: Dict[str, Any], hdrs: Dict[str, str]) -> Dict[str, Any]:
            base = _base_lease_handler(tool, args, hdrs)
            if base is not None:
                return base
            if tool == "move_to":
                return {
                    "ok": False,
                    "errorCode": "PATH_NOT_FOUND",
                    "error": "No valid path to target",
                    "pathFound": False,
                }
            if tool == "get_status":
                return {"ok": True}
            if tool == "interact_world":
                return {"ok": False, "errorCode": "KILL_SWITCH_ACTIVE", "error": "F9 pressed", "fatalLeaseLoss": True}
            return {"ok": True}

        def rpc_override(req: Dict[str, Any], _hdrs: Dict[str, str]):
            if req.get("method") == "tools/call" and req.get("params", {}).get("name") == "unknown_tool_xyz":
                return 200, {
                    "jsonrpc": "2.0",
                    "id": req.get("id"),
                    "error": {"code": -32602, "message": "Unknown tool: unknown_tool_xyz"},
                }
            if req.get("method") == "tools/call" and req.get("params", {}).get("name") == "http_500_tool":
                return 500, {"error": "Internal Crash"}
            return None

        with FlexibleMockMcpServer(handler, rpc_override=rpc_override) as srv:
            client = MinecraftMcpClient(url=srv.url, token="t")

            # 1. Expected PATH_NOT_FOUND + expected JSON-RPC error -> PASS
            rep = TestRunnerEngine(client).run_spec({
                "schemaVersion": 2,
                "name": "expected_errors_pass",
                "steps": [
                    {
                        "tool": "move_to",
                        "arguments": {"x": 999, "y": 64, "z": 999, "pathfind": True},
                        "expectError": {
                            "layer": "mcp_tool",
                            "errorCode": "PATH_NOT_FOUND",
                            "messageContains": "path",
                            "predicates": [{"path": "pathFound", "op": "eq", "value": False}],
                        },
                    },
                    {
                        "tool": "unknown_tool_xyz",
                        "arguments": {},
                        "expectError": {
                            "layer": "jsonrpc",
                            "jsonRpcCode": -32602,
                            "messageContains": "Unknown tool",
                        },
                    },
                ],
            })
            self.assertEqual(rep["status"], TestStatus.PASS, rep)

            # 2. Expected error NOT raised -> FAIL
            rep2 = TestRunnerEngine(client).run_spec({
                "schemaVersion": 2,
                "name": "expected_not_raised",
                "screenshotOnFailure": False,
                "steps": [
                    {
                        "tool": "get_status",
                        "expectError": {"errorCode": "WIDGET_NOT_FOUND"},
                    }
                ],
            })
            self.assertEqual(rep2["status"], TestStatus.FAIL)
            self.assertEqual(rep2["results"][0]["errorCode"], "EXPECTED_ERROR_NOT_RAISED")

            # 3. KILL_SWITCH_ACTIVE while expecting WIDGET_NOT_FOUND -> CANCELLED (never PASS)
            rep3 = TestRunnerEngine(client).run_spec({
                "schemaVersion": 2,
                "name": "killswitch_overrides_expect_error",
                "screenshotOnFailure": False,
                "steps": [
                    {
                        "tool": "interact_world",
                        "expectError": {"errorCode": "WIDGET_NOT_FOUND"},
                    }
                ],
            })
            self.assertEqual(rep3["status"], TestStatus.CANCELLED)

            # 4. Transport HTTP 500 error -> ERROR
            rep4 = TestRunnerEngine(client).run_spec({
                "schemaVersion": 2,
                "name": "transport_500",
                "screenshotOnFailure": False,
                "steps": [{"tool": "http_500_tool"}],
            })
            self.assertEqual(rep4["status"], TestStatus.ERROR)
            self.assertEqual(rep4["exitCode"], 2)

    def test_ownership_scoped_cleanup_preserves_baseline_and_cancels_timed_out_move(self) -> None:
        state = {"screen": "ChatScreen", "teardown_steps_run": []}

        def handler(tool: str, args: Dict[str, Any], hdrs: Dict[str, str]) -> Dict[str, Any]:
            base = _base_lease_handler(tool, args, hdrs)
            if base is not None:
                return base
            if tool == "get_status":
                return {"ok": True, "killSwitch": False, "heldKeys": ["key.keyboard.left.shift"]}
            if tool == "screen_ui":
                if args.get("action") == "inspect":
                    return {"ok": True, "simpleName": state["screen"]}
                if args.get("action") == "close_screen":
                    state["screen"] = "none"
                    return {"ok": True}
            if tool == "move_to":
                if args.get("cancel"):
                    return {"ok": True, "cancelled": True, "moveId": args.get("moveId")}
                return {"ok": True, "moveId": 77}
            if tool == "wait_for" and args.get("event") == "move_done":
                # Waiter deadline expires while movement is STILL in_progress!
                return {"ok": True, "matched": False, "waitTimedOut": True, "terminal": False, "moveId": 77, "moveState": "in_progress"}
            if tool == "send_chat":
                msg = args.get("message", "")
                state["teardown_steps_run"].append(msg)
                if msg == "td1_fail":
                    return {"ok": False, "errorCode": "TD_ERR", "error": "Teardown 1 failed"}
                return {"ok": True}
            return {"ok": True}

        with FlexibleMockMcpServer(handler) as srv:
            client = MinecraftMcpClient(url=srv.url, token="t")
            rep = TestRunnerEngine(client).run_spec({
                "schemaVersion": 2,
                "name": "ownership_cleanup",
                "screenshotOnFailure": False,
                "setup": [
                    {"tool": "control_key", "arguments": {"action": "hold", "key": "key.keyboard.w"}},
                    # Attempting to hold a pre-existing baseline key must NOT mark it owned
                    {"tool": "control_key", "arguments": {"action": "hold", "key": "key.keyboard.left.shift"}},
                ],
                "steps": [
                    {"tool": "move_to", "arguments": {"x": 50, "y": 64, "z": 50}},
                    {"tool": "wait_for", "arguments": {"event": "move_done", "timeoutMs": 500}},
                ],
                "teardown": [
                    {"tool": "send_chat", "arguments": {"message": "td1_fail"}},
                    {"tool": "send_chat", "arguments": {"message": "td2_must_still_run"}},
                ],
            })
            self.assertEqual(rep["status"], TestStatus.FAIL)
            actions = rep["cleanup"]["actions"]
            # Must cancel owned move 77
            self.assertTrue(any(a["action"] == "cancel_move" and a["moveId"] == 77 for a in actions))
            # Must release ONLY owned key.keyboard.w, NOT baseline left.shift, and NEVER release_all
            released_keys = [a["key"] for a in actions if a["action"] == "release_key"]
            self.assertEqual(released_keys, ["key.keyboard.w"])
            self.assertFalse(
                any(c["tool"] == "control_key" and c["arguments"].get("action") == "release_all" for c in srv.recorded_calls)
            )
            # Must NOT close pre-existing ChatScreen because test never mutated GUI
            self.assertFalse(
                any(c["tool"] == "screen_ui" and c["arguments"].get("action") == "close_screen" for c in srv.recorded_calls)
            )
            # Both teardown steps ran despite first failing, and dirtyState=True
            self.assertEqual(state["teardown_steps_run"], ["td1_fail", "td2_must_still_run"])
            self.assertTrue(rep["cleanup"]["dirtyState"])

    def test_cancel_event_and_local_pid_lock_and_repeat_mode(self) -> None:
        def handler(tool: str, args: Dict[str, Any], hdrs: Dict[str, str]) -> Dict[str, Any]:
            base = _base_lease_handler(tool, args, hdrs)
            if base is not None:
                return base
            return {"ok": True}

        with FlexibleMockMcpServer(handler) as srv:
            client = MinecraftMcpClient(url=srv.url, token="t")

            # 1. Pre-set cancel_event -> CANCELLED (exit 130)
            ev = threading.Event()
            ev.set()
            rep = TestRunnerEngine(client, cancel_event=ev).run_spec({
                "schemaVersion": 2,
                "name": "cancelled_spec",
                "steps": [{"tool": "get_status"}],
            })
            self.assertEqual(rep["status"], TestStatus.CANCELLED)
            self.assertEqual(rep["exitCode"], 130)

            # 2. Local OS PID Lock contention -> BLOCKED
            with tempfile.TemporaryDirectory() as tmp:
                lock_dir = Path(tmp)
                holder = LocalClientLock(srv.url, lock_dir=lock_dir)
                self.assertTrue(holder.acquire())
                try:
                    blocked = TestRunnerEngine(client, use_pid_lock=True, lock_dir=lock_dir).run_spec({
                        "schemaVersion": 2,
                        "name": "locked_spec",
                        "steps": [{"tool": "get_status"}],
                    })
                    self.assertEqual(blocked["status"], TestStatus.BLOCKED)
                    self.assertEqual(blocked["abortedReason"], "LOCAL_LOCK_BUSY")
                finally:
                    holder.release()

                ok_after = TestRunnerEngine(client, use_pid_lock=True, lock_dir=lock_dir).run_spec({
                    "schemaVersion": 2,
                    "name": "unlocked_spec",
                    "steps": [{"tool": "get_status"}],
                })
                self.assertEqual(ok_after["status"], TestStatus.PASS)

            # 3. Repeat mode aggregates counts & p95 latency
            agg = run_spec_repeated(
                client,
                {"schemaVersion": 2, "name": "repeat_spec", "steps": [{"tool": "get_status"}]},
                repeat=3,
                use_pid_lock=False,
            )
            self.assertEqual(agg["completedRuns"], 3)
            self.assertEqual(agg["status"], TestStatus.PASS)
            self.assertEqual(agg["statusCounts"], {"PASS": 3})
            self.assertIn("p95", agg["latencySec"])

    def test_pytest_bridge_native_junit_xml(self) -> None:
        def handler(tool: str, args: Dict[str, Any], hdrs: Dict[str, str]) -> Dict[str, Any]:
            base = _base_lease_handler(tool, args, hdrs)
            if base is not None:
                return base
            if tool == "query_logs":
                if args.get("limit") == 1 and "sinceId" not in args:
                    return {"ok": True, "latestId": 5, "bufferEpoch": 1, "entries": []}
                return {"ok": True, "latestId": 500, "bufferEpoch": 1, "bufferGap": True, "entries": []}
            return {"ok": True}

        with FlexibleMockMcpServer(handler) as srv, tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            specs_dir = tmp_path / "specs"
            specs_dir.mkdir()
            (specs_dir / "01_pass.json").write_text(json.dumps({
                "schemaVersion": 2,
                "name": "spec_pass",
                "steps": [{"tool": "get_status"}],
            }), encoding="utf-8")
            (specs_dir / "02_skip.json").write_text(json.dumps({
                "schemaVersion": 2,
                "name": "spec_skip",
                "enabled": False,
                "steps": [],
            }), encoding="utf-8")
            (specs_dir / "03_inconc.json").write_text(json.dumps({
                "schemaVersion": 2,
                "name": "spec_inconc",
                "screenshotOnFailure": False,
                "steps": [{"assertLog": {"minLevel": "ERROR", "negative": True}}],
            }), encoding="utf-8")

            self.assertEqual(len(discover_spec_files([specs_dir])), 3)

            test_file = tmp_path / "test_generated_suite.py"
            report_dir = tmp_path / "reports"
            junit_xml = tmp_path / "junit.xml"
            test_file.write_text(
                f"import sys\n"
                f"from pathlib import Path\n"
                f"sys.path.insert(0, {str(SCRIPT_DIR)!r})\n"
                f"import pytest\n"
                f"from mcp_client import MinecraftMcpClient\n"
                f"from mcp_pytest_bridge import discover_spec_files, run_and_assert_spec\n\n"
                f"SPECS = discover_spec_files([{str(specs_dir)!r}])\n\n"
                f"@pytest.mark.parametrize('spec_path', SPECS, ids=[p.stem for p in SPECS])\n"
                f"def test_spec(spec_path, record_property):\n"
                f"    client = MinecraftMcpClient(url={srv.url!r}, token='t')\n"
                f"    run_and_assert_spec(client, spec_path, report_dir=Path({str(report_dir)!r}), record_property=record_property)\n",
                encoding="utf-8",
            )

            proc = subprocess.run(
                [sys.executable, "-m", "pytest", str(test_file), f"--junitxml={junit_xml}", "-q"],
                capture_output=True,
                text=True,
                timeout=30,
            )
            # Expected: 1 passed, 1 skipped, 1 failed (INCONCLUSIVE) -> pytest exit code 1
            self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
            self.assertTrue(junit_xml.is_file())

            tree = ET.parse(junit_xml)
            statuses = {}
            for tc in tree.findall(".//testcase"):
                props = {p.attrib["name"]: p.attrib["value"] for p in tc.findall("./properties/property")}
                statuses[props.get("mcmcp_spec_name")] = props.get("mcmcp_status")
            self.assertEqual(statuses.get("spec_pass"), "PASS")
            self.assertEqual(statuses.get("spec_skip"), "SKIP")
            self.assertEqual(statuses.get("spec_inconc"), "INCONCLUSIVE")
            self.assertTrue((report_dir / "spec_pass.report.json").is_file())


if __name__ == "__main__":
    unittest.main(verbosity=2)