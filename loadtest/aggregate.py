#!/usr/bin/env python3
"""Aggregate Beeings load-test results (loadtest/results/*.json) into a markdown report.

Validates completion status (reason == "done"), sample counts, and provenance/JFR compatibility
before aggregating, and pools metrics across all repeat runs instead of taking only the first file.

Usage: python3 loadtest/aggregate.py [--results-dir loadtest/results] [--strict]
"""
import argparse
import json
import pathlib
import re
import sys
from collections import defaultdict


def jfr_enabled(run):
    if "jfrEnabled" in run:
        return bool(run["jfrEnabled"])
    return bool(run.get("jfr", False))


def is_baseline(run, stripped_name):
    config = run.get("config")
    if isinstance(config, dict) and "enabled" in config:
        return not bool(config["enabled"])
    return bool(re.search(r"-base(-p\d+|-r\d+)?(-|$)", stripped_name))


def strip_repeat(name):
    return re.sub(r"-r\d+$", "", name)


def baseline_key(run):
    """Pair scenarios only with baselines matching bees, layout, players, and JFR mode."""
    return (
        run.get("bees", 0),
        run.get("layout", "dense"),
        run.get("players", 0),
        jfr_enabled(run),
    )


def scenario_key(run):
    return (
        run.get("bees", 0),
        run.get("layout", "dense"),
        run.get("players", 0),
        run.get("model", "stub"),
        jfr_enabled(run),
    )


def validate_run(run):
    """Return a list of validation failure reasons; empty list means the run is valid."""
    errors = []
    reason = run.get("reason")
    if reason != "done":
        errors.append(f"reason={reason!r} (expected 'done')")

    mspt = run.get("mspt") or {}
    samples = mspt.get("samples", 0)
    if not isinstance(samples, (int, float)) or samples <= 0:
        errors.append(f"mspt.samples={samples!r} (expected > 0)")

    if "completedSamples" in run:
        completed = run.get("completedSamples")
        if completed != samples:
            errors.append(f"completedSamples={completed!r} != mspt.samples={samples!r}")
    expected = run.get("expectedSamples")
    if isinstance(expected, (int, float)) and expected > 0 and samples < expected:
        errors.append(f"incomplete samples: {samples} < expectedSamples={expected}")

    if "completedWindowTicks" in run and "windowTicks" in run:
        if run["completedWindowTicks"] < run["windowTicks"]:
            errors.append(
                f"incomplete window: {run['completedWindowTicks']} < {run['windowTicks']} ticks"
            )
    return errors


def load_runs(results_dir):
    valid = []
    excluded = []
    for path in sorted(pathlib.Path(results_dir).glob("*.json")):
        if path.name.endswith(".runlog.json"):
            continue
        try:
            data = json.loads(path.read_text())
        except Exception as e:  # noqa: BLE001
            excluded.append((path.name, [f"invalid JSON: {e}"]))
            continue
        data["_file"] = path.name
        errors = validate_run(data)
        if errors:
            excluded.append((path.name, errors))
            continue
        valid.append(data)
    return valid, excluded


def weighted_avg(pairs):
    """Weighted average of (value, weight) pairs; skips None values."""
    total_w = 0.0
    total_v = 0.0
    for val, weight in pairs:
        if val is None or weight is None or weight <= 0:
            continue
        total_v += val * weight
        total_w += weight
    return (total_v / total_w) if total_w > 0 else None


def avg(values):
    vals = [v for v in values if v is not None]
    return (sum(vals) / len(vals)) if vals else None


def pool_latency(runs, metric_name):
    """Pool latency stats across all repeat runs using call-weighted mean and p95 summary."""
    total_n = 0
    total_sum = 0.0
    p95s = []
    max_vals = []
    for run in runs:
        entry = (run.get("latency") or {}).get(metric_name) or {}
        n = entry.get("n", 0) or 0
        if n <= 0:
            continue
        total_n += n
        if entry.get("sumMs") is not None:
            total_sum += float(entry["sumMs"])
        elif entry.get("meanMs") is not None:
            total_sum += float(entry["meanMs"]) * n
        if entry.get("p95Ms") is not None:
            p95s.append(float(entry["p95Ms"]))
        if entry.get("maxMs") is not None:
            max_vals.append(float(entry["maxMs"]))
    if total_n == 0:
        return {"n": 0, "meanMs": None, "p95Mean": None, "p95Min": None, "p95Max": None, "maxMs": None}
    return {
        "n": total_n,
        "meanMs": total_sum / total_n,
        "p95Mean": avg(p95s),
        "p95Min": min(p95s) if p95s else None,
        "p95Max": max(p95s) if p95s else None,
        "maxMs": max(max_vals) if max_vals else None,
    }


def _distinct_known(runs, field):
    values = set()
    for run in runs:
        val = run.get(field)
        if val is None or val == "" or val == "unknown" or val == "missing":
            continue
        values.add(val)
    return sorted(values)


