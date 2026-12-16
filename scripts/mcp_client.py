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


class McpTransportError(RuntimeError):
    """Raised on HTTP, network, timeout, or non-JSON transport failures."""

    def __init__(self, message: str, *, status_code: Optional[int] = None, cause: Optional[BaseException] = None) -> None:
        super().__init__(message)
        self.status_code = status_code
        self.cause = cause


class McpJsonRpcError(RuntimeError):
    """Raised when the MCP server returns a top-level JSON-RPC error object."""

    def __init__(self, method: str, error_obj: Any) -> None:
        self.method = method
        self.error_obj = error_obj
        if isinstance(error_obj, dict):
            self.code: Optional[int] = error_obj.get("code")
            self.rpc_message: str = str(error_obj.get("message") or error_obj)
            self.data: Any = error_obj.get("data")
        else:
            self.code = None
            self.rpc_message = str(error_obj)
            self.data = None
        super().__init__(f"JSON-RPC error on {method} (code={self.code}): {self.rpc_message}")

DEFAULT_CONFIG_CANDIDATES = [
    Path(os.environ.get("APPDATA", "")) / "ModrinthApp" / "profiles" / "Fabric 1.21.11" / "config" / "mcmcp.json",
    Path(os.environ.get("APPDATA", "")) / ".minecraft" / "config" / "mcmcp.json",
]


def discover_bridge_info(explicit_path: Optional[str] = None) -> Dict[str, Any]:
    """Discover MCP endpoint metadata from explicit path, ~/.mcmcp/bridge.json, MCMCP_CONFIG, or game profiles."""
    if explicit_path:
        path = Path(explicit_path)
        if not path.is_file():
            raise FileNotFoundError(f"MCP config not found: {path}")
        data = json.loads(path.read_text(encoding="utf-8"))
        data["_sourcePath"] = str(path)
        return data

    bridge = Path.home() / ".mcmcp" / "bridge.json"
    if bridge.is_file():
        try:
            data = json.loads(bridge.read_text(encoding="utf-8"))
            if isinstance(data, dict) and (data.get("url") or data.get("port")):
                data["_sourcePath"] = str(bridge)
                return data
        except Exception:
            pass

    cfg_path = discover_config_path(None)
    data = json.loads(cfg_path.read_text(encoding="utf-8"))
    data["_sourcePath"] = str(cfg_path)
    return data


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
        candidates = sorted(
            (p for p in profiles_dir.glob("*/config/mcmcp.json") if p.is_file()),
            key=lambda p: p.stat().st_mtime,
            reverse=True,
        )
        if candidates:
            return candidates[0]

    raise FileNotFoundError("Could not locate mcmcp.json or ~/.mcmcp/bridge.json automatically; pass --config or --url.")


