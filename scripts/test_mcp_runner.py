#!/usr/bin/env python3
"""Stdlib unittest suite for Canonical IR, lease lifecycle, and mock-HTTP E2E runner."""

from __future__ import annotations

import json
import sys
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from mcp_client import MinecraftMcpClient
from mcp_runner_core import SpecValidationError, TestRunnerEngine, compile_spec


class MockMcpServer:
    def __init__(self, tool_handler: Callable[[str, Dict[str, Any], Dict[str, str]], Dict[str, Any]]) -> None:
        self.tool_handler = tool_handler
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

                resp_headers: Dict[str, str] = {"Content-Type": "application/json"}
                if method == "initialize":
                    with parent.lock:
                        parent._session_counter += 1
                        sid = f"mock-sess-{parent._session_counter}"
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

    def __enter__(self) -> "MockMcpServer":
        self._thread.start()
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self._server.shutdown()
        self._server.server_close()


class TestCanonicalIrAndRunner(unittest.TestCase):
    def test_compile_spec_legacy_and_v2_validation(self) -> None:
        spec = compile_spec({
            "name": "legacy_flow",
            "truncated": True,
            "droppedSteps": 4,
            "steps": [
                {"tool": "move_to", "arguments": {"x": 10, "y": 64, "z": 10}, "saveAs": "mv"},
                {"assertChatContains": "Arrived", "timeoutMs": 3000},
                {"assertScreen": "InventoryScreen"},
                {"assertSnapshot": {"player.health": 20}},
                {"sleepMs": 10},
            ],
        })
        self.assertEqual(spec.name, "legacy_flow")
        self.assertEqual(len(spec.steps), 5)
        self.assertEqual([s.kind for s in spec.steps], ["tool", "assert_chat", "assert_screen", "assert_snapshot", "sleep"])
        self.assertTrue(any("truncated" in w for w in spec.warnings))

        with self.assertRaises(SpecValidationError):
            compile_spec({"name": "bad", "steps": [{"unknownDirective": 1}]})

    def test_full_lease_heartbeat_moveid_and_var_interpolation(self) -> None:
        state = {"lease_token": "tok-lease-1", "renewed": 0, "released": False}

        def handler(tool: str, args: Dict[str, Any], hdrs: Dict[str, str]) -> Dict[str, Any]:
            if tool == "safety_control":
                act = args.get("action")
                if act == "acquire_lease":
                    return {"ok": True, "leaseId": 7, "leaseEpoch": 1, "leaseToken": state["lease_token"], "ttlMs": 3000}
                if act == "renew_lease":
                    state["renewed"] += 1
                    return {"ok": True, "leaseId": 7, "ttlMs": 3000}
                if act == "release_lease":
                    state["released"] = True
                    return {"ok": True, "released": True}
            if tool == "get_snapshot":
                return {"ok": True, "hud": {"latestChatSeq": 42, "chatBufferEpoch": 3}}
            if tool == "move_to":
                assert hdrs.get("x-mcmcp-lease-token") == state["lease_token"]
                return {"ok": True, "status": "moving", "moveId": 99}
            if tool == "wait_for":
                if args.get("event") == "move_done":
                    return {"ok": True, "matched": True, "moveId": args.get("moveId"), "moveState": "arrived", "arrived": True}
                if args.get("event") == "chat_match":
                    return {
                        "ok": True,
                        "matched": True,
                        "bufferEpoch": 3,
                        "data": {"seq": 45, "text": "Move 99 done"},
                    }
            return {"ok": True}

        with MockMcpServer(handler) as srv:
            client = MinecraftMcpClient(url=srv.url, token="mock-auth", timeout=5.0)
            engine = TestRunnerEngine(client, heartbeat_interval_sec=0.05)
            report = engine.run_spec({
                "name": "full_lifecycle",
                "steps": [
                    {"tool": "move_to", "arguments": {"x": 5, "y": 64, "z": 5}, "saveAs": "mv"},
                    {"sleepMs": 130},
                    {
                        "tool": "wait_for",
                        "arguments": {"event": "move_done", "timeoutMs": 2000},
                        "expect": [{"path": "moveId", "equals": 99}, {"path": "arrived", "equals": True}],
                    },
                    {"assertChatContains": "Move ${mv.moveId}"},
                ],
            })

            self.assertTrue(report["passed"], report)
            self.assertTrue(report["lease"]["acquired"])
            self.assertTrue(report["lease"]["released"])
            self.assertGreaterEqual(report["lease"]["renewCount"], 1)
            self.assertTrue(state["released"])

            # Verify moveId=99 was auto-injected into wait_for(move_done)
            move_wait_call = next(c for c in srv.recorded_calls if c["tool"] == "wait_for" and c["arguments"].get("event") == "move_done")
            self.assertEqual(move_wait_call["arguments"].get("moveId"), 99)
            self.assertEqual(move_wait_call["leaseToken"], "tok-lease-1")

            # Verify chat cursor sinceSeq=42 & expectedEpoch=3 seeded from snapshot and ${mv.moveId} interpolated
            chat_call = next(c for c in srv.recorded_calls if c["tool"] == "wait_for" and c["arguments"].get("event") == "chat_match")
            self.assertEqual(chat_call["arguments"].get("sinceSeq"), 42)
            self.assertEqual(chat_call["arguments"].get("expectedEpoch"), 3)
            self.assertEqual(chat_call["arguments"].get("filter"), "Move 99")

    def test_buffer_gap_fails_step_and_captures_screenshot(self) -> None:
        def handler(tool: str, args: Dict[str, Any], hdrs: Dict[str, str]) -> Dict[str, Any]:
            if tool == "safety_control":
                act = args.get("action")
                if act == "acquire_lease":
                    return {"ok": True, "leaseId": 1, "leaseEpoch": 1, "leaseToken": "tok-gap", "ttlMs": 5000}
                return {"ok": True}
            if tool == "get_snapshot":
                return {"ok": True, "hud": {"latestChatSeq": 10, "chatBufferEpoch": 1}}
            if tool == "wait_for":
                return {"ok": True, "matched": False, "bufferGap": True, "gapReason": "EVICTED"}
            if tool == "capture_screenshot":
                return {"ok": True, "path": "/tmp/fail_gap.png"}
            return {"ok": True}

        with MockMcpServer(handler) as srv:
            client = MinecraftMcpClient(url=srv.url, token="mock-auth")
            report = TestRunnerEngine(client).run_spec({
                "name": "gap_test",
                "steps": [{"assertChatContains": "missing_msg"}],
            })
            self.assertFalse(report["passed"])
            self.assertEqual(report["results"][0]["errorCode"], "BUFFER_GAP_DETECTED")
            self.assertEqual(report["results"][0].get("failureScreenshot"), "/tmp/fail_gap.png")

    def test_fatal_lease_loss_and_kill_switch_abort_without_retry(self) -> None:
        call_count = {"mutate": 0}

        def handler(tool: str, args: Dict[str, Any], hdrs: Dict[str, str]) -> Dict[str, Any]:
            if tool == "safety_control":
                if args.get("action") == "acquire_lease":
                    return {"ok": True, "leaseId": 2, "leaseEpoch": 1, "leaseToken": "tok-fatal", "ttlMs": 5000}
                return {"ok": True}
            if tool == "get_snapshot":
                return {"ok": True}
            if tool == "interact_world":
                call_count["mutate"] += 1
                return {
                    "ok": False,
                    "errorCode": "KILL_SWITCH_ACTIVE",
                    "error": "Kill switch engaged",
                    "fatalLeaseLoss": True,
                }
            return {"ok": True}

        with MockMcpServer(handler) as srv:
            client = MinecraftMcpClient(url=srv.url, token="mock-auth")
            report = TestRunnerEngine(client).run_spec({
                "name": "fatal_abort",
                "steps": [
                    {"tool": "interact_world", "arguments": {"action": "use_item"}, "retries": 3, "retryDelayMs": 10},
                    {"tool": "get_snapshot", "arguments": {}},
                ],
            })
            self.assertFalse(report["passed"])
            self.assertEqual(report["abortedReason"], "KILL_SWITCH_ACTIVE")
            self.assertEqual(call_count["mutate"], 1, "Must NEVER retry after fatal KILL_SWITCH_ACTIVE")
            self.assertEqual(report["executedSteps"], 1)

    def test_client_busy_lease_conflict_fails_cleanly_at_start(self) -> None:
        def handler(tool: str, args: Dict[str, Any], hdrs: Dict[str, str]) -> Dict[str, Any]:
            if tool == "safety_control" and args.get("action") == "acquire_lease":
                return {
                    "ok": False,
                    "errorCode": "CLIENT_BUSY_TEST_LEASE",
                    "error": "Locked by another runner",
                    "remainingMs": 4200,
                }
            return {"ok": True}

        with MockMcpServer(handler) as srv:
            client = MinecraftMcpClient(url=srv.url, token="mock-auth")
            report = TestRunnerEngine(client).run_spec({
                "name": "busy_test",
                "steps": [{"tool": "get_snapshot", "arguments": {}}],
            })
            self.assertFalse(report["passed"])
            self.assertEqual(report["abortedReason"], "CLIENT_BUSY_TEST_LEASE")
            self.assertEqual(report["executedSteps"], 0)


if __name__ == "__main__":
    unittest.main(verbosity=2)