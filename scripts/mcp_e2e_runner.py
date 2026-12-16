#!/usr/bin/env python3
"""
Minecraft Universal MCP — Unified E2E Test Runner CLI.

Runs legacy v1.4 or v2 Canonical IR JSON test specs against a live Minecraft client
via MinecraftMcpClient + TestRunnerEngine (exclusive TTL lease, heartbeat renewal,
buffer cursor/epoch tracking, moveId propagation, and failure screenshot capture).

Usage:
  python scripts/mcp_e2e_runner.py path/to/test_spec.json [--url ...] [--token ...] [--no-lease] [--repeat N] [--report out.json]

Note: JUnit XML generation & suite orchestration belong to pytest (`pytest --junitxml=...`).
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from mcp_client import MinecraftMcpClient
from mcp_runner_core import STATUS_EXIT_CODES, SpecValidationError, TestRunnerEngine, TestStatus


def run_spec(
    client: MinecraftMcpClient,
    spec: Dict[str, Any],
    *,
    use_lease: Optional[bool] = None,
    lease_ttl_ms: Optional[int] = None,
    use_pid_lock: Optional[bool] = None,
    install_signal_handlers: bool = False,
) -> Dict[str, Any]:
    engine = TestRunnerEngine(
        client,
        use_lease=use_lease,
        lease_ttl_ms=lease_ttl_ms,
        use_pid_lock=use_pid_lock,
        install_signal_handlers=install_signal_handlers,
    )
    return engine.run_spec(spec)


def _percentile(values: List[float], pct: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    idx = max(0, min(len(ordered) - 1, int(round((pct / 100.0) * (len(ordered) - 1)))))
    return round(ordered[idx], 3)


def run_spec_repeated(
    client: MinecraftMcpClient,
    spec: Dict[str, Any],
    *,
    repeat: int,
    use_lease: Optional[bool] = None,
    lease_ttl_ms: Optional[int] = None,
    use_pid_lock: Optional[bool] = None,
    install_signal_handlers: bool = False,
) -> Dict[str, Any]:
    runs: List[Dict[str, Any]] = []
    status_counts: Dict[str, int] = {}
    elapsed_list: List[float] = []
    for i in range(max(1, repeat)):
        rep = run_spec(
            client,
            spec,
            use_lease=use_lease,
            lease_ttl_ms=lease_ttl_ms,
            use_pid_lock=use_pid_lock,
            install_signal_handlers=install_signal_handlers,
        )
        rep["iteration"] = i + 1
        runs.append(rep)
        st = str(rep.get("status") or (TestStatus.PASS if rep.get("passed") else TestStatus.FAIL))
        status_counts[st] = status_counts.get(st, 0) + 1
        elapsed_list.append(float(rep.get("elapsedSec", 0.0)))
        if st == TestStatus.CANCELLED:
            break

    overall_status = TestStatus.PASS
    for cand in (TestStatus.CANCELLED, TestStatus.ERROR, TestStatus.BLOCKED, TestStatus.INCONCLUSIVE, TestStatus.FAIL):
        if status_counts.get(cand, 0) > 0:
            overall_status = cand
            break
    if status_counts.get(TestStatus.SKIP, 0) == len(runs) and runs:
        overall_status = TestStatus.SKIP

    return {
        "schemaVersion": 2,
        "name": runs[0].get("name", "unnamed_e2e") if runs else "unnamed_e2e",
        "repeat": repeat,
        "completedRuns": len(runs),
        "status": overall_status,
        "exitCode": STATUS_EXIT_CODES.get(overall_status, 2),
        "passed": overall_status == TestStatus.PASS,
        "statusCounts": status_counts,
        "latencySec": {
            "min": round(min(elapsed_list), 3) if elapsed_list else 0.0,
            "avg": round(sum(elapsed_list) / len(elapsed_list), 3) if elapsed_list else 0.0,
            "p95": _percentile(elapsed_list, 95.0),
            "max": round(max(elapsed_list), 3) if elapsed_list else 0.0,
        },
        "runs": runs,
    }


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Minecraft MCP Unified E2E Test Runner")
    parser.add_argument("spec", help="Path to JSON E2E test spec file")
    parser.add_argument("--url", default=None, help="Override MCP HTTP endpoint URL")
    parser.add_argument("--token", default=None, help="Override Bearer token")
    parser.add_argument("--config", default=None, help="Explicit path to mcmcp.json or bridge.json")
    parser.add_argument("--timeout", type=float, default=20.0, help="HTTP request timeout in seconds")
    parser.add_argument("--no-lease", action="store_true", help="Disable exclusive TTL test lease acquisition")
    parser.add_argument("--lease-ttl-ms", type=int, default=None, help="Override lease TTL in milliseconds (3000-30000)")
    parser.add_argument("--lock", dest="use_lock", action="store_true", default=True, help="Enable local OS PID lock (default: on)")
    parser.add_argument("--no-lock", dest="use_lock", action="store_false", help="Disable local OS PID lock")
    parser.add_argument("--repeat", type=int, default=1, help="Run spec N times and aggregate stability/latency stats")
    parser.add_argument("--report", default=None, help="Optional path to save Canonical JSON report")
    args = parser.parse_args(argv)

    spec_path = Path(args.spec)
    try:
        spec = json.loads(spec_path.read_text(encoding="utf-8"))
    except Exception as exc:
        out = {
            "status": TestStatus.ERROR,
            "exitCode": STATUS_EXIT_CODES[TestStatus.ERROR],
            "passed": False,
            "abortedReason": "SPEC_READ_ERROR",
            "error": f"Failed to read spec {spec_path}: {exc}",
        }
        print(json.dumps(out, indent=2))
        return STATUS_EXIT_CODES[TestStatus.ERROR]

    try:
        client = MinecraftMcpClient(
            url=args.url,
            token=args.token,
            config_path=args.config,
            timeout=args.timeout,
        )
        if args.repeat > 1:
            report = run_spec_repeated(
                client,
                spec,
                repeat=args.repeat,
                use_lease=(False if args.no_lease else None),
                lease_ttl_ms=args.lease_ttl_ms,
                use_pid_lock=args.use_lock,
                install_signal_handlers=True,
            )
        else:
            report = run_spec(
                client,
                spec,
                use_lease=(False if args.no_lease else None),
                lease_ttl_ms=args.lease_ttl_ms,
                use_pid_lock=args.use_lock,
                install_signal_handlers=True,
            )
    except SpecValidationError as exc:
        report = {
            "status": TestStatus.ERROR,
            "exitCode": STATUS_EXIT_CODES[TestStatus.ERROR],
            "passed": False,
            "abortedReason": "SPEC_VALIDATION_ERROR",
            "error": str(exc),
        }
    except Exception as exc:
        report = {
            "status": TestStatus.ERROR,
            "exitCode": STATUS_EXIT_CODES[TestStatus.ERROR],
            "passed": False,
            "abortedReason": "RUNNER_ERROR",
            "error": str(exc),
        }

    rendered = json.dumps(report, indent=2, ensure_ascii=False)
    if args.report:
        Path(args.report).write_text(rendered, encoding="utf-8")
    print(rendered)
    return int(report.get("exitCode", 0 if report.get("passed") else 1))


if __name__ == "__main__":
    raise SystemExit(main())