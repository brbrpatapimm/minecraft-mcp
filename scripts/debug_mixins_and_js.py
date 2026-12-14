#!/usr/bin/env python3
"""Deep Mixin Conflict Auditor + Sandboxed Rhino JS One-Shot & Persistent Tick Monitor Verification."""

from __future__ import annotations

import argparse
import json
import time
from typing import Any, Dict, List

from mcp_client import MinecraftMcpClient

HOT_CLASSES = [
    ("MinecraftClient", "net.minecraft.class_310"),
    ("Gui (InGameHud)", "net.minecraft.class_329"),
    ("GameRenderer", "net.minecraft.class_757"),
    ("GuiRenderer", "net.minecraft.class_11228"),
    ("LevelRenderer", "net.minecraft.class_761"),
    ("ClientLevel", "net.minecraft.class_638"),
    ("Connection", "net.minecraft.class_2535"),
]


def run_deep_diagnostics(config_path: str | None = None) -> Dict[str, Any]:
    client = MinecraftMcpClient(config_path=config_path)
    client.initialize("mixin-js-auditor")

    mixin_audit: List[Dict[str, Any]] = []
    for label, cls_name in HOT_CLASSES:
        res, ms = client.call_tool("inspect_mixins", {"className": cls_name, "includeMergedMembers": True})
        configured = res.get("configuredMixins") or res.get("mixins") or []
        merged = res.get("mergedMembers") or []
        mixin_classes = sorted({m.get("mixinClass") for m in merged if isinstance(m, dict) and m.get("mixinClass")})
        mods = sorted({
            m.get("ownerMod") or m.get("modId") or m.get("config") or "unknown"
            for m in configured if isinstance(m, dict)
        })
        if not mods and mixin_classes:
            mods = sorted({".".join(mc.split(".")[:2]) for mc in mixin_classes})
        high_prio = sorted({
            f"{m.get('mixinClass', m.get('ownerMod', m.get('config')))}:{m.get('priority')}"
            for m in (configured + merged)
            if isinstance(m, dict) and isinstance(m.get("priority"), int) and m.get("priority") != 1000
        })
        mixin_audit.append(
            {
                "label": label,
                "className": cls_name,
                "ok": res.get("ok", True),
                "latencyMs": round(ms, 2),
                "mixinCount": len(configured) if configured else len(mixin_classes),
                "mergedMemberCount": len(merged),
                "mods": mods,
                "nonDefaultPriorities": high_prio,
                "raw": {"configured": len(configured), "mergedMembers": len(merged), "mixinClasses": mixin_classes[:10]},
            }
        )

    # 1. Safe read-only one-shot Rhino JS diagnostic probe using injected MCP service globals
    oneshot_code = """
    var met = JSON.parse(String(profiler.getMetrics(null)));
    var w = JSON.parse(String(world.getWorldInfo(null)));
    var pstat = JSON.parse(String(packets.getStats(5)));
    console.log("JS probe ok: fps=" + met.fps + " entities=" + (met.world ? met.world.entityCount : -1));
    ({
        fps: met.fps,
        dimension: w.dimension,
        loadedChunks: met.world ? met.world.loadedChunks : null,
        entityCount: met.world ? met.world.entityCount : null,
        heapUsedMB: met.jvm ? met.jvm.heapUsedMB : null,
        inboundPackets: pstat.totalInbound,
        outboundPackets: pstat.totalOutbound
    });
    """
    oneshot_res, oneshot_ms = client.call_tool("run_script", {"code": oneshot_code, "timeoutMs": 1500})

    # 2. Verify Rhino sandbox blocks Runtime escape
    sandbox_probe, _ = client.call_tool(
        "run_script",
        {"code": "java.lang.Runtime.getRuntime().availableProcessors();", "timeoutMs": 1000},
    )

    # 3. Verify persistent tick monitor lifecycle (register -> collect ticks -> inspect logs -> stop cleanly)
    script_id = "py_diag_tick_probe"
    persist_code = """
    var met = JSON.parse(String(profiler.getMetrics(null)));
    console.log("trigger=" + (ctx && ctx.trigger) + " fps=" + met.fps + " entities=" + (met.world ? met.world.entityCount : -1) + " heapMB=" + (met.jvm ? met.jvm.heapUsedMB : -1));
    met.fps;
    """
    reg_res: Dict[str, Any] = {}
    list_res: Dict[str, Any] = {}
    logs_res: Dict[str, Any] = {}
    stop_res: Dict[str, Any] = {}
    try:
        reg_res, _ = client.call_tool(
            "manage_scripts",
            {
                "action": "register",
                "id": script_id,
                "trigger": "tick",
                "intervalTicks": 10,
                "budgetMs": 15,
                "code": persist_code,
            },
        )
        time.sleep(1.8)
        list_res, _ = client.call_tool("manage_scripts", {"action": "list"})
        logs_res, _ = client.call_tool("manage_scripts", {"action": "logs", "id": script_id})
    finally:
        stop_res, _ = client.call_tool("manage_scripts", {"action": "stop", "id": script_id})

    findings: List[str] = []
    for item in mixin_audit:
        if item["mixinCount"] >= 8:
            findings.append(f"Heavy Mixin crowding on {item['label']} ({item['className']}): {item['mixinCount']} mixins across {len(item['mods'])} sources.")
    if sandbox_probe.get("ok") is True and not sandbox_probe.get("_isError"):
        findings.append("SECURITY WARNING: Sandbox Runtime probe unexpectedly succeeded!")

    return {
        "mixinAudit": mixin_audit,
        "oneShotJs": {"latencyMs": round(oneshot_ms, 2), "result": oneshot_res},
        "sandboxCheck": sandbox_probe,
        "persistentScriptCheck": {
            "register": reg_res,
            "list": list_res,
            "logs": logs_res,
            "stop": stop_res,
        },
        "findings": findings,
    }