class MinecraftMcpClient:
    def __init__(
        self,
        url: Optional[str] = None,
        token: Optional[str] = None,
        config_path: Optional[str] = None,
        timeout: float = 15.0,
    ) -> None:
        env_url = os.environ.get("MCMCP_URL")
        env_token = os.environ.get("MCMCP_TOKEN")
        url = url or env_url
        token = token if token is not None else env_token

        if not url or token is None:
            info = discover_bridge_info(config_path)
            host = info.get("host") or info.get("bindHost") or "127.0.0.1"
            port = info.get("port", 25580)
            url = url or info.get("url") or f"http://{host}:{port}/mcp"
            if token is None:
                token = info.get("authToken", "")
            self.config_path = str(info.get("_sourcePath", ""))
        else:
            self.config_path = config_path or ""

        self.url = url
        self.token = token or ""
        self.timeout = timeout
        self._req_id = 0
        self.session_id: Optional[str] = None
        self.lease_token: Optional[str] = None
        self.lease_id: Optional[int] = None
        self.lease_epoch: Optional[int] = None
        self.lease_ttl_ms: int = 15000

    def _base_headers(self) -> Dict[str, str]:
        headers = {
            "Content-Type": "application/json",
            "Accept": "application/json",
            "Origin": "http://127.0.0.1",
        }
        if self.token:
            headers["Authorization"] = f"Bearer {self.token}"
        if self.session_id:
            headers["Mcp-Session-Id"] = self.session_id
        if self.lease_token:
            headers["X-Mcmcp-Lease-Token"] = self.lease_token
        return headers

    def _rpc(
        self,
        method: str,
        params: Optional[Dict[str, Any]] = None,
        *,
        timeout: Optional[float] = None,
    ) -> Tuple[Dict[str, Any], float]:
        self._req_id += 1
        payload = {
            "jsonrpc": "2.0",
            "id": self._req_id,
            "method": method,
            "params": params or {},
        }
        req = urllib.request.Request(
            self.url,
            data=json.dumps(payload).encode("utf-8"),
            headers=self._base_headers(),
            method="POST",
        )
        effective_timeout = self.timeout if timeout is None else max(0.5, float(timeout))
        t0 = time.perf_counter()
        try:
            with urllib.request.urlopen(req, timeout=effective_timeout) as resp:
                elapsed_ms = (time.perf_counter() - t0) * 1000.0
                sid = resp.headers.get("Mcp-Session-Id")
                if sid:
                    self.session_id = sid
                raw = resp.read().decode("utf-8", errors="replace")
        except urllib.error.HTTPError as exc:
            body = exc.read().decode("utf-8", errors="replace")
            raise McpTransportError(
                f"HTTP {exc.code} calling {method}: {body}",
                status_code=exc.code,
                cause=exc,
            ) from exc
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            raise McpTransportError(
                f"Connection failed to {self.url}: {exc}",
                cause=exc,
            ) from exc

        try:
            data = json.loads(raw)
        except json.JSONDecodeError as exc:
            raise McpTransportError(
                f"Non-JSON response calling {method}: {raw[:200]}",
                cause=exc,
            ) from exc
        if not isinstance(data, dict):
            raise McpTransportError(f"Invalid JSON-RPC envelope calling {method}: expected object")
        if "error" in data and data["error"] is not None:
            raise McpJsonRpcError(method, data["error"])
        result = data.get("result", {})
        return (result if isinstance(result, dict) else {"data": result}), elapsed_ms

    def initialize(self, client_name: str = "mcmcp-py-debugger") -> Tuple[Dict[str, Any], float]:
        return self._rpc(
            "initialize",
            {
                "protocolVersion": "2025-03-26",
                "capabilities": {},
                "clientInfo": {"name": client_name, "version": "1.5.0"},
            },
        )

    def close_session(self) -> bool:
        if not self.session_id:
            return False
        req = urllib.request.Request(self.url, headers=self._base_headers(), method="DELETE")
        try:
            with urllib.request.urlopen(req, timeout=self.timeout):
                pass
            return True
        except Exception:
            return False
        finally:
            self.session_id = None
            self.lease_token = None
            self.lease_id = None

    def call_tool(
        self,
        name: str,
        arguments: Optional[Dict[str, Any]] = None,
        *,
        timeout: Optional[float] = None,
    ) -> Tuple[Dict[str, Any], float]:
        args_dict = arguments or {}
        effective_timeout = timeout
        if effective_timeout is None and isinstance(args_dict, dict):
            raw_wait = args_dict.get("timeoutMs")
            if isinstance(raw_wait, (int, float)) and raw_wait > 0:
                effective_timeout = max(self.timeout, (float(raw_wait) / 1000.0) + 5.0)
        result, elapsed_ms = self._rpc(
            "tools/call",
            {"name": name, "arguments": args_dict},
            timeout=effective_timeout,
        )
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

    def acquire_lease(self, ttl_ms: int = 15000) -> Dict[str, Any]:
        if not self.session_id:
            self.initialize("mcmcp-test-runner")
        res, _ = self.call_tool("safety_control", {"action": "acquire_lease", "ttlMs": int(ttl_ms)})
        if res.get("ok") and res.get("leaseToken"):
            self.lease_token = str(res["leaseToken"])
            self.lease_id = int(res.get("leaseId", 0))
            self.lease_epoch = int(res.get("leaseEpoch", 0))
            self.lease_ttl_ms = int(res.get("ttlMs", ttl_ms))
        return res

    def renew_lease(self, ttl_ms: Optional[int] = None) -> Dict[str, Any]:
        args: Dict[str, Any] = {"action": "renew_lease"}
        if self.lease_token:
            args["leaseToken"] = self.lease_token
        if ttl_ms is not None:
            args["ttlMs"] = int(ttl_ms)
        res, _ = self.call_tool("safety_control", args)
        if res.get("ok") and res.get("ttlMs"):
            self.lease_ttl_ms = int(res["ttlMs"])
        return res

    def release_lease(self) -> Dict[str, Any]:
        if not self.lease_token:
            return {"ok": True, "released": False}
        tok = self.lease_token
        try:
            res, _ = self.call_tool("safety_control", {"action": "release_lease", "leaseToken": tok})
            return res
        finally:
            self.lease_token = None
            self.lease_id = None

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