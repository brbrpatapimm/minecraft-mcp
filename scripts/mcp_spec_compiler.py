#!/usr/bin/env python3
"""
Canonical Test IR, Strict Schema v1 Adapter, Schema v2 Parser, Recorded Draft Normalizer,
Thin Assertion Macros, 7-Status Classification, and OS PID Lock (LocalClientLock).
"""

from __future__ import annotations

import copy
import hashlib
import os
import threading
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

from mcp_predicates import (
    PredicateValidationError,
    normalize_expectations,
    validate_expect_error,
)


class TestStatus:
    __test__ = False
    PASS = "PASS"
    FAIL = "FAIL"
    ERROR = "ERROR"
    BLOCKED = "BLOCKED"
    SKIP = "SKIP"
    INCONCLUSIVE = "INCONCLUSIVE"
    CANCELLED = "CANCELLED"


STATUS_EXIT_CODES: Dict[str, int] = {
    TestStatus.PASS: 0,
    TestStatus.FAIL: 1,
    TestStatus.ERROR: 2,
    TestStatus.BLOCKED: 3,
    TestStatus.SKIP: 0,
    TestStatus.INCONCLUSIVE: 4,
    TestStatus.CANCELLED: 130,
}


class SpecValidationError(ValueError):
    """Raised when an input test spec cannot be compiled into Canonical IR."""


ALLOWED_ROOT_KEYS: Set[str] = frozenset({
    "schemaVersion",
    "name",
    "description",
    "tags",
    "enabled",
    "specKind",
    "screenshotOnFailure",
    "screenshotMarksOnFailure",
    "useLease",
    "leaseTtlMs",
    "usePidLock",
    "preflight",
    "setup",
    "steps",
    "teardown",
    "cleanupPolicy",
    # Recorder draft metadata
    "truncated",
    "droppedSteps",
    "maxSteps",
    "recordedAt",
    "generator",
    "minecraftVersion",
    "world",
    "notes",
})

ALLOWED_PREFLIGHT_KEYS: Set[str] = frozenset({
    "enabled",
    "checkKillSwitch",
    "requireInWorld",
    "requireInputSimulation",
    "requireUiControl",
    "requireScripts",
    "requireNoPersistentScripts",
    "requireDimension",
    "requireMode",
    "skipOnModeMismatch",
    "statusExpect",
    "snapshotExpect",
})

ALLOWED_CLEANUP_KEYS: Set[str] = frozenset({
    "releaseOwnedKeys",
    "cancelOwnedMoves",
    "closeMutatedGui",
    "clearOwnedOverlays",
    "stopOwnedScripts",
    "cleanupTimeoutSec",
    "runTeardownOnLeaseLoss",
})

COMMON_STEP_KEYS: Set[str] = frozenset({
    "id",
    "name",
    "description",
    "expect",
    "expectError",
    "timeoutMs",
    "retries",
    "retryDelayMs",
    "continueOnError",
    "saveAs",
})

MACRO_ALIASES: Dict[str, str] = {
    "assertBlock": "assert_block",
    "assert_block": "assert_block",
    "assertInventory": "assert_inventory",
    "assert_inventory": "assert_inventory",
    "assertEntity": "assert_entity",
    "assert_entity": "assert_entity",
    "assertChat": "assert_chat",
    "assert_chat": "assert_chat",
    "assertPacket": "assert_packet",
    "assert_packet": "assert_packet",
    "assertLog": "assert_log",
    "assert_log": "assert_log",
    "assertEvent": "assert_event",
    "assert_event": "assert_event",
    "assertMetrics": "assert_metrics",
    "assert_metrics": "assert_metrics",
    "assertScreen": "assert_screen",
    "assert_screen": "assert_screen",
    "assertSnapshot": "assert_snapshot",
    "assert_snapshot": "assert_snapshot",
}


@dataclass
class PreflightConfig:
    enabled: bool = False
    check_kill_switch: bool = True
    require_in_world: bool = False
    require_input_simulation: Optional[bool] = None
    require_ui_control: Optional[bool] = None
    require_scripts: Optional[bool] = None
    require_no_persistent_scripts: bool = False
    require_dimension: Optional[str] = None
    require_mode: Optional[str] = None
    skip_on_mode_mismatch: bool = True
    status_expect: List[Dict[str, Any]] = field(default_factory=list)
    snapshot_expect: List[Dict[str, Any]] = field(default_factory=list)