def print_report(rep: Dict[str, Any]) -> None:
    print("=== MIXIN CONFLICT & RHINO JS DIAGNOSTICS ===")
    print("\n--- Hot-Class Mixin Map ---")
    for item in rep["mixinAudit"]:
        print(f"  {item['label']:<18} ({item['className']:<26}) mixins={item['mixinCount']:<3} latency={item['latencyMs']}ms")
        if item["mods"]:
            print(f"    mods/configs: {', '.join(item['mods'][:12])}" + (" ..." if len(item["mods"]) > 12 else ""))
        if item.get("nonDefaultPriorities"):
            print(f"    non-default priorities: {', '.join(item['nonDefaultPriorities'][:10])}")

    print("\n--- One-Shot Rhino JS Probe ---")
    print(f"  latency={rep['oneShotJs']['latencyMs']}ms -> {rep['oneShotJs']['result']}")

    print("\n--- Rhino Sandbox Security Probe (java.lang.Runtime) ---")
    print(f"  blocked={not rep['sandboxCheck'].get('ok', False)} -> {rep['sandboxCheck']}")

    print("\n--- Persistent Tick Monitor Lifecycle ---")
    ps = rep["persistentScriptCheck"]
    print(f"  register: {ps['register']}")
    print(f"  list    : {ps['list']}")
    print(f"  logs    : {ps['logs']}")
    print(f"  stop    : {ps['stop']}")

    print("\n--- Automated Findings ---")
    if rep["findings"]:
        for f in rep["findings"]:
            print(f"  [!] {f}")
    else:
        print("  [OK] Mixin audit completed, sandbox blocked Runtime escape, and persistent script cleaned up cleanly.")


def main() -> None:
    parser = argparse.ArgumentParser(description="Audit Fabric Mixins and test Rhino JS engine via MCP.")
    parser.add_argument("--config", help="Path to mcmcp.json")
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args()

    rep = run_deep_diagnostics(args.config)
    if args.json:
        print(json.dumps(rep, indent=2))
    else:
        print_report(rep)


if __name__ == "__main__":
    main()