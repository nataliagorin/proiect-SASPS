"""Tests for plot_m2.py and code_metrics.py:  .venv/bin/python -m unittest discover -s analysis -v"""

import sys
import tempfile
import unittest
from pathlib import Path

import numpy as np
import pandas as pd

sys.path.insert(0, str(Path(__file__).resolve().parent))
import code_metrics  # noqa: E402
import plot_m2  # noqa: E402
from test_plot_m1 import COLUMNS  # noqa: E402


def write_run(results, rows, variant, scenario="baseline", rate=0.0, threads=8, rep=1, pool=10, latencies=None,
              money_lost=0.0, tps=100.0, lock_hold=None):
    run_id = f"c-{variant}-{scenario}-f{rate:.2f}-t{threads}-p{pool}-rep{rep}"
    latencies = np.arange(1, 101, dtype=float) if latencies is None else np.asarray(latencies, dtype=float)
    raw = results / "raw"
    raw.mkdir(parents=True, exist_ok=True)
    pd.DataFrame({"thread": 0, "sequence": range(latencies.size), "outcome": "COMPLETED",
                  "latency_ms": latencies}).to_csv(raw / f"{run_id}.csv", index=False)
    pd.DataFrame({"window_ms": np.arange(1, 21, dtype=float)}).to_csv(raw / f"{run_id}-windows.csv", index=False)
    pd.DataFrame({"elapsed_ms": [0, 1000, 2000, 3000], "total_money": [200000, 199900, 199950, 200000],
                  "inflight_money": [0, 100, 50, 0]}).to_csv(raw / f"{run_id}-inflight.csv", index=False)
    if scenario == "outage":
        pd.DataFrame({"elapsed_ms": [500, 1500], "event": ["outage_start beta_bank", "outage_end beta_bank"]}).to_csv(
            raw / f"{run_id}-events.csv", index=False)
    n = latencies.size
    rows.append({
        "run_id": run_id, "git_sha": "abc", "timestamp": "2026-12-13T10:00:00Z", "variant": variant,
        "scenario": scenario, "repetition": rep, "seed": 42, "failure_rate": rate, "threads": threads,
        "pool_size": pool, "transfers": n, "completed": n - 10, "rejected_insufficient": 0, "rejected_fraud": 0,
        "failed_technical": 0, "compensated": 10, "pending_left": 0, "money_before": 200000,
        "money_after": 200000 - money_lost, "money_lost": money_lost, "inflight_mean_ms": 5.0,
        "inflight_p95_ms": 9.0, "inflight_max_money": 100, "latency_mean_ms": latencies.mean(),
        "latency_p50_ms": np.percentile(latencies, 50), "latency_p95_ms": np.percentile(latencies, 95),
        "latency_p99_ms": np.percentile(latencies, 99), "duration_s": 1.0, "throughput_tps": tps,
        "lock_hold_mean_ms": lock_hold, "lock_hold_p95_ms": lock_hold})
    return run_id