@dataclass
class CleanupPolicy:
    release_owned_keys: bool = True
    cancel_owned_moves: bool = True
    close_mutated_gui: bool = True
    clear_owned_overlays: bool = True
    stop_owned_scripts: bool = True
    cleanup_timeout_sec: float = 5.0
    run_teardown_on_lease_loss: bool = False


@dataclass
class CanonicalStep:
    index: int
    step_id: str
    kind: str
    tool: Optional[str] = None
    arguments: Dict[str, Any] = field(default_factory=dict)
    expect: List[Dict[str, Any]] = field(default_factory=list)
    expect_error: Optional[Dict[str, Any]] = None
    timeout_ms: int = 4000
    retries: int = 0
    retry_delay_ms: int = 250
    continue_on_error: bool = False
    save_as: Optional[str] = None
    meta: Dict[str, Any] = field(default_factory=dict)


@dataclass
class CanonicalSpec:
    name: str
    schema_version: int
    spec_kind: str
    enabled: bool
    screenshot_on_failure: bool
    screenshot_marks_on_failure: bool
    use_lease: bool
    lease_ttl_ms: int
    use_pid_lock: bool
    preflight: PreflightConfig
    cleanup_policy: CleanupPolicy
    setup: List[CanonicalStep]
    steps: List[CanonicalStep]
    teardown: List[CanonicalStep]
    tags: List[str] = field(default_factory=list)
    description: str = ""
    warnings: List[str] = field(default_factory=list)


def normalize_recorded_draft(raw: Dict[str, Any]) -> Tuple[Dict[str, Any], List[str]]:
    if not isinstance(raw, dict):
        raise SpecValidationError("Spec root must be a JSON object.")

    spec = copy.deepcopy(raw)
    warnings: List[str] = []
    if spec.get("truncated"):
        warnings.append(
            f"Spec was truncated during recording (droppedSteps={spec.get('droppedSteps', 0)})."
        )

    is_draft = str(spec.get("specKind", "")).lower() in ("recorded_draft", "recorded")
    if is_draft and isinstance(spec.get("steps"), list):
        normalized_steps: List[Dict[str, Any]] = []
        for step in spec["steps"]:
            if not isinstance(step, dict):
                normalized_steps.append(step)
                continue
            cleaned = copy.deepcopy(step)
            for meta_key in ("recordedAtMs", "tick", "note", "comment"):
                cleaned.pop(meta_key, None)
            normalized_steps.append(cleaned)
        spec["steps"] = normalized_steps
    return spec, warnings


def _compile_preflight(raw_pf: Any) -> PreflightConfig:
    if raw_pf is None:
        return PreflightConfig(enabled=False)
    if not isinstance(raw_pf, dict):
        raise SpecValidationError("'preflight' must be an object.")
    unknown = set(raw_pf.keys()) - ALLOWED_PREFLIGHT_KEYS
    if unknown:
        raise SpecValidationError(f"'preflight' has unknown keys: {sorted(unknown)}")

    req_mode = raw_pf.get("requireMode")
    if req_mode is not None:
        req_mode = str(req_mode).lower().strip()
        if req_mode not in ("singleplayer", "multiplayer"):
            raise SpecValidationError("'preflight.requireMode' must be 'singleplayer' or 'multiplayer'.")

    try:
        status_expect = normalize_expectations(raw_pf.get("statusExpect"), -1)
        snapshot_expect = normalize_expectations(raw_pf.get("snapshotExpect"), -1)
    except PredicateValidationError as exc:
        raise SpecValidationError(str(exc)) from exc

    return PreflightConfig(
        enabled=bool(raw_pf.get("enabled", True)),
        check_kill_switch=bool(raw_pf.get("checkKillSwitch", True)),
        require_in_world=bool(raw_pf.get("requireInWorld", False)),
        require_input_simulation=(
            bool(raw_pf["requireInputSimulation"])
            if "requireInputSimulation" in raw_pf and raw_pf["requireInputSimulation"] is not None
            else None
        ),
        require_ui_control=(
            bool(raw_pf["requireUiControl"])
            if "requireUiControl" in raw_pf and raw_pf["requireUiControl"] is not None
            else None
        ),
        require_scripts=(
            bool(raw_pf["requireScripts"])
            if "requireScripts" in raw_pf and raw_pf["requireScripts"] is not None
            else None
        ),
        require_no_persistent_scripts=bool(raw_pf.get("requireNoPersistentScripts", False)),
        require_dimension=(
            str(raw_pf["requireDimension"]).strip()
            if raw_pf.get("requireDimension") is not None
            else None
        ),
        require_mode=req_mode,
        skip_on_mode_mismatch=bool(raw_pf.get("skipOnModeMismatch", True)),
        status_expect=status_expect,
        snapshot_expect=snapshot_expect,
    )


