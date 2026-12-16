#!/usr/bin/env python3
"""
Unified Test Runner Core & Canonical IR for Minecraft Universal MCP.

Features:
- Canonical IR compiler supporting both legacy v1.4 recorded/hand-authored JSON specs
  and v2 structured specs with expectations, retries, and ${var.path} interpolation.
- Exclusive TTL test lease acquisition, background heartbeat renewal, and guaranteed cleanup.
- Buffer cursor/epoch tracking (chat/packet/log) with explicit bufferGap fail detection.
- Automatic moveId propagation from move_to into subsequent wait_for(event='move_done').
- Immediate fail-fast abort on KILL_SWITCH_ACTIVE, LEASE_EXPIRED, LEASE_REVOKED, or fatalLeaseLoss.
"""

from __future__ import annotations

import signal
import threading
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

from mcp_client import McpJsonRpcError, McpTransportError, MinecraftMcpClient
from mcp_predicates import (
    VAR_PATTERN,
    evaluate_expectations,
    evaluate_expected_error,
    interpolate_value,
    matches_subset,
    normalize_expectations,
    normalize_snapshot_value,
    resolve_dotted_path,
    validate_expect_error,
)
from mcp_spec_compiler import (
    STATUS_EXIT_CODES,
    CanonicalSpec,
    CanonicalStep,
    CleanupPolicy,
    LocalClientLock,
    PreflightConfig,
    SpecValidationError,
    TestStatus,
    compile_spec,
    normalize_recorded_draft,
)

FATAL_ERROR_CODES = frozenset({
    "KILL_SWITCH_ACTIVE",
    "LEASE_EXPIRED",
    "LEASE_REVOKED",
})

BLOCKED_ERROR_CODES = frozenset({
    "CLIENT_BUSY_TEST_LEASE",
    "LOCAL_LOCK_BUSY",
})


class _OwnershipTracker:
    """Tracks only resources mutated by THIS runner so cleanup never disturbs user state."""

    def __init__(self) -> None:
        self.baseline_screen: Optional[str] = None
        self.baseline_held_keys: Set[str] = set()
        self.owned_keys: Set[str] = set()
        self.owned_move_ids: Set[int] = set()
        self.owned_overlays: Set[str] = set()
        self.owned_scripts: Set[str] = set()
        self.mutated_gui: bool = False

    def record_tool_effect(self, tool: str, args: Dict[str, Any], out: Dict[str, Any]) -> None:
        if tool == "move_to":
            if args.get("cancel"):
                mid = args.get("moveId")
                if mid is not None:
                    self.owned_move_ids.discard(int(mid))
                else:
                    self.owned_move_ids.clear()
            elif out.get("ok") and "moveId" in out:
                try:
                    self.owned_move_ids.add(int(out["moveId"]))
                except (TypeError, ValueError):
                    pass
        elif tool == "wait_for" and args.get("event") == "move_done":
            mid = out.get("moveId", args.get("moveId"))
            is_terminal = bool(out.get("terminal")) or (
                bool(out.get("matched")) and not bool(out.get("waitTimedOut"))
            )
            if mid is not None and is_terminal:
                try:
                    self.owned_move_ids.discard(int(mid))
                except (TypeError, ValueError):
                    pass
        elif tool == "control_key":
            act = str(args.get("action", "")).lower()
            key = args.get("key")
            if act == "hold" and key:
                k = str(key)
                if k not in self.baseline_held_keys:
                    self.owned_keys.add(k)
            elif act == "release" and key:
                self.owned_keys.discard(str(key))
            elif act == "release_all":
                self.owned_keys.clear()
        elif tool == "interact_gui":
            self.mutated_gui = True
        elif tool == "screen_ui":
            act = str(args.get("action", "inspect")).lower()
            if act != "inspect":
                self.mutated_gui = True
        elif tool == "set_overlay":
            if out.get("ok"):
                ov_id = out.get("id", args.get("id"))
                if ov_id:
                    self.owned_overlays.add(str(ov_id))
        elif tool == "clear_overlay":
            ov_id = args.get("id")
            if ov_id:
                self.owned_overlays.discard(str(ov_id))
            elif out.get("ok"):
                self.owned_overlays.clear()
        elif tool == "run_script":
            if out.get("ok") and (args.get("persistent") or out.get("persistent") or out.get("running")):
                sid = out.get("id") or out.get("scriptId") or out.get("name") or args.get("name")
                if sid:
                    self.owned_scripts.add(str(sid))
        elif tool == "manage_scripts":
            act = str(args.get("action", "")).lower()
            if act in ("stop", "remove", "delete"):
                sid = args.get("id") or args.get("name")
                if sid:
                    self.owned_scripts.discard(str(sid))
            elif act in ("stop_all", "clear"):
                self.owned_scripts.clear()