def check_group_provenance(name, group, base_runs):
    """Detect incompatible provenance across repeats or between scenario and baseline."""
    warnings = []
    jfr_vals = {jfr_enabled(r) for r in group}
    if len(jfr_vals) > 1:
        warnings.append(f"{name}: mixed JFR states across repeats ({sorted(jfr_vals)})")

    for field in ("loader", "mcVersion", "gitCommit", "windowSeconds", "configHash"):
        vals = _distinct_known(group, field)
        if len(vals) > 1:
            warnings.append(f"{name}: mismatched {field} across repeats ({vals})")

    if base_runs:
        combined = list(group) + list(base_runs)
        for field in ("loader", "mcVersion", "gitCommit", "windowSeconds"):
            vals = _distinct_known(combined, field)
            if len(vals) > 1:
                warnings.append(f"{name}: mismatched {field} between scenario and baseline ({vals})")
    return warnings


def aggregate_runs(runs):
    scenarios = defaultdict(list)
    baselines = defaultdict(list)
    for run in runs:
        stem = run["_file"].removesuffix(".json")
        name = strip_repeat(stem)
        if is_baseline(run, name):
            baselines[baseline_key(run)].append(run)
        else:
            scenarios[name].append(run)

    def ms(run, field):
        return (run.get("mspt") or {}).get(field)

    def samples_of(run):
        return (run.get("mspt") or {}).get("samples") or 1

    def window_of(run):
        return run.get("windowSeconds") or 1

    rows = []
    warnings = []

    for name, group in scenarios.items():
        first = group[0]
        key = scenario_key(first)
        base_runs = baselines.get(baseline_key(first), [])
        warnings.extend(check_group_provenance(name, group, base_runs))

        mean_mspt_vals = [ms(r, "meanMs") for r in group if ms(r, "meanMs") is not None]
        mspt_mean = weighted_avg((ms(r, "meanMs"), samples_of(r)) for r in group)
        base_mean = weighted_avg((ms(r, "meanMs"), samples_of(r)) for r in base_runs)
        delta = (mspt_mean - base_mean) if mspt_mean is not None and base_mean is not None else None
        mspt_p95 = avg(ms(r, "p95Ms") for r in group)
        spread = (max(mean_mspt_vals) - min(mean_mspt_vals)) if len(mean_mspt_vals) > 1 else 0.0

        heap_mean = avg((r.get("heap") or {}).get("usedAfterGcMb") for r in group)
        base_heap_mean = avg((r.get("heap") or {}).get("usedAfterGcMb") for r in base_runs)

        subfin = pool_latency(group, "submitToFinishMs")
        inf = pool_latency(group, "inferenceMs")

        rows.append({
            "name": name,
            "n": len(group),
            "bees": key[0],
            "layout": key[1],
            "players": key[2],
            "model": key[3],
            "jfr": key[4],
            "msptMean": mspt_mean,
            "msptSpread": spread,
            "msptP95": mspt_p95,
            "baseMean": base_mean,
            "baseN": len(base_runs),
            "delta": delta,
            "heap": heap_mean,
            "baseHeap": base_heap_mean,
            "obs": weighted_avg(((r.get("rates") or {}).get("observationsPerSec"), window_of(r)) for r in group),
            "submitted": weighted_avg(((r.get("rates") or {}).get("submittedPerSec"), window_of(r)) for r in group),
            "finished": weighted_avg(((r.get("rates") or {}).get("finishedPerSec"), window_of(r)) for r in group),
            "bubbles": weighted_avg(((r.get("rates") or {}).get("bubblesPerSec"), window_of(r)) for r in group),
            "directives": weighted_avg(((r.get("rates") or {}).get("directivesPerSec"), window_of(r)) for r in group),
            "subFinishN": subfin["n"],
            "subFinishMean": subfin["meanMs"],
            "subFinishP95": subfin["p95Mean"],
            "subFinishP95Min": subfin["p95Min"],
            "subFinishP95Max": subfin["p95Max"],
            "inferenceN": inf["n"],
            "inferenceMean": inf["meanMs"],
            "inferenceP95": inf["p95Mean"],
            "inferenceP95Min": inf["p95Min"],
            "inferenceP95Max": inf["p95Max"],
            "pending": avg((r.get("state") or {}).get("avgPending") for r in group),
            "pendingExpired": avg((r.get("state") or {}).get("avgPendingExpired") for r in group),
            "inFlight": avg((r.get("state") or {}).get("avgInFlight") for r in group),
            "tracking": avg((r.get("world") or {}).get("playersTrackingFirstBee") for r in group),
        })

    rows.sort(key=lambda r: (r["layout"], r["bees"], r["players"], r["model"], r["jfr"], r["name"]))
    return rows, warnings