def _compile_cleanup_policy(raw_cp: Any) -> CleanupPolicy:
    if raw_cp is None:
        return CleanupPolicy()
    if not isinstance(raw_cp, dict):
        raise SpecValidationError("'cleanupPolicy' must be an object.")
    unknown = set(raw_cp.keys()) - ALLOWED_CLEANUP_KEYS
    if unknown:
        raise SpecValidationError(f"'cleanupPolicy' has unknown keys: {sorted(unknown)}")
    return CleanupPolicy(
        release_owned_keys=bool(raw_cp.get("releaseOwnedKeys", True)),
        cancel_owned_moves=bool(raw_cp.get("cancelOwnedMoves", True)),
        close_mutated_gui=bool(raw_cp.get("closeMutatedGui", True)),
        clear_owned_overlays=bool(raw_cp.get("clearOwnedOverlays", True)),
        stop_owned_scripts=bool(raw_cp.get("stopOwnedScripts", True)),
        cleanup_timeout_sec=max(1.0, min(float(raw_cp.get("cleanupTimeoutSec", 5.0)), 30.0)),
        run_teardown_on_lease_loss=bool(raw_cp.get("runTeardownOnLeaseLoss", False)),
    )


def _compile_macro_step(
    macro_name: str,
    cfg: Any,
    step: Dict[str, Any],
    *,
    idx: int,
    step_id: str,
    expect: List[Dict[str, Any]],
    expect_error: Optional[Dict[str, Any]],
    retries: int,
    retry_delay_ms: int,
    continue_on_error: bool,
    save_as: Optional[str],
) -> CanonicalStep:
    params: Dict[str, Any] = copy.deepcopy(cfg) if isinstance(cfg, dict) else {}

    if macro_name == "assert_screen":
        expected_screen = str(cfg if not isinstance(cfg, dict) else params.get("screen", params.get("expected", "")))
        if not expected_screen:
            raise SpecValidationError(f"Step #{idx} assertScreen requires a non-empty screen name.")
        return CanonicalStep(
            index=idx,
            step_id=step_id,
            kind="assert_screen",
            tool="screen_ui",
            arguments={"action": "inspect"},
            expect=expect,
            expect_error=expect_error,
            timeout_ms=int(step.get("timeoutMs", params.get("timeoutMs", 2000))),
            retries=retries,
            retry_delay_ms=retry_delay_ms,
            continue_on_error=continue_on_error,
            save_as=save_as,
            meta={"expectedScreen": expected_screen, "exact": bool(params.get("exact", False))},
        )

    if macro_name == "assert_snapshot":
        snap_args = step.get("arguments") if isinstance(step.get("arguments"), dict) else params.get("arguments")
        if snap_args is None:
            snap_args = {"includeHud": True}
        if not isinstance(snap_args, dict):
            raise SpecValidationError(f"Step #{idx} assertSnapshot 'arguments' must be an object.")
        if isinstance(cfg, dict) and ("subset" in cfg or "allowlist" in cfg or "ignoreFields" in cfg):
            rule: Dict[str, Any] = {
                "path": "$",
                "op": "subset",
                "value": copy.deepcopy(cfg.get("subset", {})),
            }
            for opt_k in ("epsilon", "allowlist", "ignoreFields", "unordered"):
                if opt_k in cfg:
                    rule[opt_k] = copy.deepcopy(cfg[opt_k])
            snap_expect = [rule] + expect
        else:
            try:
                snap_expect = normalize_expectations(cfg, idx) + expect
            except PredicateValidationError as exc:
                raise SpecValidationError(str(exc)) from exc
        return CanonicalStep(
            index=idx,
            step_id=step_id,
            kind="assert_snapshot",
            tool="get_snapshot",
            arguments=copy.deepcopy(snap_args),
            expect=snap_expect,
            expect_error=expect_error,
            timeout_ms=int(step.get("timeoutMs", 4000)),
            retries=retries,
            retry_delay_ms=retry_delay_ms,
            continue_on_error=continue_on_error,
            save_as=save_as,
        )

    if macro_name == "assert_block":
        if not isinstance(cfg, dict) or not all(k in cfg for k in ("x", "y", "z")):
            raise SpecValidationError(f"Step #{idx} assert_block requires 'x', 'y', and 'z'.")
        rules = list(expect)
        want_block = str(cfg.get("block", cfg.get("id"))) if ("block" in cfg or "id" in cfg) else None
        if "properties" in cfg:
            rules.append({"path": "properties", "op": "subset", "value": copy.deepcopy(cfg["properties"])})
        return CanonicalStep(
            index=idx,
            step_id=step_id,
            kind="assert_block",
            tool="get_block_at",
            arguments={"x": cfg["x"], "y": cfg["y"], "z": cfg["z"]},
            expect=rules,
            expect_error=expect_error,
            timeout_ms=int(step.get("timeoutMs", 4000)),
            retries=retries,
            retry_delay_ms=retry_delay_ms,
            continue_on_error=continue_on_error,
            save_as=save_as,
            meta={"wantBlock": want_block},
        )

    if macro_name == "assert_inventory":
        if not isinstance(cfg, dict):
            raise SpecValidationError(f"Step #{idx} assert_inventory must be an object.")
        return CanonicalStep(
            index=idx,
            step_id=step_id,
            kind="assert_inventory",
            tool="get_player_state",
            arguments={"includeInventory": True},
            expect=expect,
            expect_error=expect_error,
            timeout_ms=int(step.get("timeoutMs", 4000)),
            retries=retries,
            retry_delay_ms=retry_delay_ms,
            continue_on_error=continue_on_error,
            save_as=save_as,
            meta={
                "item": cfg.get("item") or cfg.get("id"),
                "minCount": int(cfg.get("minCount", 1)),
                "maxCount": cfg.get("maxCount"),
                "slot": cfg.get("slot"),
                "negative": bool(cfg.get("negative", False)),
            },
        )

    if macro_name == "assert_entity":
        if not isinstance(cfg, dict):
            raise SpecValidationError(f"Step #{idx} assert_entity must be an object.")
        scan_args: Dict[str, Any] = {"radius": cfg.get("radius", 32)}
        if cfg.get("type") is not None:
            scan_args["type"] = cfg["type"]
        if cfg.get("limit") is not None:
            scan_args["limit"] = cfg["limit"]
        return CanonicalStep(
            index=idx,
            step_id=step_id,
            kind="assert_entity",
            tool="scan_entities",
            arguments=scan_args,
            expect=expect,
            expect_error=expect_error,
            timeout_ms=int(step.get("timeoutMs", 4000)),
            retries=retries,
            retry_delay_ms=retry_delay_ms,
            continue_on_error=continue_on_error,
            save_as=save_as,
            meta={
                "type": cfg.get("type"),
                "nameContains": cfg.get("nameContains"),
                "minCount": int(cfg.get("minCount", 1)) if not cfg.get("negative") else 0,
                "maxCount": cfg.get("maxCount"),
                "negative": bool(cfg.get("negative", False)),
                "anyMatch": copy.deepcopy(cfg.get("anyMatch")),
                "epsilon": cfg.get("epsilon"),
            },
        )

    if macro_name == "assert_chat":
        if isinstance(cfg, str):
            params = {"contains": cfg}
        elif isinstance(cfg, dict):
            params = cfg
        else:
            raise SpecValidationError(f"Step #{idx} assert_chat must be a string or object.")
        needle = str(params.get("contains", params.get("filter", params.get("regex", ""))))
        is_regex = isinstance(params.get("regex"), str) or bool(params.get("isRegex", False))
        if isinstance(params.get("regex"), str):
            needle = params["regex"]
        timeout_ms = int(step.get("timeoutMs", params.get("timeoutMs", 4000)))
        return CanonicalStep(
            index=idx,
            step_id=step_id,
            kind="assert_chat",
            tool="wait_for",
            arguments={
                "event": "chat_match",
                "filter": needle,
                "timeoutMs": timeout_ms,
                "regex": is_regex,
            },
            expect=expect,
            expect_error=expect_error,
            timeout_ms=timeout_ms,
            retries=retries,
            retry_delay_ms=retry_delay_ms,
            continue_on_error=continue_on_error,
            save_as=save_as,
            meta={
                "needle": needle,
                "explicitSinceSeq": params.get("sinceSeq", step.get("sinceSeq")),
                "negative": bool(params.get("negative", False)),
            },
        )

    if macro_name == "assert_packet":
        if not isinstance(cfg, dict):
            raise SpecValidationError(f"Step #{idx} assert_packet must be an object.")
        wait_mode = bool(cfg.get("wait", False))
        negative = bool(cfg.get("negative", False))
        timeout_ms = int(step.get("timeoutMs", cfg.get("timeoutMs", 4000)))
        if wait_mode and not negative:
            tool = "wait_for"
            args: Dict[str, Any] = {
                "event": "packet_seen",
                "filter": str(cfg.get("name", cfg.get("filter", ""))),
                "timeoutMs": timeout_ms,
            }
            if cfg.get("direction"):
                args["direction"] = str(cfg["direction"])
            if cfg.get("regex"):
                args["regex"] = True
        else:
            tool = "query_packets"
            args = {
                "action": "query",
                "direction": str(cfg.get("direction", "ALL")),
                "limit": int(cfg.get("limit", 100)),
                "includeFields": bool(cfg.get("includeFields", False)),
            }
            if cfg.get("name"):
                args["name"] = str(cfg["name"])
            if cfg.get("regex"):
                args["regex"] = str(cfg["regex"])
        return CanonicalStep(
            index=idx,
            step_id=step_id,
            kind="assert_packet",
            tool=tool,
            arguments=args,
            expect=expect,
            expect_error=expect_error,
            timeout_ms=timeout_ms,
            retries=retries,
            retry_delay_ms=retry_delay_ms,
            continue_on_error=continue_on_error,
            save_as=save_as,
            meta={
                "waitMode": wait_mode and not negative,
                "negative": negative,
                "minCount": int(cfg.get("minCount", 1)),
                "maxCount": cfg.get("maxCount"),
                "explicitSinceId": cfg.get("sinceId"),
            },
        )

    if macro_name == "assert_log":
        if not isinstance(cfg, dict):
            raise SpecValidationError(f"Step #{idx} assert_log must be an object.")
        args = {
            "source": "live",
            "minLevel": str(cfg.get("minLevel", "WARN" if cfg.get("negative") else "INFO")),
            "limit": int(cfg.get("limit", 100)),
            "errorsOnly": bool(cfg.get("errorsOnly", False)),
        }
        if cfg.get("logger"):
            args["logger"] = str(cfg["logger"])
        if cfg.get("regex"):
            args["regex"] = str(cfg["regex"])
        return CanonicalStep(
            index=idx,
            step_id=step_id,
            kind="assert_log",
            tool="query_logs",
            arguments=args,
            expect=expect,
            expect_error=expect_error,
            timeout_ms=int(step.get("timeoutMs", 4000)),
            retries=retries,
            retry_delay_ms=retry_delay_ms,
            continue_on_error=continue_on_error,
            save_as=save_as,
            meta={
                "negative": bool(cfg.get("negative", False)),
                "contains": cfg.get("contains"),
                "minCount": int(cfg.get("minCount", 1)),
                "maxCount": cfg.get("maxCount"),
                "explicitSinceId": cfg.get("sinceId"),
            },
        )

    if macro_name == "assert_event":
        if not isinstance(cfg, dict):
            raise SpecValidationError(f"Step #{idx} assert_event must be an object.")
        args = {"limit": int(cfg.get("limit", 100))}
        if cfg.get("type"):
            args["type"] = str(cfg["type"])
        if cfg.get("regex"):
            args["regex"] = str(cfg["regex"])
        return CanonicalStep(
            index=idx,
            step_id=step_id,
            kind="assert_event",
            tool="query_events",
            arguments=args,
            expect=expect,
            expect_error=expect_error,
            timeout_ms=int(step.get("timeoutMs", 4000)),
            retries=retries,
            retry_delay_ms=retry_delay_ms,
            continue_on_error=continue_on_error,
            save_as=save_as,
            meta={
                "negative": bool(cfg.get("negative", False)),
                "minCount": int(cfg.get("minCount", 1)),
                "maxCount": cfg.get("maxCount"),
                "explicitSinceId": cfg.get("sinceId"),
            },
        )

    if macro_name == "assert_metrics":
        if not isinstance(cfg, dict):
            raise SpecValidationError(f"Step #{idx} assert_metrics must be an object.")
        rules = list(expect)
        if cfg.get("minFps") is not None:
            rules.append({"path": "fps", "op": "gte", "value": float(cfg["minFps"])})
        return CanonicalStep(
            index=idx,
            step_id=step_id,
            kind="assert_metrics",
            tool="get_metrics",
            arguments={},
            expect=rules,
            expect_error=expect_error,
            timeout_ms=int(step.get("timeoutMs", 4000)),
            retries=retries,
            retry_delay_ms=retry_delay_ms,
            continue_on_error=continue_on_error,
            save_as=save_as,
            meta={
                "maxAvgFrameMs": (float(cfg["maxAvgFrameMs"]) if cfg.get("maxAvgFrameMs") is not None else None),
                "maxP95FrameMs": (float(cfg["maxP95FrameMs"]) if cfg.get("maxP95FrameMs") is not None else None),
                "maxP99FrameMs": (float(cfg["maxP99FrameMs"]) if cfg.get("maxP99FrameMs") is not None else None),
            },
        )

    raise SpecValidationError(f"Step #{idx} has unknown macro '{macro_name}'.")


