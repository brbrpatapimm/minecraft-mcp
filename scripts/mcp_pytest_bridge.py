#!/usr/bin/env python3
"""
Pytest Bridge for Minecraft Universal MCP E2E Specs.

Delegates suite discovery, parametrization, filtering, retries, and JUnit XML generation
directly to pytest (`pytest --junitxml=report.xml`) while using TestRunnerEngine for
JSON execution, TTL leases, preflight, and diagnostic artifacts.
"""

from __future__ import annotations

import json
import re
from pathlib import Path
from typing import Any, Callable, Dict, Iterable, List, Optional

from mcp_client import MinecraftMcpClient
from mcp_runner_core import TestRunnerEngine, TestStatus


def discover_spec_files(paths: Iterable[str | Path]) -> List[Path]:
    found: List[Path] = []
    for raw in paths:
        p = Path(raw)
        if p.is_file() and p.suffix.lower() == ".json":
            found.append(p)
        elif p.is_dir():
            found.extend(sorted(p.rglob("*.json")))
    return found


def format_report_failure(report: Dict[str, Any], report_path: Optional[Path] = None) -> str:
    status = str(report.get("status") or (TestStatus.PASS if report.get("passed") else TestStatus.FAIL))
    lines = [f"Minecraft MCP spec '{report.get('name', 'unnamed')}' -> {status}"]
    if report.get("abortedReason"):
        lines.append(f"  abortedReason: {report['abortedReason']}")
    if report.get("error"):
        lines.append(f"  error: {report['error']}")

    pf = report.get("preflight") or {}
    if pf.get("enabled") and not pf.get("ok", True):
        lines.append("  preflightFailures:")
        for msg in pf.get("failures", []):
            lines.append(f"    - {msg}")

    for phase_key in ("setupResults", "results"):
        for step in report.get(phase_key, []):
            if not step.get("ok", True):
                lines.append(
                    f"  failedStep: [{phase_key}#{step.get('index')} id={step.get('id')}] "
                    f"tool={step.get('tool')} errorCode={step.get('errorCode')}"
                )
                if step.get("error"):
                    lines.append(f"    error: {step['error']}")
                for ef in step.get("expectationFailures", []):
                    lines.append(f"    expectation: {ef}")
                for ef in step.get("expectErrorFailures", []):
                    lines.append(f"    expectError: {ef}")
                if step.get("failureScreenshot"):
                    lines.append(f"    screenshot: {step['failureScreenshot']}")

    if report_path is not None:
        lines.append(f"  jsonReport: {report_path}")
    return "\n".join(lines)


def write_json_report(report: Dict[str, Any], report_dir: Path) -> Path:
    report_dir.mkdir(parents=True, exist_ok=True)
    safe_name = re.sub(r"[^a-zA-Z0-9._-]", "_", str(report.get("name") or "spec")).strip(".") or "spec"
    out_path = report_dir / f"{safe_name}.report.json"
    out_path.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
    return out_path


def run_and_assert_spec(
    client: MinecraftMcpClient,
    spec_or_path: Dict[str, Any] | str | Path,
    *,
    use_lease: Optional[bool] = None,
    lease_ttl_ms: Optional[int] = None,
    heartbeat_interval_sec: Optional[float] = None,
    use_pid_lock: Optional[bool] = None,
    report_dir: Optional[Path] = None,
    record_property: Optional[Callable[[str, Any], None]] = None,
) -> Dict[str, Any]:
    if isinstance(spec_or_path, (str, Path)):
        raw_spec = json.loads(Path(spec_or_path).read_text(encoding="utf-8"))
    else:
        raw_spec = spec_or_path

    engine = TestRunnerEngine(
        client,
        use_lease=use_lease,
        lease_ttl_ms=lease_ttl_ms,
        heartbeat_interval_sec=heartbeat_interval_sec,
        use_pid_lock=use_pid_lock,
    )
    report = engine.run_spec(raw_spec)
    saved_path = write_json_report(report, report_dir) if report_dir else None

    status = str(report.get("status") or (TestStatus.PASS if report.get("passed") else TestStatus.FAIL))
    if record_property is not None:
        record_property("mcmcp_status", status)
        record_property("mcmcp_spec_name", str(report.get("name", "unnamed")))
        record_property("mcmcp_elapsed_sec", report.get("elapsedSec", 0.0))
        if report.get("abortedReason"):
            record_property("mcmcp_aborted_reason", str(report["abortedReason"]))
        if saved_path is not None:
            record_property("mcmcp_report_path", str(saved_path))

    if status == TestStatus.SKIP:
        try:
            import pytest
            pytest.skip(str(report.get("error") or report.get("abortedReason") or "Spec skipped"))
        except ImportError:
            return report

    if status != TestStatus.PASS:
        raise AssertionError(format_report_failure(report, saved_path))
    return report


def pytest_addoption(parser: Any) -> None:
    """Register CLI options when loaded as a pytest plugin (`pytest -p mcp_pytest_bridge`)."""
    group = parser.getgroup("mcmcp", "Minecraft Universal MCP E2E options")
    group.addoption("--mcmcp-url", action="store", default=None, help="Override MCP HTTP URL")
    group.addoption("--mcmcp-token", action="store", default=None, help="Override MCP Bearer token")
    group.addoption("--mcmcp-config", action="store", default=None, help="Explicit mcmcp.json or bridge.json")
    group.addoption("--mcmcp-no-lease", action="store_true", default=False, help="Disable TTL test lease")
    group.addoption("--mcmcp-report-dir", action="store", default=None, help="Directory to save Canonical JSON reports")


try:
    import pytest as _pytest

    @_pytest.fixture
    def mcp_client(request: Any) -> MinecraftMcpClient:
        return MinecraftMcpClient(
            url=request.config.getoption("--mcmcp-url"),
            token=request.config.getoption("--mcmcp-token"),
            config_path=request.config.getoption("--mcmcp-config"),
        )

    @_pytest.fixture
    def mcp_spec_runner(request: Any, mcp_client: MinecraftMcpClient, record_property: Any):
        report_dir_raw = request.config.getoption("--mcmcp-report-dir")
        report_dir = Path(report_dir_raw) if report_dir_raw else None
        no_lease = bool(request.config.getoption("--mcmcp-no-lease"))

        def _run(spec_or_path: Dict[str, Any] | str | Path, **kwargs: Any) -> Dict[str, Any]:
            kwargs.setdefault("use_lease", False if no_lease else None)
            kwargs.setdefault("report_dir", report_dir)
            kwargs.setdefault("record_property", record_property)
            return run_and_assert_spec(mcp_client, spec_or_path, **kwargs)

        return _run
except ImportError:
    pass