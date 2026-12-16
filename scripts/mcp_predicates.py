#!/usr/bin/env python3
"""
Pure-logic (0 I/O) Generic Predicate Evaluator, Snapshot Normalizer, and 4-Layer
Expected-Error Evaluator for Minecraft Universal MCP Testing Engine.
"""

from __future__ import annotations

import copy
import math
import re
from typing import Any, Dict, Iterable, List, Optional, Set, Tuple

VAR_PATTERN = re.compile(r"\$\{([a-zA-Z0-9_.-]+)\}")

KNOWN_OPERATORS: Set[str] = frozenset({
    "eq",
    "equals",
    "neq",
    "not_equals",
    "notEquals",
    "contains",
    "not_contains",
    "notContains",
    "regex",
    "gt",
    "gte",
    "min",
    "lt",
    "lte",
    "max",
    "approx",
    "exists",
    "subset",
    "len_eq",
    "len_gte",
    "len_lte",
    "any_item",
    "anyItem",
})

RULE_META_KEYS: Set[str] = frozenset({
    "path",
    "op",
    "value",
    "epsilon",
    "tolerance",
    "caseSensitive",
    "ignoreCase",
    "unordered",
    "allowlist",
    "ignoreFields",
    "message",
})

ALLOWED_RULE_KEYS: Set[str] = KNOWN_OPERATORS | RULE_META_KEYS

ALLOWED_EXPECT_ERROR_KEYS: Set[str] = frozenset({
    "layer",
    "errorCode",
    "jsonRpcCode",
    "messageContains",
    "messageRegex",
    "predicates",
    "expect",
})

ALLOWED_ERROR_LAYERS: Set[str] = frozenset({"transport", "jsonrpc", "mcp_tool"})


class PredicateValidationError(ValueError):
    """Raised when an expectation rule or expectError block is malformed."""


def resolve_dotted_path(obj: Any, path: str) -> Tuple[bool, Any]:
    if path == "" or path == "$":
        return True, obj
    cur = obj
    for part in path.split("."):
        if isinstance(cur, dict) and part in cur:
            cur = cur[part]
        elif isinstance(cur, list):
            try:
                idx = int(part)
                if idx < 0 or idx >= len(cur):
                    return False, None
                cur = cur[idx]
            except ValueError:
                return False, None
        else:
            return False, None
    return True, cur


def interpolate_value(val: Any, context_vars: Dict[str, Any]) -> Any:
    if isinstance(val, dict):
        return {k: interpolate_value(v, context_vars) for k, v in val.items()}
    if isinstance(val, list):
        return [interpolate_value(v, context_vars) for v in val]
    if isinstance(val, str):
        full_match = VAR_PATTERN.fullmatch(val)
        if full_match:
            found, resolved = resolve_dotted_path(context_vars, full_match.group(1))
            return copy.deepcopy(resolved) if found else val

        def _repl(match: re.Match[str]) -> str:
            found, resolved = resolve_dotted_path(context_vars, match.group(1))
            return str(resolved) if found else match.group(0)

        return VAR_PATTERN.sub(_repl, val)
    return val


def _is_number(val: Any) -> bool:
    return isinstance(val, (int, float)) and not isinstance(val, bool)


def _strip_ignored(val: Any, ignore_fields: Set[str]) -> Any:
    if not ignore_fields:
        return val
    if isinstance(val, dict):
        return {
            k: _strip_ignored(v, ignore_fields)
            for k, v in val.items()
            if k not in ignore_fields
        }
    if isinstance(val, list):
        return [_strip_ignored(item, ignore_fields) for item in val]
    return val


def _set_nested(target: Dict[str, Any], dotted_path: str, value: Any) -> None:
    parts = dotted_path.split(".")
    cur = target
    for part in parts[:-1]:
        nxt = cur.get(part)
        if not isinstance(nxt, dict):
            nxt = {}
            cur[part] = nxt
        cur = nxt
    cur[parts[-1]] = copy.deepcopy(value)


