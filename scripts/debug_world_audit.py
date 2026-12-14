#!/usr/bin/env python3
"""Live World, Player, Entity, BlockEntity, Raycast, GUI, and Chunk Hotspot Debugger."""

from __future__ import annotations

import argparse
import json
from collections import Counter
from typing import Any, Dict, List

from mcp_client import MinecraftMcpClient, format_vec3


def run_audit(config_path: str | None = None, entity_radius: int = 192, be_radius: int = 32, chunk_radius: int = 6) -> Dict[str, Any]:
    client = MinecraftMcpClient(config_path=config_path)
    init_res, init_ms = client.initialize("world-audit")

    timings: Dict[str, float] = {"initialize": round(init_ms, 2)}
    world, timings["get_world_info"] = client.call_tool("get_world_info")
    player, timings["get_player_state"] = client.call_tool("get_player_state", {"includeInventory": True})
    ray, timings["raycast"] = client.call_tool("raycast", {"maxDistance": 64.0, "includeFluids": True})
    gui, timings["inspect_gui"] = client.call_tool("inspect_gui", {"includeEmptySlots": False})
    chunks, timings["get_chunk_summary"] = client.call_tool("get_chunk_summary", {"chunkRadius": chunk_radius})
    entities, timings["scan_entities"] = client.call_tool(
        "scan_entities", {"radius": entity_radius, "maxResults": 250, "includePlayer": False}
    )
    block_entities, timings["scan_blocks_be"] = client.call_tool(
        "scan_blocks", {"radius": be_radius, "onlyBlockEntities": True, "maxResults": 200}
    )

    entity_list: List[Dict[str, Any]] = entities.get("entities") or entities.get("results") or []
    entity_counts = Counter(e.get("type", "unknown") for e in entity_list)
    closest_entities = sorted(entity_list, key=lambda e: e.get("distance", 9999.0))[:10]

    be_list: List[Dict[str, Any]] = block_entities.get("blocks") or block_entities.get("results") or []
    be_counts = Counter(b.get("block", b.get("id", "unknown")) for b in be_list)

    findings: List[str] = []
    if len(entity_list) >= 120:
        findings.append(f"High nearby entity density: {len(entity_list)} entities within {entity_radius}m (top: {entity_counts.most_common(3)}).")
    if len(be_list) >= 80:
        findings.append(f"High nearby block-entity count: {len(be_list)} block entities within {be_radius}m (can pressure client frame time).")
    if not world.get("ok", True):
        findings.append(f"World info warning: {world.get('error', 'unknown')}")

    return {
        "server": init_res.get("serverInfo", {}),
        "timingsMs": {k: round(v, 2) for k, v in timings.items()},
        "world": world,
        "player": player,
        "raycast": ray,
        "gui": gui,
        "chunkSummary": chunks,
        "entityAudit": {
            "radius": entity_radius,
            "returned": len(entity_list),
            "totalMatched": entities.get("totalMatched", entities.get("total", len(entity_list))),
            "topTypes": entity_counts.most_common(12),
            "closest": [
                {
                    "type": e.get("type"),
                    "name": e.get("name"),
                    "distance": round(float(e.get("distance", 0.0)), 2),
                    "pos": e.get("pos") or {"x": e.get("x"), "y": e.get("y"), "z": e.get("z")},
                }
                for e in closest_entities
            ],
        },
        "blockEntityAudit": {
            "radius": be_radius,
            "returned": len(be_list),
            "totalMatched": block_entities.get("totalMatched", block_entities.get("total", len(be_list))),
            "topTypes": be_counts.most_common(12),
        },
        "findings": findings,
    }


