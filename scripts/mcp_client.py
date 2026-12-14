#!/usr/bin/env python3
"""Reusable stdlib-only HTTP JSON-RPC client for Minecraft Universal MCP."""

from __future__ import annotations

import json
import os
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any, Dict, Optional, Tuple

DEFAULT_CONFIG_CANDIDATES = [
    Path(os.environ.get("APPDATA", "")) / "ModrinthApp" / "profiles" / "Fabric 1.21.11" / "config" / "mcmcp.json",
    Path(os.environ.get("APPDATA", "")) / ".minecraft" / "config" / "mcmcp.json",
]


def discover_config_path(explicit_path: Optional[str] = None) -> Path:
    if explicit_path:
        path = Path(explicit_path)
        if not path.is_file():
            raise FileNotFoundError(f"MCP config not found: {path}")
        return path

    env_path = os.environ.get("MCMCP_CONFIG")
    if env_path:
        path = Path(env_path)
        if path.is_file():
            return path

    for candidate in DEFAULT_CONFIG_CANDIDATES:
        if candidate.is_file():
            return candidate

    appdata = Path(os.environ.get("APPDATA", ""))
    profiles_dir = appdata / "ModrinthApp" / "profiles"
    if profiles_dir.is_dir():
        for cfg in sorted(profiles_dir.glob("*/config/mcmcp.json")):
            if cfg.is_file():
                return cfg

    raise FileNotFoundError("Could not locate mcmcp.json automatically; pass --config <path>.")


class MinecraftMcpClient:
    def __init__(
        self,
        url: Optional[str] = None,
        token: Optional[str] = None,
        config_path: Optional[str] = None,
        timeout: float = 10.0,
    ) -> None:
        if not url or not token:
            cfg_file = discover_config_path(config_path)
            cfg = json.loads(cfg_file.read_text(encoding="utf-8"))
            host = cfg.get("host") or cfg.get("bindHost") or "127.0.0.1"
            port = cfg.get("port", 25580)
            url = url or f"http://{host}:{port}/mcp"
            token = token or cfg.get("authToken", "")
            self.config_path = str(cfg_file)
        else:
            self.config_path = config_path or ""

        self.url = url
        self.token = token
        self.timeout = timeout
        self._req_id = 0
        self.session_id: Optional[str] = None

    def _rpc(self, method: str, params: Optional[Dict[str, Any]] = None) -> Tuple[Dict[str, Any], float]:
        self._req_id += 1
        payload = {
            "jsonrpc": "2.0",
            "id": self._req_id,
            "method": method,
            "params": params or {},
        }
        headers = {
            "Content-Type": "application/json",
            "Accept": "application/json",
            "Origin": "http://127.0.0.1",
        }
        if self.token:
            headers["Authorization"] = f"Bearer {self.token}"
        if self.session_id:
            headers["Mcp-Session-Id"] = self.session_id

        req = urllib.request.Request(
            self.url,
            data=json.dumps(payload).encode("utf-8"),
            headers=headers,
            method="POST",
        )
        t0 = time.perf_counter()
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                elapsed_ms = (time.perf_counter() - t0) * 1000.0
                sid = resp.headers.get("Mcp-Session-Id")
                if sid:
                    self.session_id = sid
                raw = resp.read().decode("utf-8", errors="replace")
        except urllib.error.HTTPError as exc:
            body = exc.read().decode("utf-8", errors="replace")
            raise RuntimeError(f"HTTP {exc.code} calling {method}: {body}") from exc
        except urllib.error.URLError as exc:
            raise RuntimeError(f"Connection failed to {self.url}: {exc}") from exc

        data = json.loads(raw)
        if "error" in data and data["error"] is not None:
            raise RuntimeError(f"JSON-RPC error on {method}: {data['error']}")
        return data.get("result", {}), elapsed_ms

    def initialize(self, client_name: str = "mcmcp-py-debugger") -> Tuple[Dict[str, Any], float]:
        return self._rpc(
            "initialize",
            {
                "protocolVersion": "2025-03-26",
                "capabilities": {},
                "clientInfo": {"name": client_name, "version": "1.0.0"},
            },
        )

    def call_tool(self, name: str, arguments: Optional[Dict[str, Any]] = None) -> Tuple[Dict[str, Any], float]:
        result, elapsed_ms = self._rpc("tools/call", {"name": name, "arguments": arguments or {}})
        content = result.get("content") or []
        if content and isinstance(content[0], dict) and "text" in content[0]:
            text = content[0]["text"]
            try:
                parsed = json.loads(text)
            except json.JSONDecodeError:
                parsed = {"rawText": text}
            if isinstance(parsed, dict):
                parsed.setdefault("_isError", bool(result.get("isError", False)))
                return parsed, elapsed_ms
            return {"data": parsed, "_isError": bool(result.get("isError", False))}, elapsed_ms
        return result, elapsed_ms

    def get_snapshot(self, **kwargs: Any) -> Tuple[Dict[str, Any], float]:
        return self.call_tool("get_snapshot", kwargs)

    def batch_call(self, calls: list[Dict[str, Any]], stop_on_error: bool = False) -> Tuple[Dict[str, Any], float]:
        return self.call_tool("batch_call", {"calls": calls, "stopOnError": stop_on_error})

    def list_tools(self) -> Tuple[Dict[str, Any], float]:
        return self._rpc("tools/list")

    def list_resources(self) -> Tuple[Dict[str, Any], float]:
        return self._rpc("resources/list")

    def read_resource(self, uri: str) -> Tuple[Dict[str, Any], float]:
        return self._rpc("resources/read", {"uri": uri})

    def list_prompts(self) -> Tuple[Dict[str, Any], float]:
        return self._rpc("prompts/list")

    def get_prompt(self, name: str, arguments: Optional[Dict[str, Any]] = None) -> Tuple[Dict[str, Any], float]:
        return self._rpc("prompts/get", {"name": name, "arguments": arguments or {}})


def format_vec3(obj: Any) -> str:
    if isinstance(obj, dict) and all(k in obj for k in ("x", "y", "z")):
        return f"({obj['x']:.2f}, {obj['y']:.2f}, {obj['z']:.2f})"
    if isinstance(obj, (list, tuple)) and len(obj) >= 3:
        return f"({obj[0]:.2f}, {obj[1]:.2f}, {obj[2]:.2f})"
    return str(obj)