def normalize_snapshot_value(
    val: Any,
    *,
    allowlist: Optional[Iterable[str]] = None,
    ignore_fields: Optional[Iterable[str]] = None,
) -> Any:
    """Normalize a snapshot/dict via allowlist projection and ignoreFields stripping."""
    out = val
    if allowlist is not None and isinstance(val, dict):
        projected: Dict[str, Any] = {}
        for path in allowlist:
            found, resolved = resolve_dotted_path(val, str(path))
            if found:
                _set_nested(projected, str(path), resolved)
        out = projected
    if ignore_fields:
        out = _strip_ignored(out, {str(f) for f in ignore_fields})
    return out


def _match_unordered_list(
    actual_list: List[Any],
    expected_list: List[Any],
    *,
    epsilon: Optional[float],
    ignore_fields: Set[str],
) -> Tuple[bool, str]:
    if len(actual_list) < len(expected_list):
        return False, f"list length {len(actual_list)} < expected {len(expected_list)}"

    # Backtracking bipartite match for deterministic order-independent subset checks
    used = [False] * len(actual_list)

    def _dfs(exp_idx: int) -> bool:
        if exp_idx >= len(expected_list):
            return True
        exp_item = expected_list[exp_idx]
        for act_idx, act_item in enumerate(actual_list):
            if used[act_idx]:
                continue
            ok, _ = matches_subset(
                act_item,
                exp_item,
                epsilon=epsilon,
                unordered=True,
                ignore_fields=ignore_fields,
            )
            if ok:
                used[act_idx] = True
                if _dfs(exp_idx + 1):
                    return True
                used[act_idx] = False
        return False

    if _dfs(0):
        return True, ""
    return False, f"no unordered subset match found for expected list {expected_list!r}"


def matches_subset(
    actual: Any,
    expected: Any,
    *,
    epsilon: Optional[float] = None,
    unordered: bool = True,
    ignore_fields: Optional[Set[str]] = None,
) -> Tuple[bool, str]:
    """Recursive subset comparator with optional float epsilon and unordered list matching."""
    ignored = ignore_fields or set()
    if isinstance(expected, dict):
        if not isinstance(actual, dict):
            return False, f"expected object, got {type(actual).__name__} ({actual!r})"
        for k, exp_v in expected.items():
            if k in ignored:
                continue
            if k not in actual:
                return False, f"missing key '{k}'"
            ok, reason = matches_subset(
                actual[k],
                exp_v,
                epsilon=epsilon,
                unordered=unordered,
                ignore_fields=ignored,
            )
            if not ok:
                return False, f"{k}.{reason}" if reason else f"{k}: mismatch"
        return True, ""

    if isinstance(expected, list):
        if not isinstance(actual, list):
            return False, f"expected array, got {type(actual).__name__} ({actual!r})"
        if unordered:
            return _match_unordered_list(actual, expected, epsilon=epsilon, ignore_fields=ignored)
        if len(actual) < len(expected):
            return False, f"list length {len(actual)} < expected {len(expected)}"
        for i, exp_v in enumerate(expected):
            ok, reason = matches_subset(
                actual[i],
                exp_v,
                epsilon=epsilon,
                unordered=False,
                ignore_fields=ignored,
            )
            if not ok:
                return False, f"[{i}].{reason}" if reason else f"[{i}]: mismatch"
        return True, ""

    if epsilon is not None and _is_number(actual) and _is_number(expected):
        diff = abs(float(actual) - float(expected))
        if math.isnan(diff) or diff > float(epsilon):
            return False, f"{actual} != {expected} (epsilon={epsilon}, diff={diff:.6g})"
        return True, ""

    if actual != expected:
        return False, f"got {actual!r}, expected {expected!r}"
    return True, ""