def _compile_step_list(steps_raw: Any, *, phase: str, allow_empty: bool) -> List[CanonicalStep]:
    if steps_raw is None:
        if allow_empty:
            return []
        raise SpecValidationError(f"Spec must define a '{phase}' array.")
    if not isinstance(steps_raw, list):
        raise SpecValidationError(f"Spec '{phase}' must be an array.")
    if not allow_empty and len(steps_raw) == 0:
        raise SpecValidationError(f"Spec '{phase}' must contain at least 1 step.")

    compiled: List[CanonicalStep] = []
    for idx, step in enumerate(steps_raw):
        if not isinstance(step, dict):
            raise SpecValidationError(f"{phase}[{idx}] must be a JSON object.")

        default_id = f"step_{idx}" if phase == "steps" else f"{phase}_{idx}"
        step_id = str(step.get("id") or default_id)
        retries = max(0, int(step.get("retries", 0)))
        retry_delay_ms = max(0, int(step.get("retryDelayMs", 250)))
        continue_on_error = bool(step.get("continueOnError", False))
        save_as = str(step["saveAs"]) if step.get("saveAs") else None

        try:
            expect = normalize_expectations(step.get("expect"), idx)
            expect_error = validate_expect_error(step.get("expectError"), idx)
        except PredicateValidationError as exc:
            raise SpecValidationError(str(exc)) from exc

        if "tool" in step:
            unknown = set(step.keys()) - (COMMON_STEP_KEYS | {"tool", "arguments"})
            if unknown:
                raise SpecValidationError(f"{phase}[{idx}] has unknown keys: {sorted(unknown)}")
            tool_name = str(step["tool"]).strip()
            if not tool_name:
                raise SpecValidationError(f"{phase}[{idx}] has empty 'tool' name.")
            args = step.get("arguments", {})
            if not isinstance(args, dict):
                raise SpecValidationError(f"{phase}[{idx}] 'arguments' must be an object.")
            compiled.append(CanonicalStep(
                index=idx,
                step_id=step_id,
                kind="tool",
                tool=tool_name,
                arguments=copy.deepcopy(args),
                expect=expect,
                expect_error=expect_error,
                timeout_ms=int(step.get("timeoutMs", args.get("timeoutMs", 4000))),
                retries=retries,
                retry_delay_ms=retry_delay_ms,
                continue_on_error=continue_on_error,
                save_as=save_as,
            ))
        elif "assertChatContains" in step:
            unknown = set(step.keys()) - (COMMON_STEP_KEYS | {"assertChatContains", "regex", "sinceSeq", "negative"})
            if unknown:
                raise SpecValidationError(f"{phase}[{idx}] has unknown keys: {sorted(unknown)}")
            needle = str(step["assertChatContains"])
            timeout_ms = int(step.get("timeoutMs", 4000))
            compiled.append(CanonicalStep(
                index=idx,
                step_id=step_id,
                kind="assert_chat",
                tool="wait_for",
                arguments={
                    "event": "chat_match",
                    "filter": needle,
                    "timeoutMs": timeout_ms,
                    "regex": bool(step.get("regex", False)),
                },
                expect=expect,
                expect_error=expect_error,
                timeout_ms=timeout_ms,
                retries=retries,
                retry_delay_ms=retry_delay_ms,
                continue_on_error=continue_on_error,
                save_as=save_as,
                meta={
                    "needle": needle,
                    "explicitSinceSeq": step.get("sinceSeq"),
                    "negative": bool(step.get("negative", False)),
                },
            ))
        elif "sleepMs" in step:
            unknown = set(step.keys()) - (COMMON_STEP_KEYS | {"sleepMs"})
            if unknown:
                raise SpecValidationError(f"{phase}[{idx}] has unknown keys: {sorted(unknown)}")
            compiled.append(CanonicalStep(
                index=idx,
                step_id=step_id,
                kind="sleep",
                timeout_ms=max(0, int(step["sleepMs"])),
                continue_on_error=continue_on_error,
            ))
        elif "macro" in step:
            unknown = set(step.keys()) - (COMMON_STEP_KEYS | {"macro", "params", "arguments"})
            if unknown:
                raise SpecValidationError(f"{phase}[{idx}] has unknown keys: {sorted(unknown)}")
            macro_raw = str(step["macro"]).strip()
            macro_name = MACRO_ALIASES.get(macro_raw)
            if not macro_name:
                raise SpecValidationError(f"{phase}[{idx}] has unknown macro '{macro_raw}'.")
            cfg = step.get("params", step.get("arguments", {}))
            compiled.append(_compile_macro_step(
                macro_name,
                cfg,
                step,
                idx=idx,
                step_id=step_id,
                expect=expect,
                expect_error=expect_error,
                retries=retries,
                retry_delay_ms=retry_delay_ms,
                continue_on_error=continue_on_error,
                save_as=save_as,
            ))
        else:
            matched_alias = next((k for k in MACRO_ALIASES if k in step), None)
            if matched_alias is not None:
                unknown = set(step.keys()) - (COMMON_STEP_KEYS | {matched_alias, "arguments", "sinceSeq"})
                if unknown:
                    raise SpecValidationError(f"{phase}[{idx}] has unknown keys: {sorted(unknown)}")
                compiled.append(_compile_macro_step(
                    MACRO_ALIASES[matched_alias],
                    step[matched_alias],
                    step,
                    idx=idx,
                    step_id=step_id,
                    expect=expect,
                    expect_error=expect_error,
                    retries=retries,
                    retry_delay_ms=retry_delay_ms,
                    continue_on_error=continue_on_error,
                    save_as=save_as,
                ))
            else:
                raise SpecValidationError(
                    f"{phase}[{idx}] has no recognized directive (expected 'tool', 'macro', "
                    "'assertChatContains', 'assertScreen', 'assertSnapshot', 'assertBlock', "
                    "'assertInventory', 'assertEntity', 'assertPacket', 'assertLog', 'assertEvent', "
                    "'assertMetrics', or 'sleepMs')."
                )

    return compiled


