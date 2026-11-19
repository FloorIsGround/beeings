#!/usr/bin/env python3
"""Aggregate Beeings load-test results (loadtest/results/*.json) into a markdown report.

Usage: python3 loadtest/aggregate.py [--results-dir loadtest/results]
"""
import json
import pathlib
import re
import sys
from collections import defaultdict

RESULTS = pathlib.Path(sys.argv[sys.argv.index("--results-dir") + 1]
                       if "--results-dir" in sys.argv else
                       (pathlib.Path(__file__).parent / "results"))


def load():
    runs = []
    for path in sorted(RESULTS.glob("*.json")):
        if path.name.endswith(".runlog.json"):
            continue
        try:
            data = json.loads(path.read_text())
        except Exception as e:  # noqa: BLE001
            print(f"skipping {path}: {e}", file=sys.stderr)
            continue
        data["_file"] = path.name
        runs.append(data)
    return runs


def group_key(run):
    # Baselines are mod-disabled runs: identical regardless of model, so the model is
    # deliberately excluded when pairing a scenario with its baseline.
    bees = run.get("bees", 0)
    layout = run.get("layout", "dense")
    players = run.get("players", 0)
    return bees, layout, players


def scenario_key(run):
    return (*group_key(run), run.get("model", "stub"))


def strip_repeat(name):
    return re.sub(r"-r\d+$", "", name)


def main():
    runs = load()
    if not runs:
        print("no results found")
        return

    # scenario (enabled=true) runs, grouped over repeats
    scenarios = defaultdict(list)
    baselines = defaultdict(list)
    for run in runs:
        name = strip_repeat(run["_file"].replace(".json", ""))
        is_base = bool(re.search(r"-base(-p\d+|-r\d+)?(-|$)", name))
        if is_base:
            baselines[group_key(run)].append(run)
        else:
            scenarios[name].append(run)

    def ms(run, field):
        return (run.get("mspt") or {}).get(field)

    def avg(values):
        values = [v for v in values if v is not None]
        return sum(values) / len(values) if values else None

    rows = []
    for name, group in scenarios.items():
        first = group[0]
        key = scenario_key(first)
        base_runs = baselines.get(group_key(first), [])
        base = base_runs[0] if base_runs else None
        base_mean = avg(ms(r, "meanMs") for r in base_runs)
        mean_mspt = [ms(r, "meanMs") for r in group if ms(r, "meanMs") is not None]
        p95 = [ms(r, "p95Ms") for r in group if ms(r, "p95Ms") is not None]
        # Repeats (-rN) are averaged, scenario and baseline alike.
        delta = (avg(mean_mspt) - base_mean) if mean_mspt and base_mean is not None else None
        counters = first.get("counters", {})
        rates = first.get("rates", {})
        latency = first.get("latency", {})
        subfin = latency.get("submitToFinishMs", {})
        inf = latency.get("inferenceMs", {})
        state = first.get("state", {})
        heap = first.get("heap", {})
        n = len(group)
        spread = (max(mean_mspt) - min(mean_mspt)) if len(mean_mspt) > 1 else 0
        rows.append({
            "name": name, "n": n,
            "bees": key[0], "layout": key[1], "players": key[2], "model": key[3],
            "msptMean": avg(mean_mspt),
            "msptSpread": spread,
            "msptP95": avg(p95),
            "baseMean": base_mean,
            "baseN": len(base_runs),
            "delta": delta,
            "heap": heap.get("usedAfterGcMb"),
            "baseHeap": (base or {}).get("heap", {}).get("usedAfterGcMb"),
            "obs": rates.get("observationsPerSec"),
            "submitted": rates.get("submittedPerSec"),
            "finished": rates.get("finishedPerSec"),
            "bubbles": rates.get("bubblesPerSec"),
            "directives": rates.get("directivesPerSec"),
            "subFinishP95": subfin.get("p95Ms"),
            "inferenceMean": inf.get("meanMs"),
            "inferenceP95": inf.get("p95Ms"),
            "pending": state.get("avgPending"),
            "pendingExpired": state.get("avgPendingExpired"),
            "inFlight": state.get("avgInFlight"),
            "tracking": (first.get("world") or {}).get("playersTrackingFirstBee"),
        })

    rows.sort(key=lambda r: (r["layout"], r["bees"], r["players"], r["model"]))

    def f(value, digits=1, suffix=""):
        return "-" if value is None else f"{value:.{digits}f}{suffix}"

    print("# Beeings load-test results\n")
    print(f"{len(runs)} runs aggregated from `{RESULTS}` (60 s window after 20 s warm-up "
          "unless noted).\n")
    print("| scenario | bees | layout | players | model | MSPT mean | base MSPT | Δ MSPT | MSPT p95 | spread(3 runs) | heap MB (Δ) | obs/s | submit/s | finish/s | bubbles/s | directives/s | submit→finish p95 ms | inference mean/p95 ms | avg pending (expired) |")
    print("|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|")
    for r in rows:
        heap_delta = None
        if r["heap"] is not None and r["baseHeap"] is not None:
            heap_delta = r["heap"] - r["baseHeap"]
        print(f"| {r['name']} | {r['bees']} | {r['layout']} | {r['players']} | {r['model']} "
              f"| {f(r['msptMean'], 2)} | {f(r['baseMean'], 2)} | {f(r['delta'], 2)} | {f(r['msptP95'], 2)} "
              f"| {f(r['msptSpread'], 2)} ({r['n']}x) "
              f"| {f(r['heap'], 0)} ({f(heap_delta, 0, '+')}) "
              f"| {f(r['obs'], 0)} | {f(r['submitted'], 1)} | {f(r['finished'], 1)} | {f(r['bubbles'], 1)} "
              f"| {f(r['directives'], 1)} | {f(r['subFinishP95'], 0)} "
              f"| {f(r['inferenceMean'], 1)}/{f(r['inferenceP95'], 1)} "
              f"| {f(r['pending'], 1)} ({f(r['pendingExpired'], 1)}) |")


if __name__ == "__main__":
    main()
