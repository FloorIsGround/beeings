#!/usr/bin/env python3
"""Unit tests for loadtest/aggregate.py validation, provenance checks, and repeat pooling."""
import json
import pathlib
import sys
import tempfile
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).parent))
import aggregate  # noqa: E402


def make_run(
    name,
    *,
    reason="done",
    bees=200,
    layout="dense",
    players=2,
    model="12m",
    enabled=True,
    jfr=False,
    loader="fabric",
    mc_version="1.21.11",
    git_commit="abc123def456",
    config_hash="hash1",
    window_seconds=60,
    samples=1200,
    expected_samples=1200,
    mspt_mean=2.5,
    mspt_p95=4.0,
    heap_mb=300.0,
    obs_per_sec=400.0,
    submitted_per_sec=1.5,
    finished_per_sec=1.5,
    bubbles_per_sec=1.5,
    directives_per_sec=0.2,
    inf_n=80,
    inf_mean=70.0,
    inf_sum=None,
    inf_p95=90.0,
    inf_max=110.0,
    sub_n=80,
    sub_mean=100.0,
    sub_sum=None,
    sub_p95=150.0,
    sub_max=180.0,
    avg_pending=4.0,
    avg_expired=0.0,
):
    return {
        "name": name,
        "reason": reason,
        "bees": bees,
        "layout": layout,
        "players": players,
        "model": model,
        "jfr": jfr,
        "jfrEnabled": jfr,
        "loader": loader,
        "mcVersion": mc_version,
        "gitCommit": git_commit,
        "configHash": config_hash,
        "config": {"enabled": enabled, "model": model},
        "windowSeconds": window_seconds,
        "windowTicks": window_seconds * 20,
        "completedWindowTicks": window_seconds * 20,
        "completedSamples": samples,
        "expectedSamples": expected_samples,
        "world": {"beesAlive": bees, "playersTrackingFirstBee": players},
        "mspt": {"samples": samples, "meanMs": mspt_mean, "p95Ms": mspt_p95},
        "rates": {
            "observationsPerSec": obs_per_sec,
            "submittedPerSec": submitted_per_sec,
            "finishedPerSec": finished_per_sec,
            "bubblesPerSec": bubbles_per_sec,
            "directivesPerSec": directives_per_sec,
        },
        "latency": {
            "inferenceMs": {
                "n": inf_n,
                "sumMs": inf_sum if inf_sum is not None else round(inf_n * inf_mean),
                "meanMs": inf_mean,
                "p95Ms": inf_p95,
                "maxMs": inf_max,
            },
            "submitToFinishMs": {
                "n": sub_n,
                "sumMs": sub_sum if sub_sum is not None else round(sub_n * sub_mean),
                "meanMs": sub_mean,
                "p95Ms": sub_p95,
                "maxMs": sub_max,
            },
        },
        "state": {
            "avgPending": avg_pending,
            "avgPendingExpired": avg_expired,
            "avgInFlight": 0.1,
        },
        "heap": {"usedAfterGcMb": heap_mb, "committedMb": 512.0},
    }