def compile_spec(raw: Dict[str, Any]) -> CanonicalSpec:
    """Compile strict Schema v1, Recorded Draft, or Schema v2 JSON spec into Canonical IR."""
    normalized, warnings = normalize_recorded_draft(raw)

    unknown_root = set(normalized.keys()) - ALLOWED_ROOT_KEYS
    if unknown_root:
        raise SpecValidationError(f"Spec root has unknown keys: {sorted(unknown_root)}")

    schema_version = int(normalized.get("schemaVersion", 1))
    if schema_version not in (1, 2):
        raise SpecValidationError(f"Unsupported schemaVersion: {schema_version} (supported: 1, 2).")

    name = str(normalized.get("name") or "unnamed_e2e").strip() or "unnamed_e2e"
    spec_kind = str(normalized.get("specKind", "authored"))
    enabled = bool(normalized.get("enabled", True))
    screenshot_on_failure = bool(normalized.get("screenshotOnFailure", True))
    screenshot_marks_on_failure = bool(normalized.get("screenshotMarksOnFailure", False))
    use_lease = bool(normalized.get("useLease", True))
    lease_ttl_ms = max(3000, min(int(normalized.get("leaseTtlMs", 15000)), 30000))
    use_pid_lock = bool(normalized.get("usePidLock", False))
    tags_raw = normalized.get("tags") or []
    if not isinstance(tags_raw, list):
        raise SpecValidationError("'tags' must be an array of strings.")
    tags = [str(t) for t in tags_raw]
    description = str(normalized.get("description") or "")

    preflight = _compile_preflight(normalized.get("preflight"))
    cleanup_policy = _compile_cleanup_policy(normalized.get("cleanupPolicy"))
    setup = _compile_step_list(normalized.get("setup"), phase="setup", allow_empty=True)
    steps = _compile_step_list(normalized.get("steps"), phase="steps", allow_empty=(not enabled))
    teardown = _compile_step_list(normalized.get("teardown"), phase="teardown", allow_empty=True)

    return CanonicalSpec(
        name=name,
        schema_version=schema_version,
        spec_kind=spec_kind,
        enabled=enabled,
        screenshot_on_failure=screenshot_on_failure,
        screenshot_marks_on_failure=screenshot_marks_on_failure,
        use_lease=use_lease,
        lease_ttl_ms=lease_ttl_ms,
        use_pid_lock=use_pid_lock,
        preflight=preflight,
        cleanup_policy=cleanup_policy,
        setup=setup,
        steps=steps,
        teardown=teardown,
        tags=tags,
        description=description,
        warnings=warnings,
    )