class _LeaseHeartbeat:
    def __init__(self, client: MinecraftMcpClient, interval_sec: float) -> None:
        self._client = client
        self._interval_sec = max(0.05, interval_sec)
        self._stop = threading.Event()
        self._lock = threading.Lock()
        self._thread: Optional[threading.Thread] = None
        self.renew_count = 0
        self.fatal_error: Optional[str] = None
        self.fatal_code: Optional[str] = None

    def start(self) -> None:
        self._thread = threading.Thread(target=self._run, name="mcmcp-lease-heartbeat", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._thread and self._thread.is_alive():
            self._thread.join(timeout=2.0)

    def _run(self) -> None:
        while not self._stop.wait(self._interval_sec):
            try:
                res = self._client.renew_lease()
                if res.get("ok"):
                    with self._lock:
                        self.renew_count += 1
                else:
                    code = str(res.get("errorCode") or "LEASE_RENEW_FAILED")
                    with self._lock:
                        self.fatal_code = code
                        self.fatal_error = str(res.get("error") or f"Lease renewal failed ({code})")
                    self._stop.set()
                    return
            except Exception as exc:
                with self._lock:
                    self.fatal_code = "LEASE_HEARTBEAT_IO_ERROR"
                    self.fatal_error = str(exc)
                self._stop.set()
                return


class TestRunnerEngine:
    __test__ = False

    def __init__(
        self,
        client: MinecraftMcpClient,
        *,
        use_lease: Optional[bool] = None,
        lease_ttl_ms: Optional[int] = None,
        heartbeat_interval_sec: Optional[float] = None,
        use_pid_lock: Optional[bool] = None,
        lock_dir: Optional[Path] = None,
        install_signal_handlers: bool = False,
        cancel_event: Optional[threading.Event] = None,
    ) -> None:
        self.client = client
        self._use_lease_override = use_lease
        self._lease_ttl_override = lease_ttl_ms
        self._heartbeat_interval_override = heartbeat_interval_sec
        self._use_pid_lock_override = use_pid_lock
        self._lock_dir = lock_dir
        self._install_signal_handlers = install_signal_handlers
        self._external_cancel = cancel_event

    def run_spec(self, raw_spec: Dict[str, Any]) -> Dict[str, Any]:
        spec = compile_spec(raw_spec)
        started = time.time()

        if not spec.enabled:
            return self._build_report(
                spec=spec,
                status=TestStatus.SKIP,
                aborted_reason="SPEC_DISABLED",
                error=None,
                preflight_meta={"enabled": False, "ok": True},
                lease_meta={"enabled": False, "acquired": False},
                cursors={},
                cleanup_meta={"performed": False, "actions": [], "teardownResults": [], "dirtyState": False},
                setup_results=[],
                results=[],
                started=started,
            )

        use_lease = spec.use_lease if self._use_lease_override is None else self._use_lease_override
        lease_ttl_ms = spec.lease_ttl_ms if self._lease_ttl_override is None else self._lease_ttl_override
        use_pid_lock = spec.use_pid_lock if self._use_pid_lock_override is None else self._use_pid_lock_override

        local_lock: Optional[LocalClientLock] = None
        if use_pid_lock:
            local_lock = LocalClientLock(self.client.url, lock_dir=self._lock_dir)
            if not local_lock.acquire():
                return self._build_report(
                    spec=spec,
                    status=TestStatus.BLOCKED,
                    aborted_reason="LOCAL_LOCK_BUSY",
                    error=f"Another local runner holds lock {local_lock.lock_path} for {self.client.url}.",
                    preflight_meta={"enabled": spec.preflight.enabled, "ok": False},
                    lease_meta={"enabled": use_lease, "acquired": False},
                    cursors={},
                    cleanup_meta={"performed": False, "actions": [], "teardownResults": [], "dirtyState": False},
                    setup_results=[],
                    results=[],
                    started=started,
                )

        cancel_event = self._external_cancel or threading.Event()
        prev_sigint = None
        prev_sigterm = None
        installed_signals = False
        if self._install_signal_handlers and threading.current_thread() is threading.main_thread():
            def _on_signal(_signum: int, _frame: Any) -> None:
                cancel_event.set()
            try:
                prev_sigint = signal.getsignal(signal.SIGINT)
                signal.signal(signal.SIGINT, _on_signal)
                if hasattr(signal, "SIGTERM"):
                    prev_sigterm = signal.getsignal(signal.SIGTERM)
                    signal.signal(signal.SIGTERM, _on_signal)
                installed_signals = True
            except (ValueError, OSError):
                installed_signals = False

        setup_results: List[Dict[str, Any]] = []
        results: List[Dict[str, Any]] = []
        context_vars: Dict[str, Any] = {}
        cursors: Dict[str, Any] = {
            "chatSeq": 0,
            "chatEpoch": None,
            "packetId": None,
            "packetEpoch": None,
            "logId": None,
            "logEpoch": None,
            "eventId": None,
            "eventEpoch": None,
            "lastMoveId": None,
        }
        lease_meta: Dict[str, Any] = {"enabled": use_lease, "acquired": False}
        preflight_meta: Dict[str, Any] = {"enabled": spec.preflight.enabled, "ok": True, "failures": []}
        cleanup_meta: Dict[str, Any] = {"performed": False, "actions": [], "teardownResults": [], "dirtyState": False}
        tracker = _OwnershipTracker()
        heartbeat: Optional[_LeaseHeartbeat] = None
        aborted_reason: Optional[str] = None
        top_error: Optional[str] = None
        status = TestStatus.PASS
        lease_lost = False
        warnings = list(spec.warnings)

        try:
            if not self.client.session_id:
                try:
                    self.client.initialize("mcmcp-e2e-runner")
                except Exception as exc:
                    return self._build_report(
                        spec=spec,
                        status=TestStatus.ERROR,
                        aborted_reason="INITIALIZE_FAILED",
                        error=str(exc),
                        preflight_meta=preflight_meta,
                        lease_meta=lease_meta,
                        cursors=cursors,
                        cleanup_meta=cleanup_meta,
                        setup_results=[],
                        results=[],
                        started=started,
                        warnings=warnings,
                    )

            if spec.preflight.enabled:
                pf_status, pf_reason, pf_err = self._run_preflight(spec.preflight, preflight_meta)
                if pf_status != TestStatus.PASS:
                    return self._build_report(
                        spec=spec,
                        status=pf_status,
                        aborted_reason=pf_reason,
                        error=pf_err,
                        preflight_meta=preflight_meta,
                        lease_meta=lease_meta,
                        cursors=cursors,
                        cleanup_meta=cleanup_meta,
                        setup_results=[],
                        results=[],
                        started=started,
                        warnings=warnings,
                    )

            if use_lease:
                try:
                    acq = self.client.acquire_lease(ttl_ms=lease_ttl_ms)
                except Exception as exc:
                    return self._build_report(
                        spec=spec,
                        status=TestStatus.ERROR,
                        aborted_reason="LEASE_ACQUIRE_TRANSPORT_ERROR",
                        error=str(exc),
                        preflight_meta=preflight_meta,
                        lease_meta={"enabled": True, "acquired": False, "error": str(exc)},
                        cursors=cursors,
                        cleanup_meta=cleanup_meta,
                        setup_results=[],
                        results=[],
                        started=started,
                        warnings=warnings,
                    )

                if not acq.get("ok"):
                    err_code = str(acq.get("errorCode") or "LEASE_ACQUIRE_FAILED")
                    acq_status = (
                        TestStatus.BLOCKED
                        if err_code in BLOCKED_ERROR_CODES or err_code == "KILL_SWITCH_ACTIVE"
                        else TestStatus.ERROR
                    )
                    return self._build_report(
                        spec=spec,
                        status=acq_status,
                        aborted_reason=err_code,
                        error=str(acq.get("error", "Failed to acquire exclusive test lease.")),
                        preflight_meta=preflight_meta,
                        lease_meta={
                            "enabled": True,
                            "acquired": False,
                            "errorCode": acq.get("errorCode"),
                            "response": acq,
                        },
                        cursors=cursors,
                        cleanup_meta=cleanup_meta,
                        setup_results=[],
                        results=[],
                        started=started,
                        warnings=warnings,
                    )

                lease_meta.update({
                    "acquired": True,
                    "leaseId": self.client.lease_id,
                    "leaseEpoch": self.client.lease_epoch,
                    "ttlMs": self.client.lease_ttl_ms,
                })
                hb_interval = (
                    self._heartbeat_interval_override
                    if self._heartbeat_interval_override is not None
                    else max(0.5, (self.client.lease_ttl_ms / 1000.0) / 3.0)
                )
                heartbeat = _LeaseHeartbeat(self.client, hb_interval)
                heartbeat.start()

            self._seed_initial_cursors_and_baseline(cursors, tracker)

            phases = [("setup", spec.setup, setup_results), ("steps", spec.steps, results)]
            stop_all = False
            for phase_name, phase_steps, phase_out in phases:
                if stop_all:
                    break
                for step in phase_steps:
                    if cancel_event.is_set():
                        status = TestStatus.CANCELLED
                        aborted_reason = "SIGNAL_CANCELLED"
                        top_error = "Test cancelled via signal/cancel_event."
                        stop_all = True
                        break

                    if heartbeat and heartbeat.fatal_code:
                        lease_lost = True
                        status = (
                            TestStatus.CANCELLED
                            if heartbeat.fatal_code == "KILL_SWITCH_ACTIVE"
                            else TestStatus.ERROR
                        )
                        aborted_reason = heartbeat.fatal_code
                        top_error = heartbeat.fatal_error
                        phase_out.append({
                            "index": step.index,
                            "id": step.step_id,
                            "phase": phase_name,
                            "ok": False,
                            "status": status,
                            "errorCode": heartbeat.fatal_code,
                            "error": heartbeat.fatal_error,
                            "fatal": True,
                        })
                        stop_all = True
                        break

                    step_res, is_fatal, step_status = self._execute_step_with_retries(
                        step, context_vars, cursors, tracker, cancel_event
                    )
                    step_res["phase"] = phase_name
                    step_res["status"] = step_status
                    phase_out.append(step_res)

                    if step_res.get("bufferGapWarning"):
                        warnings.append(step_res["bufferGapWarning"])

                    if step_res.get("ok"):
                        if step.save_as and isinstance(step_res.get("output"), dict):
                            context_vars[step.save_as] = step_res["output"]
                        continue

                    if is_fatal:
                        lease_lost = True
                        status = (
                            TestStatus.CANCELLED
                            if step_res.get("errorCode") == "KILL_SWITCH_ACTIVE"
                            else TestStatus.ERROR
                        )
                        aborted_reason = str(step_res.get("errorCode") or "FATAL_LEASE_OR_SAFETY_ABORT")
                        top_error = step_res.get("error")
                        stop_all = True
                        break

                    if not step.continue_on_error:
                        status = step_status
                        aborted_reason = step_res.get("errorCode") or (
                            "SETUP_FAILED" if phase_name == "setup" else None
                        )
                        top_error = step_res.get("error")
                        self._capture_failure_artifacts(spec, step_res, cursors)
                        stop_all = True
                        break
                    status = _merge_status(status, step_status)

        finally:
            if heartbeat:
                heartbeat.stop()
                lease_meta["renewCount"] = heartbeat.renew_count
                if heartbeat.fatal_code:
                    lease_meta["heartbeatErrorCode"] = heartbeat.fatal_code
                    lease_lost = True

            self._run_cleanup(
                spec=spec,
                tracker=tracker,
                context_vars=context_vars,
                cursors=cursors,
                lease_lost=lease_lost,
                cleanup_meta=cleanup_meta,
            )

            if use_lease and self.client.lease_token:
                try:
                    rel = self.client.release_lease()
                    lease_meta["released"] = bool(rel.get("ok"))
                except Exception as exc:
                    lease_meta["released"] = False
                    lease_meta["releaseError"] = str(exc)

            if installed_signals:
                try:
                    if prev_sigint is not None:
                        signal.signal(signal.SIGINT, prev_sigint)
                    if prev_sigterm is not None and hasattr(signal, "SIGTERM"):
                        signal.signal(signal.SIGTERM, prev_sigterm)
                except (ValueError, OSError):
                    pass

            if local_lock is not None:
                local_lock.release()

        return self._build_report(
            spec=spec,
            status=status,
            aborted_reason=aborted_reason,
            error=top_error,
            preflight_meta=preflight_meta,
            lease_meta=lease_meta,
            cursors=cursors,
            cleanup_meta=cleanup_meta,
            setup_results=setup_results,
            results=results,
            started=started,
            warnings=warnings,
        )

    def _build_report(
        self,
        *,
        spec: CanonicalSpec,
        status: str,
        aborted_reason: Optional[str],
        error: Optional[str],
        preflight_meta: Dict[str, Any],
        lease_meta: Dict[str, Any],
        cursors: Dict[str, Any],
        cleanup_meta: Dict[str, Any],
        setup_results: List[Dict[str, Any]],
        results: List[Dict[str, Any]],
        started: float,
        warnings: Optional[List[str]] = None,
    ) -> Dict[str, Any]:
        return {
            "schemaVersion": 2,
            "name": spec.name,
            "specKind": spec.spec_kind,
            "tags": spec.tags,
            "status": status,
            "exitCode": STATUS_EXIT_CODES.get(status, 2),
            "passed": status == TestStatus.PASS,
            "abortedReason": aborted_reason,
            "error": error,
            "warnings": warnings if warnings is not None else spec.warnings,
            "preflight": preflight_meta,
            "lease": lease_meta,
            "bufferCursors": cursors,
            "cleanup": cleanup_meta,
            "executedSetupSteps": len(setup_results),
            "totalSetupSteps": len(spec.setup),
            "executedSteps": len(results),
            "totalSteps": len(spec.steps),
            "elapsedSec": round(time.time() - started, 3),
            "setupResults": setup_results,
            "results": results,
        }

    def _run_preflight(
        self,
        pf: PreflightConfig,
        meta: Dict[str, Any],
    ) -> Tuple[str, Optional[str], Optional[str]]:
        failures: List[str] = []
        try:
            status_out, _ = self.client.call_tool("get_status", {})
        except Exception as exc:
            meta["ok"] = False
            meta["failures"] = [f"get_status failed: {exc}"]
            return TestStatus.ERROR, "PREFLIGHT_TRANSPORT_ERROR", str(exc)

        cfg_obj = status_out.get("config") if isinstance(status_out.get("config"), dict) else {}
        act_obj = status_out.get("actionState") if isinstance(status_out.get("actionState"), dict) else {}
        if pf.check_kill_switch and status_out.get("killSwitch") is True:
            failures.append("killSwitch is active (press F9 or resume before running tests).")
        if pf.require_input_simulation is not None:
            actual = status_out.get("allowInputSimulation")
            if actual is None:
                actual = cfg_obj.get("allowInputSimulation", act_obj.get("allowInputSimulation"))
            if actual is not None and bool(actual) != pf.require_input_simulation:
                failures.append(f"allowInputSimulation={actual}, required {pf.require_input_simulation}")
        if pf.require_ui_control is not None:
            actual = status_out.get("allowUiControl")
            if actual is None:
                actual = cfg_obj.get("allowUiControl")
            if actual is not None and bool(actual) != pf.require_ui_control:
                failures.append(f"allowUiControl={actual}, required {pf.require_ui_control}")
        if pf.require_scripts is not None:
            actual = status_out.get("allowScripts")
            if actual is None:
                actual = cfg_obj.get("allowScripts")
            if actual is not None and bool(actual) != pf.require_scripts:
                failures.append(f"allowScripts={actual}, required {pf.require_scripts}")
        if pf.require_no_persistent_scripts:
            active = status_out.get("activeScripts", 0)
            if isinstance(active, int) and active > 0:
                failures.append(f"activeScripts={active}, required 0 for isolated test.")
        if pf.status_expect:
            ok, exp_fails = evaluate_expectations(status_out, pf.status_expect)
            if not ok:
                failures.extend(exp_fails)

        needs_snapshot = bool(
            pf.require_in_world or pf.require_dimension or pf.require_mode or pf.snapshot_expect
        )
        if needs_snapshot:
            try:
                snap_out, _ = self.client.call_tool("get_snapshot", {"includeHud": True})
            except Exception as exc:
                meta["ok"] = False
                meta["failures"] = failures + [f"get_snapshot failed: {exc}"]
                return TestStatus.ERROR, "PREFLIGHT_TRANSPORT_ERROR", str(exc)

            if pf.require_in_world:
                in_world = bool(snap_out.get("player")) or bool(snap_out.get("world"))
                if not snap_out.get("ok", True) or not in_world:
                    failures.append("Client is not currently in a loaded world.")
            if pf.require_dimension:
                dim = _extract_dimension(snap_out)
                if dim != pf.require_dimension:
                    failures.append(f"dimension={dim!r}, required {pf.require_dimension!r}")
            if pf.require_mode:
                actual_mode = _extract_world_mode(snap_out)
                if actual_mode is not None and actual_mode != pf.require_mode:
                    msg = f"worldMode={actual_mode!r}, required {pf.require_mode!r}"
                    if pf.skip_on_mode_mismatch and not failures:
                        meta["ok"] = False
                        meta["failures"] = [msg]
                        return TestStatus.SKIP, "MODE_MISMATCH_SKIP", msg
                    failures.append(msg)
            if pf.snapshot_expect:
                ok, exp_fails = evaluate_expectations(snap_out, pf.snapshot_expect)
                if not ok:
                    failures.extend(exp_fails)

        meta["failures"] = failures
        meta["ok"] = len(failures) == 0
        if failures:
            return TestStatus.BLOCKED, "PREFLIGHT_FAILED", "; ".join(failures)
        return TestStatus.PASS, None, None

    def _seed_initial_cursors_and_baseline(
        self,
        cursors: Dict[str, Any],
        tracker: _OwnershipTracker,
    ) -> None:
        batch_ok = False
        try:
            batch_res, _ = self.client.call_tool(
                "batch_call",
                {
                    "calls": [
                        {"name": "get_snapshot", "arguments": {"includeHud": True}},
                        {"name": "get_hud_context", "arguments": {}},
                        {"name": "query_packets", "arguments": {"action": "query", "limit": 1}},
                        {"name": "query_logs", "arguments": {"source": "live", "limit": 1}},
                        {"name": "query_events", "arguments": {"limit": 1}},
                        {"name": "screen_ui", "arguments": {"action": "inspect"}},
                        {"name": "get_status", "arguments": {}},
                    ],
                    "stopOnError": False,
                },
            )
            if isinstance(batch_res, dict) and isinstance(batch_res.get("results"), list):
                batch_ok = True
                by_name: Dict[str, Dict[str, Any]] = {}
                for item in batch_res["results"]:
                    if isinstance(item, dict) and item.get("ok") and isinstance(item.get("data"), dict):
                        by_name[str(item.get("name", ""))] = item["data"]
                self._apply_cursor_seed(cursors, tracker, by_name)
        except Exception:
            batch_ok = False

        if not batch_ok:
            by_name = {}
            try:
                snap, _ = self.client.call_tool("get_snapshot", {"includeHud": True})
                if isinstance(snap, dict) and snap.get("ok", True):
                    by_name["get_snapshot"] = snap
            except Exception:
                pass
            self._apply_cursor_seed(cursors, tracker, by_name)

    def _apply_cursor_seed(
        self,
        cursors: Dict[str, Any],
        tracker: _OwnershipTracker,
        by_name: Dict[str, Dict[str, Any]],
    ) -> None:
        hud_seeded_seq = False
        hud_seeded_epoch = False
        hud_ctx = by_name.get("get_hud_context")
        if isinstance(hud_ctx, dict):
            if isinstance(hud_ctx.get("latestChatSeq"), int):
                cursors["chatSeq"] = hud_ctx["latestChatSeq"]
                hud_seeded_seq = True
            if "bufferEpoch" in hud_ctx:
                cursors["chatEpoch"] = hud_ctx["bufferEpoch"]
                hud_seeded_epoch = True
            elif "chatBufferEpoch" in hud_ctx:
                cursors["chatEpoch"] = hud_ctx["chatBufferEpoch"]
                hud_seeded_epoch = True

        snap = by_name.get("get_snapshot")
        if isinstance(snap, dict):
            hud = snap.get("hud") if isinstance(snap.get("hud"), dict) else {}
            if not hud_seeded_seq and isinstance(hud.get("latestChatSeq"), int):
                cursors["chatSeq"] = hud["latestChatSeq"]
            if not hud_seeded_epoch:
                if "chatBufferEpoch" in hud:
                    cursors["chatEpoch"] = hud["chatBufferEpoch"]
                elif "bufferEpoch" in hud:
                    cursors["chatEpoch"] = hud["bufferEpoch"]

        pkt = by_name.get("query_packets")
        if isinstance(pkt, dict):
            if isinstance(pkt.get("latestId"), int):
                cursors["packetId"] = pkt["latestId"]
            if "bufferEpoch" in pkt:
                cursors["packetEpoch"] = pkt["bufferEpoch"]

        log = by_name.get("query_logs")
        if isinstance(log, dict):
            if isinstance(log.get("latestId"), int):
                cursors["logId"] = log["latestId"]
            if "bufferEpoch" in log:
                cursors["logEpoch"] = log["bufferEpoch"]

        ev = by_name.get("query_events")
        if isinstance(ev, dict):
            if isinstance(ev.get("latestId"), int):
                cursors["eventId"] = ev["latestId"]
            if "bufferEpoch" in ev:
                cursors["eventEpoch"] = ev["bufferEpoch"]

        scr = by_name.get("screen_ui")
        if isinstance(scr, dict) and ("simpleName" in scr or "open" in scr or "hasScreen" in scr):
            tracker.baseline_screen = str(scr.get("simpleName") or "none")

        st = by_name.get("get_status")
        if isinstance(st, dict):
            held = st.get("heldKeys")
            if held is None and isinstance(st.get("actionState"), dict):
                held = st["actionState"].get("heldKeys")
            if isinstance(held, list):
                tracker.baseline_held_keys = {str(k) for k in held}
            elif isinstance(held, dict):
                tracker.baseline_held_keys = {str(k) for k, v in held.items() if v}

    def _execute_step_with_retries(
        self,
        step: CanonicalStep,
        context_vars: Dict[str, Any],
        cursors: Dict[str, Any],
        tracker: _OwnershipTracker,
        cancel_event: threading.Event,
    ) -> Tuple[Dict[str, Any], bool, str]:
        attempts = 0
        last_res: Dict[str, Any] = {}
        last_status = TestStatus.PASS
        while True:
            if cancel_event.is_set():
                return (
                    {
                        "index": step.index,
                        "id": step.step_id,
                        "kind": step.kind,
                        "ok": False,
                        "errorCode": "SIGNAL_CANCELLED",
                        "error": "Cancelled before step attempt.",
                    },
                    False,
                    TestStatus.CANCELLED,
                )
            attempts += 1
            step_res, is_fatal, step_status = self._execute_single_attempt(
                step, context_vars, cursors, tracker
            )
            step_res["attempts"] = attempts
            last_res = step_res
            last_status = step_status
            if step_res.get("ok") or is_fatal or step_status == TestStatus.CANCELLED or attempts > step.retries:
                return last_res, is_fatal, last_status
            if step.retry_delay_ms > 0:
                if cancel_event.wait(step.retry_delay_ms / 1000.0):
                    return last_res, False, TestStatus.CANCELLED

    def _execute_single_attempt(
        self,
        step: CanonicalStep,
        context_vars: Dict[str, Any],
        cursors: Dict[str, Any],
        tracker: _OwnershipTracker,
    ) -> Tuple[Dict[str, Any], bool, str]:
        t0 = time.perf_counter()
        step_res: Dict[str, Any] = {
            "index": step.index,
            "id": step.step_id,
            "kind": step.kind,
            "ok": True,
        }

        if step.kind == "sleep":
            time.sleep(step.timeout_ms / 1000.0)
            step_res["elapsedMs"] = round((time.perf_counter() - t0) * 1000.0, 2)
            return step_res, False, TestStatus.PASS

        args = interpolate_value(step.arguments, context_vars)
        expect_rules = interpolate_value(step.expect, context_vars)
        expect_err = interpolate_value(step.expect_error, context_vars) if step.expect_error else None
        self._inject_watermarks(step, args, cursors)

        try:
            assert step.tool is not None
            out, rpc_ms = self.client.call_tool(step.tool, args)
            step_res["tool"] = step.tool
            step_res["arguments"] = args
            step_res["rpcMs"] = round(rpc_ms, 2)
            step_res["output"] = out
        except McpJsonRpcError as exc:
            step_res.update({
                "tool": step.tool,
                "arguments": args,
                "errorLayer": "jsonrpc",
                "jsonRpcCode": exc.code,
                "error": str(exc),
                "elapsedMs": round((time.perf_counter() - t0) * 1000.0, 2),
            })
            if expect_err is not None:
                matched, fails = evaluate_expected_error(
                    expect_err,
                    actual_layer="jsonrpc",
                    json_rpc_code=exc.code,
                    message=exc.rpc_message,
                    payload=(exc.data if isinstance(exc.data, dict) else {}),
                )
                step_res["ok"] = matched
                if not matched:
                    step_res["expectErrorFailures"] = fails
                    step_res["errorCode"] = "UNEXPECTED_JSONRPC_ERROR"
                    return step_res, False, TestStatus.ERROR
                return step_res, False, TestStatus.PASS
            step_res["ok"] = False
            step_res["errorCode"] = "JSONRPC_ERROR"
            return step_res, False, TestStatus.ERROR
        except McpTransportError as exc:
            step_res.update({
                "tool": step.tool,
                "arguments": args,
                "errorLayer": "transport",
                "error": str(exc),
                "elapsedMs": round((time.perf_counter() - t0) * 1000.0, 2),
            })
            if expect_err is not None:
                matched, fails = evaluate_expected_error(
                    expect_err, actual_layer="transport", message=str(exc)
                )
                step_res["ok"] = matched
                if not matched:
                    step_res["expectErrorFailures"] = fails
                    step_res["errorCode"] = "TRANSPORT_ERROR"
                    return step_res, False, TestStatus.ERROR
                return step_res, False, TestStatus.PASS
            step_res["ok"] = False
            step_res["errorCode"] = "TRANSPORT_ERROR"
            return step_res, False, TestStatus.ERROR
        except Exception as exc:
            step_res.update({
                "tool": step.tool,
                "arguments": args,
                "ok": False,
                "errorLayer": "transport",
                "errorCode": "RUNNER_EXCEPTION",
                "error": str(exc),
                "elapsedMs": round((time.perf_counter() - t0) * 1000.0, 2),
            })
            return step_res, False, TestStatus.ERROR

        is_fatal = _is_fatal_output(out)
        if is_fatal:
            err_code = str(out.get("errorCode") or "FATAL_SAFETY_ABORT")
            if expect_err is not None and expect_err.get("errorCode") == err_code:
                matched, fails = evaluate_expected_error(
                    expect_err,
                    actual_layer="mcp_tool",
                    error_code=err_code,
                    message=str(out.get("error", "")),
                    payload=out,
                )
                step_res["elapsedMs"] = round((time.perf_counter() - t0) * 1000.0, 2)
                if matched:
                    step_res["ok"] = True
                    return step_res, False, TestStatus.PASS
                step_res["expectErrorFailures"] = fails
            step_res["ok"] = False
            step_res["errorCode"] = err_code
            step_res["error"] = out.get("error", "Fatal safety/lease abort")
            step_res["fatal"] = True
            step_res["elapsedMs"] = round((time.perf_counter() - t0) * 1000.0, 2)
            st = TestStatus.CANCELLED if err_code == "KILL_SWITCH_ACTIVE" else TestStatus.ERROR
            return step_res, True, st

        tracker.record_tool_effect(step.tool, args, out)
        self._update_cursors_from_output(step, args, out, cursors)

        tool_errored = (not bool(out.get("ok", True))) or bool(out.get("_isError", False))
        if expect_err is not None:
            step_res["elapsedMs"] = round((time.perf_counter() - t0) * 1000.0, 2)
            if not tool_errored:
                step_res["ok"] = False
                step_res["errorCode"] = "EXPECTED_ERROR_NOT_RAISED"
                step_res["error"] = (
                    f"Expected error ({expect_err.get('errorCode') or expect_err.get('layer')}), "
                    "but tool succeeded."
                )
                return step_res, False, TestStatus.FAIL
            matched, fails = evaluate_expected_error(
                expect_err,
                actual_layer="mcp_tool",
                error_code=out.get("errorCode"),
                message=str(out.get("error", "")),
                payload=out,
            )
            step_res["ok"] = matched
            if not matched:
                step_res["expectErrorFailures"] = fails
                step_res["errorCode"] = "EXPECT_ERROR_MISMATCH"
                step_res["error"] = "; ".join(fails)
                return step_res, False, TestStatus.FAIL
            return step_res, False, TestStatus.PASS

        step_status = self._evaluate_step_outcome(step, args, out, step_res)

        if step_res["ok"] and expect_rules:
            exp_ok, exp_failures = evaluate_expectations(out, expect_rules)
            if not exp_ok:
                step_res["ok"] = False
                step_res["expectationFailures"] = exp_failures
                step_res["errorCode"] = step_res.get("errorCode") or "EXPECTATION_FAILED"
                step_res["error"] = "; ".join(exp_failures)
                step_status = TestStatus.FAIL

        step_res["elapsedMs"] = round((time.perf_counter() - t0) * 1000.0, 2)
        return step_res, False, step_status

    def _inject_watermarks(
        self,
        step: CanonicalStep,
        args: Dict[str, Any],
        cursors: Dict[str, Any],
    ) -> None:
        if step.kind == "assert_chat":
            explicit_seq = step.meta.get("explicitSinceSeq")
            args.setdefault("sinceSeq", explicit_seq if explicit_seq is not None else cursors.get("chatSeq", 0))
            if cursors.get("chatEpoch") is not None and "expectedEpoch" not in args:
                args["expectedEpoch"] = cursors["chatEpoch"]
        elif step.kind == "assert_packet":
            explicit_id = step.meta.get("explicitSinceId")
            if explicit_id is not None:
                args.setdefault("sinceId", explicit_id)
            elif cursors.get("packetId") is not None and "sinceId" not in args:
                args["sinceId"] = cursors["packetId"]
            if cursors.get("packetEpoch") is not None and "expectedEpoch" not in args:
                args["expectedEpoch"] = cursors["packetEpoch"]
        elif step.kind == "assert_log":
            explicit_id = step.meta.get("explicitSinceId")
            if explicit_id is not None:
                args.setdefault("sinceId", explicit_id)
            elif cursors.get("logId") is not None and "sinceId" not in args:
                args["sinceId"] = cursors["logId"]
            if cursors.get("logEpoch") is not None and "expectedEpoch" not in args:
                args["expectedEpoch"] = cursors["logEpoch"]
        elif step.kind == "assert_event":
            explicit_id = step.meta.get("explicitSinceId")
            if explicit_id is not None:
                args.setdefault("sinceId", explicit_id)
            elif cursors.get("eventId") is not None and "sinceId" not in args:
                args["sinceId"] = cursors["eventId"]
            if cursors.get("eventEpoch") is not None and "expectedEpoch" not in args:
                args["expectedEpoch"] = cursors["eventEpoch"]
        elif step.kind == "tool" and step.tool == "wait_for":
            ev = args.get("event")
            if ev == "move_done" and "moveId" not in args and cursors.get("lastMoveId") is not None:
                args["moveId"] = cursors["lastMoveId"]
            elif ev == "chat_match" and "sinceSeq" not in args:
                args["sinceSeq"] = cursors.get("chatSeq", 0)
                if cursors.get("chatEpoch") is not None and "expectedEpoch" not in args:
                    args["expectedEpoch"] = cursors["chatEpoch"]
            elif ev == "packet_seen" and "sinceId" not in args and cursors.get("packetId") is not None:
                args["sinceId"] = cursors["packetId"]
                if cursors.get("packetEpoch") is not None and "expectedEpoch" not in args:
                    args["expectedEpoch"] = cursors["packetEpoch"]

    def _update_cursors_from_output(
        self,
        step: CanonicalStep,
        args: Dict[str, Any],
        out: Dict[str, Any],
        cursors: Dict[str, Any],
    ) -> None:
        if step.tool == "move_to" and out.get("ok") and "moveId" in out:
            cursors["lastMoveId"] = out["moveId"]
        elif step.tool == "wait_for":
            ev = args.get("event")
            if ev == "chat_match":
                if isinstance(out.get("data"), dict) and isinstance(out["data"].get("seq"), int):
                    cursors["chatSeq"] = max(int(cursors.get("chatSeq") or 0), int(out["data"]["seq"]))
                if "bufferEpoch" in out:
                    cursors["chatEpoch"] = out["bufferEpoch"]
            elif ev == "packet_seen":
                if isinstance(out.get("data"), dict) and isinstance(out["data"].get("id"), int):
                    cursors["packetId"] = max(int(cursors.get("packetId") or 0), int(out["data"]["id"]))
                if "bufferEpoch" in out:
                    cursors["packetEpoch"] = out["bufferEpoch"]
        elif step.tool == "query_packets" and isinstance(out.get("latestId"), int):
            cursors["packetId"] = max(int(cursors.get("packetId") or 0), out["latestId"])
            if "bufferEpoch" in out:
                cursors["packetEpoch"] = out["bufferEpoch"]
        elif step.tool == "query_logs" and isinstance(out.get("latestId"), int):
            cursors["logId"] = max(int(cursors.get("logId") or 0), out["latestId"])
            if "bufferEpoch" in out:
                cursors["logEpoch"] = out["bufferEpoch"]
        elif step.tool == "query_events" and isinstance(out.get("latestId"), int):
            cursors["eventId"] = max(int(cursors.get("eventId") or 0), out["latestId"])
            if "bufferEpoch" in out:
                cursors["eventEpoch"] = out["bufferEpoch"]

    def _evaluate_step_outcome(
        self,
        step: CanonicalStep,
        args: Dict[str, Any],
        out: Dict[str, Any],
        step_res: Dict[str, Any],
    ) -> str:
        tool_ok = bool(out.get("ok", True)) and not bool(out.get("_isError", False))
        has_gap = bool(out.get("bufferGap") or out.get("gapDetected"))
        gap_reason = str(out.get("gapReason", "EVICTED"))

        if not tool_ok:
            step_res["ok"] = False
            err_code = str(out.get("errorCode") or "MCP_TOOL_ERROR")
            step_res["errorCode"] = err_code
            step_res["error"] = str(out.get("error") or f"Tool '{step.tool}' returned error.")
            if err_code in ("PATH_NOT_FOUND", "GOAL_BLOCKED", "MOVE_TIMEOUT"):
                return TestStatus.FAIL
            if err_code in BLOCKED_ERROR_CODES:
                return TestStatus.BLOCKED
            return TestStatus.ERROR

        if step.kind == "assert_chat":
            needle = str(step.meta.get("needle", ""))
            negative = bool(step.meta.get("negative", False))
            matched = bool(out.get("matched")) and not bool(out.get("timedOut"))
            step_res["assertion"] = (
                f"chat does NOT contain '{needle}'" if negative else f"chat contains '{needle}'"
            )
            return self._apply_buffer_gap_matrix(
                matched=matched,
                negative=negative,
                has_gap=has_gap,
                gap_reason=gap_reason,
                step_res=step_res,
                fail_msg=(
                    f"Forbidden chat message matched '{needle}'."
                    if negative
                    else f"Chat message '{needle}' not observed before timeout."
                ),
            )

        if step.kind == "assert_screen":
            expected = str(step.meta.get("expectedScreen", "")).lower()
            exact = bool(step.meta.get("exact", False))
            actual = str(out.get("simpleName", "none")).lower()
            step_res["assertion"] = f"screen {'==' if exact else 'contains'} '{expected}'"
            matched = (actual == expected) if exact else (expected in actual)
            step_res["ok"] = matched
            if not matched:
                step_res["errorCode"] = "SCREEN_MISMATCH"
                step_res["error"] = f"Screen was '{actual}', expected '{expected}'."
                return TestStatus.FAIL
            return TestStatus.PASS

        if step.kind in ("assert_packet", "assert_log", "assert_event"):
            negative = bool(step.meta.get("negative", False))
            if step.kind == "assert_packet" and step.meta.get("waitMode"):
                matched = bool(out.get("matched")) and not bool(out.get("timedOut"))
                return self._apply_buffer_gap_matrix(
                    matched=matched,
                    negative=False,
                    has_gap=has_gap,
                    gap_reason=gap_reason,
                    step_res=step_res,
                    fail_msg="Expected packet was not observed before timeout.",
                )

            items = _extract_buffer_items(step.kind, out)
            if step.kind == "assert_log" and step.meta.get("contains"):
                ndl = str(step.meta["contains"]).lower()
                items = [
                    it for it in items
                    if ndl in str(it.get("message", it) if isinstance(it, dict) else it).lower()
                ]
            count = len(items)
            step_res["matchedCount"] = count
            min_count = int(step.meta.get("minCount", 1))
            max_count = step.meta.get("maxCount")
            if negative:
                return self._apply_buffer_gap_matrix(
                    matched=(count > 0),
                    negative=True,
                    has_gap=has_gap,
                    gap_reason=gap_reason,
                    step_res=step_res,
                    fail_msg=f"{step.kind}: found {count} forbidden matching entries.",
                )
            matched = count >= min_count and (max_count is None or count <= int(max_count))
            return self._apply_buffer_gap_matrix(
                matched=matched,
                negative=False,
                has_gap=has_gap,
                gap_reason=gap_reason,
                step_res=step_res,
                fail_msg=f"{step.kind}: matched count={count} outside [{min_count}, {max_count}].",
            )

        if step.kind == "assert_inventory":
            item_id = step.meta.get("item")
            slot_filter = step.meta.get("slot")
            negative = bool(step.meta.get("negative", False))
            total_count = 0
            for entry in _extract_inventory_items(out):
                if not isinstance(entry, dict):
                    continue
                if slot_filter is not None and entry.get("slot") != slot_filter:
                    continue
                eid = str(entry.get("id") or entry.get("item") or "")
                if item_id is None or str(item_id).lower() in eid.lower():
                    total_count += int(entry.get("count", 1))
            step_res["matchedCount"] = total_count
            if negative:
                ok = total_count == 0
            else:
                min_c = int(step.meta.get("minCount", 1))
                max_c = step.meta.get("maxCount")
                ok = total_count >= min_c and (max_c is None or total_count <= int(max_c))
            step_res["ok"] = ok
            if not ok:
                step_res["errorCode"] = "INVENTORY_ASSERTION_FAILED"
                step_res["error"] = f"Inventory count for '{item_id}' was {total_count}."
                return TestStatus.FAIL
            return TestStatus.PASS

        if step.kind == "assert_entity":
            entities = out.get("entities") if isinstance(out.get("entities"), list) else []
            name_filter = step.meta.get("nameContains")
            if name_filter:
                nf = str(name_filter).lower()
                entities = [
                    e for e in entities
                    if isinstance(e, dict) and nf in str(e.get("name", e.get("type", ""))).lower()
                ]
            any_match = step.meta.get("anyMatch")
            if any_match is not None:
                eps = step.meta.get("epsilon")
                entities = [
                    e for e in entities
                    if matches_subset(e, any_match, epsilon=(float(eps) if eps is not None else None))[0]
                ]
            count = len(entities)
            step_res["matchedCount"] = count
            negative = bool(step.meta.get("negative", False))
            if negative:
                ok = count == 0
            else:
                min_c = int(step.meta.get("minCount", 1))
                max_c = step.meta.get("maxCount")
                ok = count >= min_c and (max_c is None or count <= int(max_c))
            step_res["ok"] = ok
            if not ok:
                step_res["errorCode"] = "ENTITY_ASSERTION_FAILED"
                step_res["error"] = f"Entity count was {count}."
                return TestStatus.FAIL
            return TestStatus.PASS

        if step.kind == "assert_block":
            want_block = step.meta.get("wantBlock")
            if want_block is not None:
                actual_block = str(out.get("id") or out.get("block") or "")
                if str(want_block).lower() not in actual_block.lower():
                    step_res["ok"] = False
                    step_res["errorCode"] = "BLOCK_ASSERTION_FAILED"
                    step_res["error"] = f"Block was '{actual_block}', expected containing '{want_block}'."
                    return TestStatus.FAIL
            step_res["ok"] = True
            return TestStatus.PASS

        if step.kind == "assert_metrics":
            metric_checks = (
                ("maxAvgFrameMs", ("frameTimes.avgMs", "frameTimeMs.avg")),
                ("maxP95FrameMs", ("frameTimes.p95Ms", "frameTimeMs.p95")),
                ("maxP99FrameMs", ("frameTimes.p99Ms", "frameTimeMs.p99")),
            )
            metric_fails: List[str] = []
            for meta_key, candidate_paths in metric_checks:
                limit_val = step.meta.get(meta_key)
                if limit_val is None:
                    continue
                found_val = None
                for p in candidate_paths:
                    ok_p, v = resolve_dotted_path(out, p)
                    if ok_p and isinstance(v, (int, float)):
                        found_val = float(v)
                        break
                if found_val is None:
                    metric_fails.append(f"{meta_key}: missing frame time metric ({'/'.join(candidate_paths)})")
                elif found_val > float(limit_val):
                    metric_fails.append(f"{meta_key}: {found_val} > {limit_val}")
            if metric_fails:
                step_res["ok"] = False
                step_res["errorCode"] = "METRICS_ASSERTION_FAILED"
                step_res["error"] = "; ".join(metric_fails)
                return TestStatus.FAIL
            step_res["ok"] = True
            return TestStatus.PASS

        if step.kind == "assert_snapshot":
            step_res["ok"] = True
            return TestStatus.PASS

        is_cursor_scoped = step.tool == "wait_for" or any(
            k in args for k in ("sinceId", "sinceSeq", "expectedEpoch")
        )
        if is_cursor_scoped and has_gap:
            if not bool(out.get("matched", False)):
                step_res["ok"] = False
                step_res["errorCode"] = "BUFFER_GAP_DETECTED"
                step_res["error"] = out.get("error") or f"Ring buffer gap detected ({gap_reason})"
                return TestStatus.INCONCLUSIVE
            step_res["bufferGapWarning"] = f"Step '{step.step_id}' matched despite bufferGap ({gap_reason})."

        if step.tool == "wait_for":
            if out.get("waitTimedOut") or out.get("timedOut"):
                step_res["ok"] = False
                step_res["errorCode"] = "WAIT_TIMEOUT"
                step_res["error"] = (
                    f"wait_for(event={args.get('event')}) timed out "
                    f"(moveState={out.get('moveState', 'n/a')})."
                )
                return TestStatus.FAIL
            if out.get("aborted"):
                step_res["ok"] = False
                step_res["errorCode"] = "WAIT_ABORTED"
                step_res["error"] = str(out.get("error") or "wait_for aborted.")
                return TestStatus.INCONCLUSIVE
            if args.get("event") == "move_done":
                move_state = str(out.get("moveStatus", out.get("moveState", ""))).lower()
                succeeded = out.get("succeeded")
                arrived = out.get("arrived")
                did_arrive = (
                    bool(succeeded) if succeeded is not None
                    else (bool(arrived) if arrived is not None else move_state == "arrived")
                )
                if out.get("matched") and not did_arrive:
                    step_res["ok"] = False
                    step_res["errorCode"] = f"MOVE_{(move_state or 'FAILED').upper()}"
                    step_res["error"] = f"Movement did not arrive (state={move_state or 'unknown'})."
                    if move_state == "stopped_by_kill_switch":
                        return TestStatus.CANCELLED
                    if move_state == "aborted_no_player":
                        return TestStatus.INCONCLUSIVE
                    return TestStatus.FAIL

        step_res["ok"] = not bool(out.get("timedOut", False)) and not bool(out.get("aborted", False))
        if not step_res["ok"]:
            step_res["errorCode"] = "STEP_TIMEOUT_OR_ABORT"
            return TestStatus.FAIL
        return TestStatus.PASS

    def _apply_buffer_gap_matrix(
        self,
        *,
        matched: bool,
        negative: bool,
        has_gap: bool,
        gap_reason: str,
        step_res: Dict[str, Any],
        fail_msg: str,
    ) -> str:
        if not negative:
            if matched:
                step_res["ok"] = True
                if has_gap:
                    step_res["bufferGapWarning"] = f"Step '{step_res['id']}' matched with bufferGap ({gap_reason})."
                return TestStatus.PASS
            if has_gap:
                step_res["ok"] = False
                step_res["errorCode"] = "BUFFER_GAP_DETECTED"
                step_res["error"] = f"Ring buffer gap detected ({gap_reason}); event absence cannot be proven."
                return TestStatus.INCONCLUSIVE
            step_res["ok"] = False
            step_res["errorCode"] = "ASSERTION_FAILED"
            step_res["error"] = fail_msg
            return TestStatus.FAIL
        if matched:
            step_res["ok"] = False
            step_res["errorCode"] = "NEGATIVE_ASSERTION_VIOLATED"
            step_res["error"] = fail_msg
            return TestStatus.FAIL
        if has_gap:
            step_res["ok"] = False
            step_res["errorCode"] = "BUFFER_GAP_DETECTED"
            step_res["error"] = f"Ring buffer gap detected ({gap_reason}); negative assertion cannot be trusted."
            return TestStatus.INCONCLUSIVE
        step_res["ok"] = True
        return TestStatus.PASS

    def _run_cleanup(
        self,
        *,
        spec: CanonicalSpec,
        tracker: _OwnershipTracker,
        context_vars: Dict[str, Any],
        cursors: Dict[str, Any],
        lease_lost: bool,
        cleanup_meta: Dict[str, Any],
    ) -> None:
        cp = spec.cleanup_policy
        if lease_lost and not cp.run_teardown_on_lease_loss:
            cleanup_meta["skippedReason"] = "LEASE_LOST_DELEGATED_TO_JAVA_WATCHDOG"
            return

        actions: List[Dict[str, Any]] = []
        teardown_results: List[Dict[str, Any]] = []
        dirty = False
        timeout = cp.cleanup_timeout_sec

        if cp.cancel_owned_moves and tracker.owned_move_ids:
            for mid in sorted(tracker.owned_move_ids):
                try:
                    res, _ = self.client.call_tool(
                        "move_to", {"cancel": True, "moveId": mid}, timeout=timeout
                    )
                    actions.append({"action": "cancel_move", "moveId": mid, "ok": bool(res.get("ok", True))})
                except Exception as exc:
                    dirty = True
                    actions.append({"action": "cancel_move", "moveId": mid, "ok": False, "error": str(exc)})

        if cp.release_owned_keys and tracker.owned_keys:
            for key in sorted(tracker.owned_keys):
                try:
                    res, _ = self.client.call_tool(
                        "control_key", {"action": "release", "key": key}, timeout=timeout
                    )
                    actions.append({"action": "release_key", "key": key, "ok": bool(res.get("ok", True))})
                except Exception as exc:
                    dirty = True
                    actions.append({"action": "release_key", "key": key, "ok": False, "error": str(exc)})

        if cp.close_mutated_gui and tracker.mutated_gui:
            try:
                cur, _ = self.client.call_tool("screen_ui", {"action": "inspect"}, timeout=timeout)
                cur_screen = str(cur.get("simpleName") or "none")
                if cur_screen.lower() != "none" and cur_screen != tracker.baseline_screen:
                    res, _ = self.client.call_tool("screen_ui", {"action": "close_screen"}, timeout=timeout)
                    actions.append({
                        "action": "close_mutated_gui",
                        "fromScreen": cur_screen,
                        "baselineScreen": tracker.baseline_screen,
                        "ok": bool(res.get("ok", True)),
                    })
            except Exception as exc:
                dirty = True
                actions.append({"action": "close_mutated_gui", "ok": False, "error": str(exc)})

        if cp.clear_owned_overlays and tracker.owned_overlays:
            for ov_id in sorted(tracker.owned_overlays):
                try:
                    res, _ = self.client.call_tool(
                        "clear_overlay", {"id": ov_id}, timeout=timeout
                    )
                    actions.append({"action": "clear_overlay", "id": ov_id, "ok": bool(res.get("ok", True))})
                except Exception as exc:
                    dirty = True
                    actions.append({"action": "clear_overlay", "id": ov_id, "ok": False, "error": str(exc)})

        if cp.stop_owned_scripts and tracker.owned_scripts:
            for sid in sorted(tracker.owned_scripts):
                try:
                    res, _ = self.client.call_tool(
                        "manage_scripts", {"action": "stop", "id": sid}, timeout=timeout
                    )
                    actions.append({"action": "stop_script", "id": sid, "ok": bool(res.get("ok", True))})
                except Exception as exc:
                    dirty = True
                    actions.append({"action": "stop_script", "id": sid, "ok": False, "error": str(exc)})

        never_cancel = threading.Event()
        for td_step in spec.teardown:
            try:
                td_res, _is_fatal, td_status = self._execute_step_with_retries(
                    td_step, context_vars, cursors, tracker, never_cancel
                )
                td_res["phase"] = "teardown"
                td_res["status"] = td_status
                teardown_results.append(td_res)
                if not td_res.get("ok"):
                    dirty = True
            except Exception as exc:
                dirty = True
                teardown_results.append({
                    "index": td_step.index,
                    "id": td_step.step_id,
                    "phase": "teardown",
                    "ok": False,
                    "status": TestStatus.ERROR,
                    "error": str(exc),
                })

        cleanup_meta["performed"] = bool(actions or teardown_results)
        cleanup_meta["actions"] = actions
        cleanup_meta["teardownResults"] = teardown_results
        cleanup_meta["dirtyState"] = dirty

    def _capture_failure_artifacts(
        self,
        spec: CanonicalSpec,
        step_res: Dict[str, Any],
        cursors: Dict[str, Any],
    ) -> None:
        evidence: Dict[str, Any] = {}
        if spec.screenshot_on_failure:
            try:
                shot, _ = self.client.call_tool(
                    "capture_screenshot",
                    {"marks": spec.screenshot_marks_on_failure},
                    timeout=5.0,
                )
                if isinstance(shot, dict) and shot.get("path"):
                    step_res["failureScreenshot"] = shot["path"]
                    evidence["screenshot"] = shot["path"]
            except Exception:
                pass

        log_args: Dict[str, Any] = {"source": "live", "minLevel": "WARN", "limit": 15}
        if cursors.get("logId") is not None:
            log_args["sinceId"] = cursors["logId"]
        ev_args: Dict[str, Any] = {"limit": 10}
        if cursors.get("eventId") is not None:
            ev_args["sinceId"] = cursors["eventId"]
        pkt_args: Dict[str, Any] = {"action": "query", "limit": 10, "compact": True}
        if cursors.get("packetId") is not None:
            pkt_args["sinceId"] = cursors["packetId"]

        triage_by_name: Dict[str, Dict[str, Any]] = {}
        batch_used = False
        try:
            batch_res, _ = self.client.call_tool(
                "batch_call",
                {
                    "calls": [
                        {"name": "query_logs", "arguments": log_args},
                        {"name": "query_events", "arguments": ev_args},
                        {"name": "query_packets", "arguments": pkt_args},
                        {"name": "query_error_groups", "arguments": {"limit": 5, "includeContext": True, "includeThrowable": False}},
                        {"name": "diagnose_crash", "arguments": {"source": "live_errors", "inspectAppliedMixins": False, "includeRawExcerpt": False, "includeRecentFreezes": True}},
                        {"name": "screen_ui", "arguments": {"action": "inspect"}},
                        {"name": "get_snapshot", "arguments": {"compact": True}},
                    ],
                    "stopOnError": False,
                },
                timeout=4.0,
            )
            if isinstance(batch_res, dict) and isinstance(batch_res.get("results"), list):
                batch_used = True
                for item in batch_res["results"]:
                    if isinstance(item, dict) and item.get("ok") and isinstance(item.get("data"), dict):
                        triage_by_name[str(item.get("name", ""))] = item["data"]
        except Exception:
            batch_used = False

        if not batch_used:
            try:
                logs, _ = self.client.call_tool("query_logs", log_args, timeout=3.0)
                if isinstance(logs, dict):
                    triage_by_name["query_logs"] = logs
            except Exception:
                pass

        logs = triage_by_name.get("query_logs")
        if isinstance(logs, dict) and isinstance(logs.get("entries"), list) and logs["entries"]:
            evidence["recentWarnLogs"] = logs["entries"][:10]

        evs = triage_by_name.get("query_events")
        if isinstance(evs, dict) and isinstance(evs.get("events"), list) and evs["events"]:
            evidence["recentEvents"] = evs["events"][-8:]

        pkts = triage_by_name.get("query_packets")
        if isinstance(pkts, dict) and isinstance(pkts.get("packets"), list) and pkts["packets"]:
            evidence["recentPackets"] = [
                {
                    k: p.get(k)
                    for k in ("id", "direction", "packetId", "className", "name")
                    if k in p
                }
                for p in pkts["packets"][-8:]
                if isinstance(p, dict)
            ]

        err_groups = triage_by_name.get("query_error_groups")
        if isinstance(err_groups, dict) and isinstance(err_groups.get("groups"), list) and err_groups["groups"]:
            evidence["errorGroups"] = err_groups["groups"][:5]

        diag = triage_by_name.get("diagnose_crash")
        if isinstance(diag, dict) and diag.get("found"):
            evidence["crashDiagnosis"] = {
                k: diag.get(k)
                for k in ("category", "rootCauseClass", "rootCauseMessage", "suspectedMods", "summary", "recommendations")
                if k in diag
            }
        if isinstance(diag, dict) and isinstance(diag.get("recentFreezes"), list) and diag["recentFreezes"]:
            evidence["recentFreezes"] = diag["recentFreezes"][-3:]

        scr = triage_by_name.get("screen_ui")
        if isinstance(scr, dict) and ("hasScreen" in scr or "simpleName" in scr or "open" in scr):
            evidence["screen"] = {
                k: scr.get(k)
                for k in ("hasScreen", "simpleName", "title", "open")
                if k in scr
            }

        snap = triage_by_name.get("get_snapshot")
        if isinstance(snap, dict):
            if isinstance(snap.get("player"), dict):
                p = snap["player"]
                evidence["player"] = {
                    k: p.get(k)
                    for k in ("name", "pos", "health", "food", "onGround", "selectedSlot")
                    if k in p
                }
            if isinstance(snap.get("world"), dict):
                w = snap["world"]
                evidence["world"] = {
                    k: w.get(k)
                    for k in ("dimension", "singleplayer", "isSingleplayer", "serverIp")
                    if k in w
                }
            if "fps" in snap:
                evidence["fps"] = snap["fps"]

        if evidence:
            step_res["failureEvidence"] = evidence


def _extract_dimension(snap: Dict[str, Any]) -> Optional[str]:
    for path in ("world.dimension", "player.dimension", "dimension"):
        found, val = resolve_dotted_path(snap, path)
        if found and val:
            return str(val)
    return None


def _extract_world_mode(snap: Dict[str, Any]) -> Optional[str]:
    for path in ("world.singleplayer", "singleplayer", "world.isSingleplayer", "isSingleplayer"):
        found, val = resolve_dotted_path(snap, path)
        if found and isinstance(val, bool):
            return "singleplayer" if val else "multiplayer"
    for path in ("world.isMultiplayer", "isMultiplayer"):
        found, val = resolve_dotted_path(snap, path)
        if found and isinstance(val, bool):
            return "multiplayer" if val else "singleplayer"
    for path in ("world.mode", "mode"):
        found, val = resolve_dotted_path(snap, path)
        if found and str(val).lower() in ("singleplayer", "multiplayer"):
            return str(val).lower()
    return None


def _extract_buffer_items(kind: str, out: Dict[str, Any]) -> List[Any]:
    if kind == "assert_packet":
        for key in ("packets", "entries"):
            if isinstance(out.get(key), list):
                return out[key]
    elif kind == "assert_log":
        if isinstance(out.get("entries"), list):
            return out["entries"]
    elif kind == "assert_event":
        for key in ("events", "entries"):
            if isinstance(out.get(key), list):
                return out[key]
    return []


def _extract_inventory_items(out: Dict[str, Any]) -> List[Any]:
    for path in ("inventory.items", "inventory", "items", "player.inventory"):
        found, val = resolve_dotted_path(out, path)
        if found and isinstance(val, list):
            return val
    return []


_STATUS_SEVERITY: Dict[str, int] = {
    TestStatus.PASS: 0,
    TestStatus.SKIP: 0,
    TestStatus.FAIL: 1,
    TestStatus.INCONCLUSIVE: 2,
    TestStatus.BLOCKED: 3,
    TestStatus.ERROR: 4,
    TestStatus.CANCELLED: 5,
}


def _merge_status(current: str, candidate: str) -> str:
    return candidate if _STATUS_SEVERITY.get(candidate, 0) > _STATUS_SEVERITY.get(current, 0) else current


def _is_fatal_output(out: Any) -> bool:
    if not isinstance(out, dict):
        return False
    if out.get("fatalLeaseLoss"):
        return True
    code = str(out.get("errorCode") or "")
    return code in FATAL_ERROR_CODES