def _fmt(value, digits=1, signed=False):
    if value is None:
        return "-"
    prefix = "+" if signed else ""
    return f"{value:{prefix}.{digits}f}"


def _fmt_p95(mean_val, min_val, max_val, digits=0):
    if mean_val is None:
        return "-"
    if min_val is not None and max_val is not None and round(min_val, digits) != round(max_val, digits):
        return f"{mean_val:.{digits}f} ({min_val:.{digits}f}-{max_val:.{digits}f})"
    return f"{mean_val:.{digits}f}"


def format_report(results_dir, valid_runs, excluded, rows, warnings):
    lines = ["# Beeings load-test results", ""]
    windows = sorted({r.get("windowSeconds") for r in valid_runs if r.get("windowSeconds") is not None})
    window_note = (
        f"{windows[0]} s window"
        if len(windows) == 1
        else f"mixed windows: {', '.join(f'{w} s' for w in windows)}"
        if windows
        else "unknown window"
    )
    prov_parts = []
    for label, field in (("loader", "loader"), ("mc", "mcVersion"), ("commit", "gitCommit")):
        vals = _distinct_known(valid_runs, field)
        if vals:
            prov_parts.append(f"{label}={','.join(str(v) for v in vals)}")
    prov_suffix = f"; {', '.join(prov_parts)}" if prov_parts else ""
    try:
        display_dir = results_dir.resolve().relative_to(pathlib.Path(__file__).resolve().parent.parent)
    except ValueError:
        display_dir = results_dir
    lines.append(f"{len(valid_runs)} valid runs aggregated from `{display_dir}` ({window_note}{prov_suffix}).")
    if excluded:
        lines.append(f"Excluded {len(excluded)} invalid/incomplete run(s): " +
                     ", ".join(f"`{fname}` ({'; '.join(errs)})" for fname, errs in excluded))
    if warnings:
        lines.append("")
        lines.append("Provenance warnings:")
        for w in warnings:
            lines.append(f"- {w}")
    lines.append("")
    lines.append(
        "| scenario | bees | layout | players | model | MSPT mean | base MSPT | Δ MSPT | MSPT p95 "
        "| spread | heap MB (Δ) | obs/s | submit/s | finish/s | bubbles/s | directives/s "
        "| submit→finish p95 ms | inference mean/p95 ms | avg pending (expired) |"
    )
    lines.append("|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|")
    for r in rows:
        heap_delta = (r["heap"] - r["baseHeap"]) if (r["heap"] is not None and r["baseHeap"] is not None) else None
        subfin_str = _fmt_p95(r["subFinishP95"], r["subFinishP95Min"], r["subFinishP95Max"], digits=0)
        inf_p95_str = _fmt_p95(r["inferenceP95"], r["inferenceP95Min"], r["inferenceP95Max"], digits=1)
        lines.append(
            f"| {r['name']} | {r['bees']} | {r['layout']} | {r['players']} | {r['model']} "
            f"| {_fmt(r['msptMean'], 2)} | {_fmt(r['baseMean'], 2)} | {_fmt(r['delta'], 2, signed=True)} "
            f"| {_fmt(r['msptP95'], 2)} | {_fmt(r['msptSpread'], 2)} ({r['n']}x) "
            f"| {_fmt(r['heap'], 0)} ({_fmt(heap_delta, 0, signed=True)}) "
            f"| {_fmt(r['obs'], 0)} | {_fmt(r['submitted'], 1)} | {_fmt(r['finished'], 1)} "
            f"| {_fmt(r['bubbles'], 1)} | {_fmt(r['directives'], 1)} | {subfin_str} "
            f"| {_fmt(r['inferenceMean'], 1)}/{inf_p95_str} "
            f"| {_fmt(r['pending'], 1)} ({_fmt(r['pendingExpired'], 1)}) |"
        )
    return "\n".join(lines)


def main(argv=None):
    parser = argparse.ArgumentParser(description="Aggregate Beeings load-test results.")
    parser.add_argument(
        "--results-dir",
        type=pathlib.Path,
        default=pathlib.Path(__file__).parent / "results",
        help="Directory containing load-test *.json files",
    )
    parser.add_argument(
        "--strict",
        action="store_true",
        help="Exit non-zero if any run is invalid/incomplete or provenance mismatches are detected",
    )
    args = parser.parse_args(argv)

    valid_runs, excluded = load_runs(args.results_dir)
    for fname, errs in excluded:
        print(f"excluding {fname}: {'; '.join(errs)}", file=sys.stderr)

    if not valid_runs:
        print("no valid results found", file=sys.stderr)
        return 1 if (args.strict or excluded) else 0

    rows, warnings = aggregate_runs(valid_runs)
    for w in warnings:
        print(f"warning: {w}", file=sys.stderr)

    print(format_report(args.results_dir, valid_runs, excluded, rows, warnings))

    if args.strict and (excluded or warnings):
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