def print_report(rep: Dict[str, Any]) -> None:
    print("=== WORLD & ENTITY AUDIT ===")
    print(f"MCP Server : {rep['server'].get('name')} v{rep['server'].get('version')}")
    print(f"RPC Latency: {rep['timingsMs']}")

    w = rep["world"]
    print("\n--- World Info ---")
    for k in ("dimension", "serverAddress", "serverBrand", "isMultiplayer", "dayTime", "gameTime", "weather", "raining", "thundering", "difficulty", "loadedEntities", "playerCount", "onlinePlayers"):
        if k in w:
            val = w[k]
            if isinstance(val, list) and len(val) > 8:
                val = f"{len(val)} entries (sample: {val[:5]})"
            print(f"  {k}: {val}")

    p = rep["player"]
    print("\n--- Player State ---")
    if p.get("ok") is False:
        print(f"  Not in world / error: {p}")
    else:
        pos = p.get("position") or p.get("pos")
        print(f"  name={p.get('name')} gamemode={p.get('gameMode', p.get('gamemode'))} health={p.get('health')}/{p.get('maxHealth')} food={p.get('foodLevel', p.get('food'))} ping={p.get('pingMs', p.get('ping'))}")
        print(f"  pos={format_vec3(pos)} yaw={p.get('yaw')} pitch={p.get('pitch')} onGround={p.get('onGround')} biome={p.get('biome')}")
        if p.get("mainHand") or p.get("selectedSlot") is not None:
            print(f"  selectedSlot={p.get('selectedSlot')} mainHand={p.get('mainHand')} offHand={p.get('offHand')}")
        inv = p.get("inventory")
        if isinstance(inv, list):
            non_empty = [
                i for i in inv
                if isinstance(i, dict)
                and not i.get("empty", False)
                and (i.get("id") or i.get("item")) not in (None, "minecraft:air")
            ]
            sample_items = [f"{i.get('name') or i.get('id')}x{i.get('count', 1)}" for i in non_empty[:6]]
            print(f"  nonEmptyInventorySlots={len(non_empty)} sample={sample_items}")

    print("\n--- Raycast & GUI ---")
    print(f"  raycast: {rep['raycast']}")
    gui = rep["gui"]
    print(f"  gui: screen={gui.get('screenClass', gui.get('screen'))} title={gui.get('title')} hasScreen={gui.get('hasScreen', gui.get('open'))}")

    print("\n--- Chunk Summary ---")
    cs = rep["chunkSummary"]
    print(f"  loadedChunks={cs.get('loadedChunks', cs.get('totalLoadedChunks'))} totalEntitiesInArea={cs.get('totalEntities')} totalBlockEntitiesInArea={cs.get('totalBlockEntities')}")
    top_chunks = cs.get("topEntityChunks") or cs.get("hotspots") or cs.get("chunks") or []
    for item in top_chunks[:6]:
        print(f"  chunk_hotspot: {item}")

    ea = rep["entityAudit"]
    print(f"\n--- Nearby Entities (r={ea['radius']}m, returned={ea['returned']}, total={ea['totalMatched']}) ---")
    for etype, cnt in ea["topTypes"]:
        print(f"  {etype}: {cnt}")
    if ea["closest"]:
        print("  Closest 5:")
        for e in ea["closest"][:5]:
            print(f"    - {e['type']} ({e['name']}) dist={e['distance']}m")

    ba = rep["blockEntityAudit"]
    print(f"\n--- Nearby Block Entities (r={ba['radius']}m, returned={ba['returned']}, total={ba['totalMatched']}) ---")
    for btype, cnt in ba["topTypes"]:
        print(f"  {btype}: {cnt}")

    print("\n--- Automated Findings ---")
    if rep["findings"]:
        for f in rep["findings"]:
            print(f"  [!] {f}")
    else:
        print("  [OK] No world entity/block-entity density anomalies detected.")


def main() -> None:
    parser = argparse.ArgumentParser(description="Audit live Minecraft world via MCP.")
    parser.add_argument("--config", help="Path to mcmcp.json")
    parser.add_argument("--entity-radius", type=int, default=192)
    parser.add_argument("--be-radius", type=int, default=32)
    parser.add_argument("--chunk-radius", type=int, default=6)
    parser.add_argument("--json", action="store_true", help="Emit raw JSON output")
    args = parser.parse_args()

    report = run_audit(args.config, args.entity_radius, args.be_radius, args.chunk_radius)
    if args.json:
        print(json.dumps(report, indent=2))
    else:
        print_report(report)


if __name__ == "__main__":
    main()