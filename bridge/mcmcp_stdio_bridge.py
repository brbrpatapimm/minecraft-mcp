#!/usr/bin/env python3
"""
Minecraft Universal MCP — Stdio-to-HTTP Bridge

Connects stdio-based MCP clients (Claude Desktop, Cursor, Windsurf, Bitter AI, etc.)
to the embedded localhost HTTP MCP Server running inside Minecraft 1.21.11 (Fabric).

Usage:
  python mcmcp_stdio_bridge.py [--url http://127.0.0.1:25580/mcp] [--token mcmcp_xxx] [--config path/to/mcmcp.json]

Environment variables:
  MCMCP_URL          Override MCP endpoint URL (default: auto-discovered from ~/.mcmcp/bridge.json or config/mcmcp.json)
  MCMCP_TOKEN        Override bearer token (auto-detected from ~/.mcmcp/bridge.json or config/mcmcp.json)
  MCMCP_INSTANCE     Optional instance name or PID to select from ~/.mcmcp/bridges/<pid>.json
  MCMCP_CONFIG       Path to Minecraft config/mcmcp.json
  MCMCP_TIMEOUT_SEC  HTTP request timeout in seconds (default: 15)
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any


def discover_config_paths() -> list[Path]:
    candidates: list[Path] = []
    env_cfg = os.environ.get("MCMCP_CONFIG")
    if env_cfg:
        candidates.append(Path(env_cfg))

    appdata = os.environ.get("APPDATA")
    if appdata:
        candidates.append(Path(appdata) / ".minecraft" / "config" / "mcmcp.json")
        modrinth = Path(appdata) / "ModrinthApp" / "profiles"
        if modrinth.is_dir():
            for cfg in modrinth.glob("*/config/mcmcp.json"):
                candidates.append(cfg)
        prism = Path(appdata) / "PrismLauncher" / "instances"
        if prism.is_dir():
            for cfg in prism.glob("*/.minecraft/config/mcmcp.json"):
                candidates.append(cfg)

    home = Path.home()
    candidates.append(home / ".minecraft" / "config" / "mcmcp.json")
    return candidates


def load_discovery_config(instance_filter: str | None) -> dict[str, Any]:
    base = Path.home() / ".mcmcp"
    bridges_dir = base / "bridges"
    if instance_filter and bridges_dir.is_dir():
        needle = instance_filter.strip().lower()
        for p in sorted(bridges_dir.glob("*.json"), key=lambda x: x.stat().st_mtime, reverse=True):
            try:
                data = json.loads(p.read_text(encoding="utf-8"))
                if needle in (str(data.get("name", "")).lower(), str(data.get("pid", "")).lower(), p.stem.lower()):
                    return data
            except Exception:
                continue
    bridge_file = base / "bridge.json"
    if bridge_file.is_file():
        try:
            return json.loads(bridge_file.read_text(encoding="utf-8"))
        except Exception:
            pass
    return {}


def load_config(explicit_path: str | None) -> dict[str, Any]:
    if not explicit_path:
        disc = load_discovery_config(os.environ.get("MCMCP_INSTANCE"))
        if disc.get("authToken"):
            return disc
    paths = [Path(explicit_path)] if explicit_path else discover_config_paths()
    existing = [p for p in paths if p.is_file()]
    if not existing:
        return {}
    # Pick the most recently modified mcmcp.json if multiple profiles exist
    existing.sort(key=lambda p: p.stat().st_mtime, reverse=True)
    try:
        return json.loads(existing[0].read_text(encoding="utf-8"))
    except Exception:
        return {}


def forward_jsonrpc(url: str, token: str, session_id: str | None, payload: bytes, timeout: float) -> tuple[bytes | None, str | None]:
    headers = {
        "Content-Type": "application/json",
        "Accept": "application/json, text/event-stream",
        "Origin": "http://127.0.0.1",
    }
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if session_id:
        headers["Mcp-Session-Id"] = session_id

    req = urllib.request.Request(url, data=payload, headers=headers, method="POST")
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        new_session = resp.headers.get("Mcp-Session-Id") or session_id
        body = resp.read()
        if resp.status == 202 or not body.strip():
            return None, new_session
        return body, new_session


def make_error_response(req_id: Any, code: int, message: str) -> bytes:
    obj = {
        "jsonrpc": "2.0",
        "id": req_id,
        "error": {"code": code, "message": message},
    }
    return (json.dumps(obj, ensure_ascii=False) + "\n").encode("utf-8")


def main() -> int:
    parser = argparse.ArgumentParser(description="Minecraft Universal MCP stdio bridge")
    parser.add_argument("--url", default=None, help="MCP HTTP endpoint URL")
    parser.add_argument("--token", default=None, help="Bearer token")
    parser.add_argument("--config", default=None, help="Path to config/mcmcp.json")
    parser.add_argument("--timeout", type=float, default=float(os.environ.get("MCMCP_TIMEOUT_SEC", "15")))
    args = parser.parse_args()

    cfg = load_config(args.config)
    host = cfg.get("host") or cfg.get("bindHost") or "127.0.0.1"
    port = cfg.get("port", 25580)
    url = args.url or os.environ.get("MCMCP_URL") or cfg.get("url") or f"http://{host}:{port}/mcp"
    token = args.token or os.environ.get("MCMCP_TOKEN") or cfg.get("authToken", "")

    session_id: str | None = None
    stdin = sys.stdin.buffer
    stdout = sys.stdout.buffer

    while True:
        raw_line = stdin.readline()
        if not raw_line:
            break
        line = raw_line.strip()
        if not line:
            continue

        req_id = None
        is_notification = False
        try:
            parsed = json.loads(line.decode("utf-8"))
            if isinstance(parsed, dict):
                req_id = parsed.get("id")
                is_notification = "id" not in parsed
        except Exception:
            pass

        try:
            resp_bytes, session_id = forward_jsonrpc(url, token, session_id, line, args.timeout)
            if resp_bytes is not None:
                text = resp_bytes.decode("utf-8", errors="replace").strip()
                if text:
                    stdout.write((text + "\n").encode("utf-8"))
                    stdout.flush()
        except urllib.error.HTTPError as e:
            err_body = ""
            try:
                err_body = e.read().decode("utf-8", errors="replace")
            except Exception:
                pass
            if not is_notification:
                stdout.write(make_error_response(req_id, -32000, f"HTTP {e.code}: {err_body or e.reason}"))
                stdout.flush()
        except Exception as e:
            if not is_notification:
                stdout.write(make_error_response(req_id, -32001, f"Cannot reach Minecraft MCP at {url}: {e}"))
                stdout.flush()

    return 0


if __name__ == "__main__":
    raise SystemExit(main())