class LocalClientLock:
    """
    Non-blocking OS-level + in-process lock preventing two local runners from targeting
    the same Minecraft MCP endpoint concurrently. OS kernel releases on SIGKILL.
    """

    _proc_guard = threading.Lock()
    _held_paths: Set[str] = set()

    def __init__(self, target_key: str, lock_dir: Optional[Path] = None) -> None:
        digest = hashlib.sha256(target_key.encode("utf-8")).hexdigest()[:16]
        base = lock_dir or (Path.home() / ".mcmcp" / "locks")
        self.lock_path = base / f"mc-{digest}.lock"
        self._fp: Optional[Any] = None
        self._acquired = False

    def acquire(self) -> bool:
        self.lock_path.parent.mkdir(parents=True, exist_ok=True)
        path_key = str(self.lock_path.resolve())
        with self._proc_guard:
            if path_key in self._held_paths:
                return False
            fp = open(self.lock_path, "a+b")
            try:
                fp.seek(0)
                if fp.tell() == 0:
                    fp.write(b" ")
                    fp.flush()
                fp.seek(0)
                if os.name == "nt":
                    import msvcrt
                    msvcrt.locking(fp.fileno(), msvcrt.LK_NBLCK, 1)
                else:
                    import fcntl
                    fcntl.flock(fp.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
                fp.seek(0)
                fp.truncate()
                fp.write(f"pid={os.getpid()} ts={time.time():.3f}\n".encode("utf-8"))
                fp.flush()
                self._fp = fp
                self._acquired = True
                self._held_paths.add(path_key)
                return True
            except OSError:
                fp.close()
                return False

    def release(self) -> None:
        if not self._acquired:
            return
        path_key = str(self.lock_path.resolve())
        with self._proc_guard:
            self._held_paths.discard(path_key)
            fp = self._fp
            self._fp = None
            self._acquired = False
            if fp is not None:
                try:
                    fp.seek(0)
                    if os.name == "nt":
                        import msvcrt
                        msvcrt.locking(fp.fileno(), msvcrt.LK_UNLCK, 1)
                    else:
                        import fcntl
                        fcntl.flock(fp.fileno(), fcntl.LOCK_UN)
                except OSError:
                    pass
                finally:
                    try:
                        fp.close()
                    except OSError:
                        pass