class PlotM2Test(unittest.TestCase):

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.results = Path(self.directory.name)

    def tearDown(self):
        self.directory.cleanup()

    def write_csv(self, rows):
        pd.DataFrame(rows, columns=COLUMNS + ["lock_hold_mean_ms", "lock_hold_p95_ms"]).to_csv(
            self.results / "runs.csv", index=False)

    def test_writes_every_chart_and_a_summary_per_variant(self):
        rows = []
        for variant in ("V1", "V2", "V4"):
            hold = 3.0 if variant == "V4" else None
            for rate in (0.0, 0.1, 0.2):
                for threads in (1, 8):
                    write_run(self.results, rows, variant, rate=rate, threads=threads, lock_hold=hold)
            write_run(self.results, rows, variant, scenario="contention", threads=8)
            write_run(self.results, rows, variant, scenario="outage")
            write_run(self.results, rows, variant, scenario="latency200")
            for pool in (5, 10):
                write_run(self.results, rows, variant, scenario="pool", pool=pool)
        self.write_csv(rows)
        pd.DataFrame({"run_id": ["r1", "r2"], "variant": ["V1", "V2"], "pending_at_start": [3, 4],
                      "money_missing_at_start": [25.0, 30.0], "time_to_consistency_ms": [6000, 7000],
                      "money_lost": [0.0, 0.0], "pending_left": [0, 0]}).to_csv(
            self.results / "recovery.csv", index=False)

        self.assertEqual(plot_m2.main(["--results", str(self.results)]), 0)

        for name in ("g1_inconsistency_window", "g2_latency", "g3_throughput", "g5_outcomes", "g6_heatmap",
                     "g7_outage_timeline", "g7_crash_recovery", "g8_pool", "contention", "latency_sensitivity"):
            self.assertTrue((self.results / "plots" / f"{name}.png").stat().st_size > 0, name)
        summary = (self.results / "summary.md").read_text()
        self.assertIn("| baseline | V4 | 10% | 8 | 10 | 1 |", summary)
        self.assertIn("| 3.0 |", summary)  # V4 lock hold p95
        self.assertIn("## Recovery after kill -9", summary)

    def test_percentiles_never_mix_variants(self):
        rows = []
        write_run(self.results, rows, "V1", latencies=np.arange(1, 101))
        write_run(self.results, rows, "V2", latencies=np.arange(1001, 1101))
        self.write_csv(rows)

        summary = plot_m2.summary_table(plot_m2.load_runs(self.results), self.results)

        self.assertIn("| baseline | V1 | 0% | 8 | 10 | 1 | 90.0% | 10.0% | 0 | 19.1 |  | 50.5 |", summary)
        self.assertIn("| baseline | V2 | 0% | 8 | 10 | 1 | 90.0% | 10.0% | 0 | 19.1 |  | 1050.5 |", summary)

    def test_runs_that_break_the_gate_are_left_out(self):
        rows = []
        write_run(self.results, rows, "V1")
        lost = write_run(self.results, rows, "V3", money_lost=12.5)
        self.write_csv(rows)

        summary = plot_m2.summary_table(plot_m2.load_runs(self.results), self.results)

        self.assertNotIn("| baseline | V3 |", summary)
        self.assertIn(f"`{lost}`: money_lost=12.5", summary)

    def test_variants_keep_their_colour(self):
        self.assertEqual(plot_m2.color("V3"), plot_m2.CATEGORICAL[2])
        self.assertEqual(plot_m2.variants_in(pd.DataFrame({"variant": ["V4", "V1", "V2"]})), ["V1", "V2", "V4"])


class CodeMetricsTest(unittest.TestCase):

    SOURCE = """package ro.saga.transfer.plain;

/** A comment with if and && that must not count. */
public class Sample implements Helper {
    private record Point(int x, int y) { }

    // if (commented) { }
    public Sample() {
    }

    int decide(int a, int b) {
        if (a > 0 && b > 0) {
            return 1;
        }
        for (int i = 0; i < a; i++) {
            switch (i) {
                case 1 -> b++;
                default -> b--;
            }
        }
        String text = "if && ||";
        return a > b ? a : b;
    }
}
"""

    def test_measures_a_small_source_tree(self):
        with tempfile.TemporaryDirectory() as directory:
            src = Path(directory) / "src"
            package = src / "ro/saga/transfer/plain"
            package.mkdir(parents=True)
            (package / "Sample.java").write_text(self.SOURCE)
            (src / "ro/saga/transfer/Helper.java").write_text("package ro.saga.transfer;\npublic interface Helper { }\n")
            results = Path(directory) / "out"

            self.assertEqual(code_metrics.main(["--results", str(results), "--src", str(src)]), 0)

            row = pd.read_csv(results / "metrics.csv").iloc[0]
            self.assertEqual(row["variant"], "V1")
            self.assertEqual(row["classes"], 2)  # Sample + Point
            self.assertEqual(row["methods"], 2)  # constructor + decide
            self.assertEqual(row["cc_max"], 6)  # 1 + if + && + for + case + ternary
            self.assertEqual(row["cbo_mean"], 1)  # Helper
            self.assertEqual(row["loc"], 19)  # comments and blank lines left out
            self.assertTrue((results / "plots" / "g9_code_metrics.png").exists())


if __name__ == "__main__":
    unittest.main()
