#!/usr/bin/env python3
"""Live C2S/S2C Network Packet Rate & Hotspot Analyzer."""

from __future__ import annotations

import argparse
import json
import time
from collections import Counter
from typing import Any, Dict, List

from mcp_client import MinecraftMcpClient


def run_packet_analysis(config_path: str | None = None, window_s: float = 4.0) -> Dict[str, Any]:
    client = MinecraftMcpClient(config_path=config_path)
    client.initialize("packet-analyzer")

    stats_before, _ = client.call_tool("query_packets", {"action": "stats", "topN": 20})
    snap_before, _ = client.call_tool("query_packets", {"action": "query", "limit": 5, "includeFields": False})
    before_packets = snap_before.get("packets") or []
    last_id = max((int(p.get("id", 0)) for p in before_packets), default=0)

    t0 = time.perf_counter()
    time.sleep(window_s)
    elapsed = time.perf_counter() - t0

    window_res, _ = client.call_tool(
        "query_packets",
        {"action": "query", "sinceId": last_id, "limit": 500, "includeFields": False},
    )
    stats_after, _ = client.call_tool("query_packets", {"action": "stats", "topN": 20})

    pkts: List[Dict[str, Any]] = window_res.get("packets") or []
    dir_counts = Counter(p.get("direction", "?") for p in pkts)
    name_counts = Counter(
        f"{p.get('direction', '?')}:{p.get('packetId') or p.get('className') or p.get('name', 'unknown')}"
        for p in pkts
    )

    in_before = int(stats_before.get("totalInbound", 0))
    out_before = int(stats_before.get("totalOutbound", 0))
    in_after = int(stats_after.get("totalInbound", 0))
    out_after = int(stats_after.get("totalOutbound", 0))
    delta_in = max(0, in_after - in_before)
    delta_out = max(0, out_after - out_before)
    delta_total = delta_in + delta_out
    pps = delta_total / max(0.01, elapsed)

    capture_fields = stats_after.get("captureFieldsEnabled", stats_after.get("captureFields"))
    findings: List[str] = []
    if pps > 250:
        findings.append(f"High packet traffic: ~{pps:.1f} packets/sec over {elapsed:.2f}s (S2C={delta_in}, C2S={delta_out}).")
    if capture_fields is True:
        findings.append("Packet field reflection is currently ON; turn OFF during normal play to avoid Netty GC overhead.")
    if not pkts and delta_total == 0:
        findings.append("Zero new packets captured in window (player may be in menu/paused or disconnected).")

    return {
        "windowSeconds": round(elapsed, 2),
        "captureEnabled": stats_after.get("captureEnabled"),
        "captureFields": capture_fields,
        "totalCapturedLifetime": in_after + out_after,
        "lifetimeInbound": in_after,
        "lifetimeOutbound": out_after,
        "deltaCaptured": delta_total,
        "deltaInbound": delta_in,
        "deltaOutbound": delta_out,
        "packetsPerSecond": round(pps, 2),
        "windowSampleSize": len(pkts),
        "windowByDirection": dict(dir_counts),
        "topWindowPackets": name_counts.most_common(15),
        "lifetimeStats": stats_after,
        "findings": findings,
    }


def print_report(rep: Dict[str, Any]) -> None:
    print("=== LIVE NETWORK PACKET ANALYZER ===")
    print(
        f"Window={rep['windowSeconds']}s | Delta={rep['deltaCaptured']} pkts | Rate={rep['packetsPerSecond']} pkt/s | "
        f"Capture={rep['captureEnabled']} | FieldReflection={rep['captureFields']}"
    )
    print(f"Window Directions (sampled {rep['windowSampleSize']}): {rep['windowByDirection']}")

    print("\n--- Top Packets in Live Window ---")
    for name, cnt in rep["topWindowPackets"]:
        rate = cnt / max(0.01, rep["windowSeconds"])
        print(f"  {name:<65} count={cnt:<4} ({rate:.1f}/s)")

    top_life = rep["lifetimeStats"].get("topPackets") or rep["lifetimeStats"].get("counts") or []
    if top_life:
        print("\n--- Lifetime Top Packets (from stats) ---")
        if isinstance(top_life, list):
            for item in top_life[:10]:
                print(f"  {item}")
        elif isinstance(top_life, dict):
            for k, v in list(top_life.items())[:10]:
                print(f"  {k}: {v}")

    print("\n--- Automated Findings ---")
    if rep["findings"]:
        for f in rep["findings"]:
            print(f"  [!] {f}")
    else:
        print("  [OK] Network packet rate is healthy and zero-reflection default is active.")


def main() -> None:
    parser = argparse.ArgumentParser(description="Analyze live Minecraft C2S/S2C network packets via MCP.")
    parser.add_argument("--config", help="Path to mcmcp.json")
    parser.add_argument("--window", type=float, default=4.0)
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args()

    rep = run_packet_analysis(args.config, args.window)
    if args.json:
        print(json.dumps(rep, indent=2))
    else:
        print_report(rep)


if __name__ == "__main__":
    main()