def _is_single_rule_dict(obj: Dict[str, Any]) -> bool:
    if "path" not in obj or not isinstance(obj["path"], str):
        return False
    return bool(set(obj.keys()) & (KNOWN_OPERATORS | {"op"}))


def _validate_rule(rule: Any, step_idx: int) -> Dict[str, Any]:
    if not isinstance(rule, dict) or "path" not in rule or not isinstance(rule["path"], str):
        raise PredicateValidationError(
            f"Step #{step_idx} expect rule must be an object with string 'path'."
        )
    unknown = set(rule.keys()) - ALLOWED_RULE_KEYS
    if unknown:
        raise PredicateValidationError(
            f"Step #{step_idx} expect rule has unknown keys: {sorted(unknown)}"
        )
    if "op" in rule:
        op = str(rule["op"])
        if op not in KNOWN_OPERATORS:
            raise PredicateValidationError(
                f"Step #{step_idx} expect rule has unknown operator '{op}'."
            )
        if "value" not in rule:
            raise PredicateValidationError(
                f"Step #{step_idx} expect rule with op='{op}' must specify 'value'."
            )
    else:
        present_ops = set(rule.keys()) & KNOWN_OPERATORS
        if not present_ops:
            raise PredicateValidationError(
                f"Step #{step_idx} expect rule for '{rule['path']}' has no operator."
            )
    return copy.deepcopy(rule)


def normalize_expectations(raw_expect: Any, step_idx: int) -> List[Dict[str, Any]]:
    if raw_expect is None:
        return []
    if isinstance(raw_expect, dict):
        if _is_single_rule_dict(raw_expect):
            return [_validate_rule(raw_expect, step_idx)]
        out: List[Dict[str, Any]] = []
        for path, val in raw_expect.items():
            out.append({"path": str(path), "op": "eq", "value": copy.deepcopy(val)})
        return out
    if isinstance(raw_expect, list):
        return [_validate_rule(rule, step_idx) for rule in raw_expect]
    raise PredicateValidationError(
        f"Step #{step_idx} 'expect' must be an object or array of rule objects."
    )


def _extract_ops(rule: Dict[str, Any]) -> List[Tuple[str, Any]]:
    if "op" in rule:
        return [(str(rule["op"]), rule.get("value"))]
    return [(k, rule[k]) for k in rule if k in KNOWN_OPERATORS]


