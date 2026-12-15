#!/usr/bin/env python3
"""
Minecraft Universal MCP v1.4 — E2E Test Runner

Runs recorded or hand-authored JSON E2E test specs (e.g. config/mcmcp_tests/*.json)
against a live Minecraft client via the embedded MCP HTTP endpoint, with automatic
bridge discovery (~/.mcmcp/bridge.json) and automatic screenshot capture on failure.

Usage:
  python scripts/mcp_e2e_runner.py path/to/test_spec.json [--url ...] [--token ...]
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
import urllib.request
from pathlib import Path
from typing import Any


def discover_bridge() -> dict[str, Any]:
    bridge = Path.home() / ".mcmcp" / "bridge.json"
    if bridge.is_file():
        try:
            return json.loads(bridge.read_text(encoding="utf-8"))
        except Exception:
            pass
    appdata = os.environ.get("APPDATA")
    if appdata:
        candidates = list((Path(appdata) / "ModrinthApp" / "profiles").glob("*/config/mcmcp.json"))
        candidates.append(Path(appdata) / ".minecraft" / "config" / "mcmcp.json")
        existing = [p for p in candidates if p.is_file()]
        existing.sort(key=lambda p: p.stat().st_mtime, reverse=True)
        if existing:
            try:
                return json.loads(existing[0].read_text(encoding="utf-8"))
            except Exception:
                pass
    return {}


class McpClient:
    def __init__(self, url: str, token: str, timeout: float = 20.0) -> None:
        self.url = url
        self.token = token
        self.timeout = timeout
        self._id = 1

    def call_tool(self, name: str, arguments: dict[str, Any] | None = None) -> dict[str, Any]:
        payload = {
            "jsonrpc": "2.0",
            "id": self._id,
            "method": "tools/call",
            "params": {"name": name, "arguments": arguments or {}},
        }
        self._id += 1
        data = json.dumps(payload).encode("utf-8")
        headers = {"Content-Type": "application/json", "Origin": "http://127.0.0.1"}
        if self.token:
            headers["Authorization"] = f"Bearer {self.token}"
        req = urllib.request.Request(self.url, data=data, headers=headers, method="POST")
        with urllib.request.urlopen(req, timeout=self.timeout) as resp:
            raw = json.loads(resp.read().decode("utf-8"))
        if "error" in raw:
            return {"ok": False, "error": raw["error"]}
        text = raw.get("result", {}).get("content", [{}])[0].get("text", "{}")
        try:
            return json.loads(text)
        except Exception:
            return {"ok": True, "text": text}


def run_spec(client: McpClient, spec: dict[str, Any]) -> dict[str, Any]:
    name = spec.get("name", "unnamed_e2e")
    screenshot_on_fail = bool(spec.get("screenshotOnFailure", True))
    steps = spec.get("steps", [])
    results: list[dict[str, Any]] = []
    started = time.time()
    passed = True

    for idx, step in enumerate(steps):
        step_res: dict[str, Any] = {"index": idx, "ok": True}
        try:
            if "tool" in step:
                out = client.call_tool(step["tool"], step.get("arguments", {}))
                step_res["tool"] = step["tool"]
                step_res["ok"] = bool(out.get("ok", True)) and not out.get("timedOut", False)
                step_res["output"] = out
            elif "assertChatContains" in step:
                needle = str(step["assertChatContains"])
                out = client.call_tool("wait_for", {
                    "event": "chat_match",
                    "filter": needle,
                    "sinceSeq": 0,
                    "timeoutMs": int(step.get("timeoutMs", 4000)),
                })
                step_res["assertion"] = f"chat contains '{needle}'"
                step_res["ok"] = bool(out.get("ok") and out.get("matched"))
                step_res["output"] = out
            elif "assertScreen" in step:
                expected = str(step["assertScreen"]).lower()
                out = client.call_tool("screen_ui", {"action": "inspect"})
                actual = str(out.get("simpleName", "none")).lower()
                step_res["assertion"] = f"screen contains '{expected}'"
                step_res["ok"] = expected in actual
                step_res["output"] = out
            else:
                step_res["skipped"] = True
        except Exception as exc:
            step_res["ok"] = False
            step_res["error"] = str(exc)

        results.append(step_res)
        if not step_res["ok"]:
            passed = False
            if screenshot_on_fail:
                try:
                    shot = client.call_tool("capture_screenshot", {"marks": True})
                    step_res["failureScreenshot"] = shot.get("path")
                except Exception:
                    pass
            break

    return {
        "name": name,
        "passed": passed,
        "executedSteps": len(results),
        "totalSteps": len(steps),
        "elapsedSec": round(time.time() - started, 3),
        "results": results,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Minecraft MCP v1.4 E2E Test Runner")
    parser.add_argument("spec", help="Path to JSON E2E test spec file")
    parser.add_argument("--url", default=None, help="Override MCP HTTP endpoint URL")
    parser.add_argument("--token", default=None, help="Override Bearer token")
    args = parser.parse_args()

    cfg = discover_bridge()
    host = cfg.get("host", "127.0.0.1")
    port = cfg.get("port", 25580)
    url = args.url or os.environ.get("MCMCP_URL") or cfg.get("url") or f"http://{host}:{port}/mcp"
    token = args.token or os.environ.get("MCMCP_TOKEN") or cfg.get("authToken", "")

    spec = json.loads(Path(args.spec).read_text(encoding="utf-8"))
    report = run_spec(McpClient(url, token), spec)
    print(json.dumps(report, indent=2, ensure_ascii=False))
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())