class AggregateTest(unittest.TestCase):
    def test_pools_all_repeats_instead_of_first_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            # Base runs with different heap and MSPT across repeats
            (root / "dense200-base.json").write_text(
                json.dumps(make_run("dense200-base", enabled=False, model="stub", mspt_mean=2.0, heap_mb=200.0))
            )
            (root / "dense200-base-r2.json").write_text(
                json.dumps(make_run("dense200-base-r2", enabled=False, model="stub", mspt_mean=2.4, heap_mb=220.0))
            )
            # Scenario repeats with unequal inference call counts (100 vs 20) to verify call-weighted mean
            (root / "dense200-12m.json").write_text(
                json.dumps(
                    make_run(
                        "dense200-12m",
                        mspt_mean=2.6,
                        heap_mb=300.0,
                        obs_per_sec=380.0,
                        inf_n=100,
                        inf_mean=60.0,
                        inf_sum=6000,
                        inf_p95=80.0,
                        sub_n=100,
                        sub_mean=120.0,
                        sub_sum=12000,
                        sub_p95=150.0,
                        avg_pending=2.0,
                    )
                )
            )
            (root / "dense200-12m-r2.json").write_text(
                json.dumps(
                    make_run(
                        "dense200-12m-r2",
                        mspt_mean=3.0,
                        heap_mb=340.0,
                        obs_per_sec=420.0,
                        inf_n=20,
                        inf_mean=120.0,
                        inf_sum=2400,
                        inf_p95=140.0,
                        sub_n=20,
                        sub_mean=180.0,
                        sub_sum=3600,
                        sub_p95=210.0,
                        avg_pending=6.0,
                    )
                )
            )

            valid, excluded = aggregate.load_runs(root)
            self.assertEqual(len(excluded), 0)
            rows, warnings = aggregate.aggregate_runs(valid)
            self.assertEqual(warnings, [])
            self.assertEqual(len(rows), 1)
            row = rows[0]

            self.assertEqual(row["n"], 2)
            self.assertAlmostEqual(row["msptMean"], 2.8)
            self.assertAlmostEqual(row["baseMean"], 2.2)
            self.assertAlmostEqual(row["delta"], 0.6)
            self.assertAlmostEqual(row["heap"], 320.0)
            self.assertAlmostEqual(row["baseHeap"], 210.0)
            self.assertAlmostEqual(row["obs"], 400.0)
            self.assertAlmostEqual(row["pending"], 4.0)
            # Call-weighted inference mean: (6000 + 2400) / (100 + 20) = 70.0 (NOT 120.0 from lexical first -r2!)
            self.assertEqual(row["inferenceN"], 120)
            self.assertAlmostEqual(row["inferenceMean"], 70.0)
            self.assertAlmostEqual(row["inferenceP95Min"], 80.0)
            self.assertAlmostEqual(row["inferenceP95Max"], 140.0)
            self.assertAlmostEqual(row["subFinishP95"], 180.0)
            self.assertAlmostEqual(row["subFinishP95Min"], 150.0)
            self.assertAlmostEqual(row["subFinishP95Max"], 210.0)

    def test_excludes_incomplete_and_failed_runs(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            (root / "dense200-12m.json").write_text(json.dumps(make_run("dense200-12m", reason="done")))
            (root / "dense200-12m-r2.json").write_text(
                json.dumps(make_run("dense200-12m-r2", reason="setup-failed"))
            )
            (root / "dense200-12m-r3.json").write_text(
                json.dumps(make_run("dense200-12m-r3", samples=400, expected_samples=1200))
            )

            valid, excluded = aggregate.load_runs(root)
            self.assertEqual(len(valid), 1)
            self.assertEqual(len(excluded), 2)
            self.assertEqual(aggregate.main(["--results-dir", str(root), "--strict"]), 1)

    def test_detects_jfr_and_provenance_mismatches(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            # JFR baseline must NOT pair with non-JFR scenario
            (root / "dense200-base-prof.json").write_text(
                json.dumps(make_run("dense200-base-prof", enabled=False, model="stub", jfr=True, mspt_mean=3.0))
            )
            (root / "dense200-12m.json").write_text(
                json.dumps(make_run("dense200-12m", jfr=False, git_commit="aaa111", window_seconds=60))
            )
            (root / "dense200-12m-r2.json").write_text(
                json.dumps(make_run("dense200-12m-r2", jfr=False, git_commit="bbb222", window_seconds=20))
            )

            valid, excluded = aggregate.load_runs(root)
            self.assertEqual(excluded, [])
            rows, warnings = aggregate.aggregate_runs(valid)
            self.assertEqual(len(rows), 1)
            # No non-JFR baseline present -> baseMean must be None (never paired with JFR baseline)
            self.assertIsNone(rows[0]["baseMean"])
            self.assertTrue(any("gitCommit" in w for w in warnings))
            self.assertTrue(any("windowSeconds" in w for w in warnings))
            self.assertEqual(aggregate.main(["--results-dir", str(root), "--strict"]), 1)

    def test_legacy_json_without_provenance_aggregates_cleanly(self):
        # Verify backwards compatibility with committed historical JSON files.
        fabric_dir = pathlib.Path(__file__).parent / "results" / "fabric"
        valid, excluded = aggregate.load_runs(fabric_dir)
        self.assertGreaterEqual(len(valid), 4)
        self.assertEqual(excluded, [])
        rows, warnings = aggregate.aggregate_runs(valid)
        self.assertEqual(warnings, [])
        self.assertGreaterEqual(len(rows), 2)


if __name__ == "__main__":
    unittest.main()