def _check_single_op(
    path: str,
    found: bool,
    actual: Any,
    op: str,
    target: Any,
    rule: Dict[str, Any],
) -> Optional[str]:
    if op == "exists":
        want = bool(target)
        if found != want:
            return f"{path}: exists={found}, expected {want}"
        return None

    if not found:
        return f"{path}: missing in response"

    if op in ("eq", "equals"):
        if actual != target:
            return f"{path}: got {actual!r}, expected {target!r}"
        return None

    if op in ("neq", "not_equals", "notEquals"):
        if actual == target:
            return f"{path}: unexpectedly equal to {target!r}"
        return None

    if op in ("contains", "not_contains", "notContains"):
        negate = op in ("not_contains", "notContains")
        case_sensitive = bool(rule.get("caseSensitive", False))
        if isinstance(actual, list):
            if isinstance(target, dict):
                eps = rule.get("epsilon", rule.get("tolerance"))
                matched = any(matches_subset(el, target, epsilon=eps)[0] for el in actual)
            else:
                matched = target in actual
        elif isinstance(actual, dict):
            matched = target in actual
        else:
            hay = str(actual)
            ndl = str(target)
            matched = (ndl in hay) if case_sensitive else (ndl.lower() in hay.lower())
        if not negate and not matched:
            return f"{path}: {actual!r} does not contain {target!r}"
        if negate and matched:
            return f"{path}: {actual!r} unexpectedly contains {target!r}"
        return None

    if op == "regex":
        flags = re.IGNORECASE if bool(rule.get("ignoreCase", False)) else 0
        try:
            if re.search(str(target), str(actual), flags) is None:
                return f"{path}: {actual!r} does not match regex {target!r}"
        except re.error as exc:
            return f"{path}: invalid regex {target!r}: {exc}"
        return None

    if op in ("gt", "gte", "min", "lt", "lte", "max"):
        if not _is_number(actual):
            try:
                act_num = float(actual)
            except (TypeError, ValueError):
                return f"{path}: {actual!r} is not numeric for '{op}' check"
        else:
            act_num = float(actual)
        try:
            tgt_num = float(target)
        except (TypeError, ValueError):
            return f"{path}: target {target!r} is not numeric for '{op}' check"
        if op == "gt" and not (act_num > tgt_num):
            return f"{path}: {act_num} is not > {tgt_num}"
        if op in ("gte", "min") and not (act_num >= tgt_num):
            return f"{path}: {act_num} < {tgt_num}"
        if op == "lt" and not (act_num < tgt_num):
            return f"{path}: {act_num} is not < {tgt_num}"
        if op in ("lte", "max") and not (act_num <= tgt_num):
            return f"{path}: {act_num} > {tgt_num}"
        return None

    if op == "approx":
        eps = float(rule.get("epsilon", rule.get("tolerance", 1e-3)))
        try:
            act_num = float(actual)
            tgt_num = float(target)
        except (TypeError, ValueError):
            return f"{path}: non-numeric approx comparison ({actual!r} vs {target!r})"
        diff = abs(act_num - tgt_num)
        if math.isnan(diff) or diff > eps:
            return f"{path}: {act_num} != {tgt_num} within epsilon={eps} (diff={diff:.6g})"
        return None

    if op == "subset":
        eps = rule.get("epsilon", rule.get("tolerance"))
        allowlist = rule.get("allowlist")
        ignore_fields = set(rule.get("ignoreFields", []) or [])
        norm_actual = normalize_snapshot_value(
            actual,
            allowlist=allowlist,
            ignore_fields=ignore_fields,
        )
        ok, reason = matches_subset(
            norm_actual,
            target,
            epsilon=(float(eps) if eps is not None else None),
            unordered=bool(rule.get("unordered", True)),
            ignore_fields=ignore_fields,
        )
        if not ok:
            return f"{path}: subset mismatch ({reason})"
        return None

    if op in ("len_eq", "len_gte", "len_lte"):
        if not isinstance(actual, (list, dict, str, tuple, set)):
            return f"{path}: type {type(actual).__name__} has no length for '{op}'"
        n = len(actual)
        tgt = int(target)
        if op == "len_eq" and n != tgt:
            return f"{path}: len={n}, expected == {tgt}"
        if op == "len_gte" and n < tgt:
            return f"{path}: len={n}, expected >= {tgt}"
        if op == "len_lte" and n > tgt:
            return f"{path}: len={n}, expected <= {tgt}"
        return None

    if op in ("any_item", "anyItem"):
        if not isinstance(actual, list):
            return f"{path}: expected array for anyItem, got {type(actual).__name__}"
        eps = rule.get("epsilon", rule.get("tolerance"))
        ignore_fields = set(rule.get("ignoreFields", []) or [])
        for item in actual:
            if isinstance(target, list):
                ok, _ = evaluate_expectations(item if isinstance(item, dict) else {"value": item}, target)
                if ok:
                    return None
            else:
                ok, _ = matches_subset(
                    item,
                    target,
                    epsilon=(float(eps) if eps is not None else None),
                    unordered=bool(rule.get("unordered", True)),
                    ignore_fields=ignore_fields,
                )
                if ok:
                    return None
        return f"{path}: no item in list (len={len(actual)}) matched {target!r}"

    return f"{path}: unsupported operator '{op}'"


