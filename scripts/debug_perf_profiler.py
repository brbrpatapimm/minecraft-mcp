#!/usr/bin/env python3
"""Live Multi-Sample FPS, Memory, GC Churn, Event, and Warning/Error Log Profiler."""

from __future__ import annotations

import argparse
import json
import statistics
import time
from collections import Counter
from typing import Any, Dict, List

from mcp_client import MinecraftMcpClient


def run_profiler(config_path: str | None = None, samples: int = 8, interval_s: float = 0.6) -> Dict[str, Any]:
    client = MinecraftMcpClient(config_path=config_path)
    client.initialize("perf-profiler")

    metric_samples: List[Dict[str, Any]] = []
    rpc_latencies: List[float] = []
    for i in range(samples):
        m, ms = client.call_tool("get_metrics")
        metric_samples.append(m)
        rpc_latencies.append(ms)
        if i + 1 < samples:
            time.sleep(interval_s)

    warn_logs, _ = client.call_tool("query_logs", {"minLevel": "WARN", "limit": 80})
    err_logs, _ = client.call_tool("query_logs", {"errorsOnly": True, "limit": 50})
    events, _ = client.call_tool("query_events", {"limit": 50})

    fps_vals = [float(s["fps"]) for s in metric_samples if isinstance(s.get("fps"), (int, float))]
    used_mb = []
    max_mb = []
    for s in metric_samples:
        mem = s.get("jvm") or s.get("memory") or s.get("jvmMemory") or {}
        if isinstance(mem, dict):
            u = mem.get("heapUsedMB", mem.get("usedMb", mem.get("usedMB")))
            mx = mem.get("heapMaxMB", mem.get("maxMb", mem.get("maxMB")))
            if isinstance(u, (int, float)):
                used_mb.append(float(u))
            if isinstance(mx, (int, float)):
                max_mb.append(float(mx))
        elif isinstance(s.get("heapUsedMb"), (int, float)):
            used_mb.append(float(s["heapUsedMb"]))

    warn_entries = warn_logs.get("logs") or warn_logs.get("entries") or []
    err_entries = err_logs.get("logs") or err_logs.get("entries") or []
    event_entries = events.get("events") or events.get("entries") or []

    warn_by_logger = Counter(e.get("logger", "unknown") for e in warn_entries)
    err_by_logger = Counter(e.get("logger", "unknown") for e in err_entries)
    event_types = Counter(e.get("type", "unknown") for e in event_entries)

    findings: List[str] = []
    if fps_vals:
        fps_min = min(fps_vals)
        fps_avg = statistics.mean(fps_vals)
        if fps_min < 30:
            findings.append(f"Low FPS dip detected: min={fps_min:.1f}, avg={fps_avg:.1f}.")
        if len(fps_vals) >= 2 and (max(fps_vals) - fps_min) > max(40.0, fps_avg * 0.45):
            findings.append(f"High FPS jitter: spread {fps_min:.1f}..{max(fps_vals):.1f} FPS.")
    if used_mb and max_mb and max(used_mb) / max(1.0, max_mb[0]) > 0.85:
        findings.append(f"High JVM heap pressure: peak {max(used_mb):.1f}MB / {max_mb[0]:.1f}MB.")
    if err_entries:
        findings.append(f"Found {len(err_entries)} ERROR/FATAL log entries in ring buffer (top loggers: {err_by_logger.most_common(5)}).")

    return {
        "samplesCount": len(metric_samples),
        "rawFirstSample": metric_samples[0] if metric_samples else {},
        "rawLastSample": metric_samples[-1] if metric_samples else {},
        "fps": {
            "samples": fps_vals,
            "min": round(min(fps_vals), 1) if fps_vals else None,
            "avg": round(statistics.mean(fps_vals), 1) if fps_vals else None,
            "max": round(max(fps_vals), 1) if fps_vals else None,
            "stdev": round(statistics.stdev(fps_vals), 2) if len(fps_vals) >= 2 else 0.0,
        },
        "heapMb": {
            "samples": [round(x, 1) for x in used_mb],
            "min": round(min(used_mb), 1) if used_mb else None,
            "max": round(max(used_mb), 1) if used_mb else None,
            "maxLimit": round(max_mb[0], 1) if max_mb else None,
            "delta": round(used_mb[-1] - used_mb[0], 1) if len(used_mb) >= 2 else None,
        },
        "rpcLatencyMs": {
            "avg": round(statistics.mean(rpc_latencies), 2) if rpc_latencies else None,
            "max": round(max(rpc_latencies), 2) if rpc_latencies else None,
        },
        "logs": {
            "warnCount": len(warn_entries),
            "errorCount": len(err_entries),
            "topWarnLoggers": warn_by_logger.most_common(8),
            "topErrorLoggers": err_by_logger.most_common(8),
            "recentErrors": err_entries[-25:],
            "recentWarnings": warn_entries[-15:],
        },
        "events": {
            "count": len(event_entries),
            "byType": event_types.most_common(10),
            "recent": event_entries[-8:],
        },
        "findings": findings,
    }


def print_report(rep: Dict[str, Any]) -> None:
    print("=== LIVE PERFORMANCE & LOG PROFILER ===")
    print(f"Samples     : {rep['samplesCount']} | RPC Latency avg={rep['rpcLatencyMs']['avg']}ms max={rep['rpcLatencyMs']['max']}ms")
    print(f"FPS         : {rep['fps']}")
    print(f"JVM Heap MB : {rep['heapMb']}")

    last = rep["rawLastSample"]
    extra_keys = [k for k in last.keys() if k not in ("ok", "fps", "memory", "jvmMemory")]
    if extra_keys:
        print("Extra Metrics:", {k: last[k] for k in extra_keys})

    print(f"\n--- Logs (WARN+={rep['logs']['warnCount']}, ERROR={rep['logs']['errorCount']}) ---")
    print("  Top WARN loggers :", rep["logs"]["topWarnLoggers"])
    print("  Top ERROR loggers:", rep["logs"]["topErrorLoggers"])
    non_mcp_errs = [e for e in rep["logs"]["recentErrors"] if e.get("logger") != "mcmcp"]
    for err in (non_mcp_errs or rep["logs"]["recentErrors"])[-8:]:
        msg = str(err.get("message", ""))[:220].replace("\n", " ")
        print(f"  [ERR] [{err.get('logger')}] {msg}")

    print(f"\n--- Client Events (count={rep['events']['count']}) ---")
    print("  By type:", rep["events"]["byType"])
    for ev in rep["events"]["recent"][-5:]:
        print(f"  [EV] {ev}")

    print("\n--- Automated Findings ---")
    if rep["findings"]:
        for f in rep["findings"]:
            print(f"  [!] {f}")
    else:
        print("  [OK] Stable FPS/heap and zero critical errors in current window.")


def main() -> None:
    parser = argparse.ArgumentParser(description="Profile Minecraft FPS, heap, logs, and events via MCP.")
    parser.add_argument("--config", help="Path to mcmcp.json")
    parser.add_argument("--samples", type=int, default=8)
    parser.add_argument("--interval", type=float, default=0.6)
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args()

    rep = run_profiler(args.config, args.samples, args.interval)
    if args.json:
        print(json.dumps(rep, indent=2))
    else:
        print_report(rep)


if __name__ == "__main__":
    main()