def evaluate_expectations(
    payload: Dict[str, Any],
    rules: List[Dict[str, Any]],
) -> Tuple[bool, List[str]]:
    failures: List[str] = []
    for rule in rules:
        path = str(rule["path"])
        found, actual = resolve_dotted_path(payload, path)
        for op, target in _extract_ops(rule):
            err = _check_single_op(path, found, actual, op, target, rule)
            if err:
                custom_msg = rule.get("message")
                failures.append(f"{custom_msg} ({err})" if custom_msg else err)
                if not found and op != "exists":
                    break
    return (len(failures) == 0), failures


def validate_expect_error(raw: Any, step_idx: int) -> Optional[Dict[str, Any]]:
    if raw is None:
        return None
    if not isinstance(raw, dict):
        raise PredicateValidationError(
            f"Step #{step_idx} 'expectError' must be an object with explicit constraints (boolean/empty not allowed)."
        )
    unknown = set(raw.keys()) - ALLOWED_EXPECT_ERROR_KEYS
    if unknown:
        raise PredicateValidationError(
            f"Step #{step_idx} 'expectError' has unknown keys: {sorted(unknown)}"
        )
    layer = str(raw.get("layer", "mcp_tool"))
    if layer not in ALLOWED_ERROR_LAYERS:
        raise PredicateValidationError(
            f"Step #{step_idx} 'expectError.layer' must be one of {sorted(ALLOWED_ERROR_LAYERS)}, got '{layer}'."
        )
    preds_raw = raw.get("predicates") if "predicates" in raw else raw.get("expect")
    preds = normalize_expectations(preds_raw, step_idx) if preds_raw is not None else []
    has_constraint = any(
        raw.get(k) is not None
        for k in ("errorCode", "jsonRpcCode", "messageContains", "messageRegex")
    ) or bool(preds)
    if not has_constraint:
        raise PredicateValidationError(
            f"Step #{step_idx} 'expectError' must declare at least one constraint "
            "(errorCode, jsonRpcCode, messageContains, messageRegex, or predicates)."
        )
    normalized: Dict[str, Any] = {"layer": layer}
    for k in ("errorCode", "jsonRpcCode", "messageContains", "messageRegex"):
        if raw.get(k) is not None:
            normalized[k] = raw[k]
    if preds:
        normalized["predicates"] = preds
    return normalized


def evaluate_expected_error(
    expect_err: Dict[str, Any],
    *,
    actual_layer: str,
    error_code: Optional[str] = None,
    json_rpc_code: Optional[int] = None,
    message: str = "",
    payload: Optional[Dict[str, Any]] = None,
) -> Tuple[bool, List[str]]:
    failures: List[str] = []
    expected_layer = str(expect_err.get("layer", "mcp_tool"))
    if actual_layer != expected_layer:
        failures.append(f"error layer mismatch: got '{actual_layer}', expected '{expected_layer}'")
    if "errorCode" in expect_err:
        if str(error_code or "") != str(expect_err["errorCode"]):
            failures.append(f"errorCode mismatch: got {error_code!r}, expected {expect_err['errorCode']!r}")
    if "jsonRpcCode" in expect_err:
        if json_rpc_code != int(expect_err["jsonRpcCode"]):
            failures.append(f"jsonRpcCode mismatch: got {json_rpc_code!r}, expected {expect_err['jsonRpcCode']!r}")
    if "messageContains" in expect_err:
        needle = str(expect_err["messageContains"])
        if needle.lower() not in str(message or "").lower():
            failures.append(f"error message {message!r} does not contain {needle!r}")
    if "messageRegex" in expect_err:
        pat = str(expect_err["messageRegex"])
        if re.search(pat, str(message or "")) is None:
            failures.append(f"error message {message!r} does not match regex {pat!r}")
    if expect_err.get("predicates"):
        ok, pred_fails = evaluate_expectations(payload or {}, expect_err["predicates"])
        if not ok:
            failures.extend(pred_fails)
    return (len(failures) == 0), failures