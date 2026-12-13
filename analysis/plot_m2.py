#!/usr/bin/env python3
"""M2 charts, one series per variant, from the output of scripts/run-m2.sh.

    .venv/bin/python analysis/plot_m2.py [--results results/m2] [--out results/m2/plots] [--threads 8] [--rate 0.1]

Same statistics as plot_m1.py (imported from it): runs that broke the acceptance gate are left out, means get a
95% Student-t interval across repetitions, percentiles are computed on the merged raw values of all repetitions
of ONE variant, never across variants. Every variant keeps the same colour in every chart.

Charts (results/m2/plots/, SVG + PNG):
  G1 inconsistency window vs failure rate (+ V4 lock hold time)   G2 latency p50/p95/p99
  G3 throughput vs threads (0% and 20% failures)                  G5 outcomes, stacked
  G6 throughput heatmap, threads x failure rate                   G7 outage timeline + crash recovery time
  G8 throughput vs pool size                                      contention (H4) and latency sensitivity
and summary.md, the table view of the same numbers.
"""

from __future__ import annotations

import argparse
import math
import sys
from pathlib import Path

import matplotlib.pyplot as plt
import numpy as np
import pandas as pd

sys.path.insert(0, str(Path(__file__).resolve().parent))
from plot_m1 import (CATEGORICAL, GRID, ORDINAL_RAMP, TEXT_SECONDARY, apply_style, bootstrap_ci,  # noqa: E402
                     mean_ci, merged_percentile, percent, raw_inflight, raw_latencies, raw_windows, save)

VARIANTS = ["V1", "V2", "V3", "V4"]
NAMES = {"V1": "V1 Plain", "V2": "V2 Orchestrated", "V3": "V3 Choreographed", "V4": "V4 2PC"}
OUTCOMES = [("completed", "Completed"), ("compensated", "Compensated"), ("rejected_fraud", "Rejected (fraud)"),
            ("rejected_insufficient", "Rejected (funds)"), ("failed_technical", "Failed (technical)")]


def color(variant: str) -> str:
    return CATEGORICAL[VARIANTS.index(variant) % len(CATEGORICAL)] if variant in VARIANTS else TEXT_SECONDARY


# --- Data ----------------------------------------------------------------------------------------------------------

def load_runs(results: Path) -> pd.DataFrame:
    runs = pd.read_csv(results / "runs.csv")
    runs["gate_ok"] = (runs["money_lost"] == 0) & (runs["pending_left"] == 0)
    for column in ("lock_hold_mean_ms", "lock_hold_p95_ms"):
        if column not in runs:
            runs[column] = np.nan
    return runs


def variants_in(frame: pd.DataFrame) -> list[str]:
    present = set(frame["variant"])
    return [v for v in VARIANTS if v in present] + sorted(present - set(VARIANTS))


def ok(runs: pd.DataFrame, scenario: str) -> pd.DataFrame:
    return runs[(runs["scenario"] == scenario) & runs["gate_ok"]]


def nearest(values, wanted):
    values = sorted(set(values))
    return min(values, key=lambda v: abs(v - wanted)) if values else None


def merged(results: Path, run_ids, reader) -> np.ndarray:
    arrays = [a for a in (reader(results, r) for r in run_ids) if a is not None and len(a)]
    return np.concatenate(arrays) if arrays else np.array([])


def raw_events(results: Path, run_id: str) -> pd.DataFrame:
    path = results / "raw" / f"{run_id}-events.csv"
    return pd.read_csv(path) if path.exists() else pd.DataFrame(columns=["elapsed_ms", "event"])


# --- Charts --------------------------------------------------------------------------------------------------------

def plot_g1(runs, results, out, threads):
    base = ok(runs, "baseline")
    if base.empty:
        return []
    threads = nearest(base["threads"], threads)
    base = base[base["threads"] == threads]
    fig, (ax_mean, ax_p95) = plt.subplots(1, 2, figsize=(11, 4.2))
    for v in variants_in(base):
        rows = base[base["variant"] == v].groupby("failure_rate")
        rates = [r * 100 for r, _ in rows]
        means = [mean_ci(g["inflight_mean_ms"]) for _, g in rows]
        p95 = [merged_percentile([merged(results, g["run_id"], raw_windows)], 95) for _, g in rows]
        ax_mean.errorbar(rates, [m for m, _ in means], yerr=[h for _, h in means], color=color(v), marker="o",
                         capsize=3, label=NAMES.get(v, v))
        ax_p95.plot(rates, p95, color=color(v), marker="o", label=NAMES.get(v, v))
        if v == "V4" and rows.ngroups:
            hold = [g["lock_hold_p95_ms"].mean() for _, g in rows]
            ax_p95.plot(rates, hold, color=color(v), marker="s", linestyle="--", label="V4 lock hold (p95)")
    ax_mean.set_title(f"G1 · Inconsistency window, mean · {threads} threads")
    ax_p95.set_title("G1 · Inconsistency window, p95")
    for ax in (ax_mean, ax_p95):
        ax.set_xlabel("Injected failure rate (%)")
        ax.set_ylabel("finalized_at − created_at (ms)")
        ax.set_ylim(bottom=0)
    ax_p95.legend(loc="upper left")
    return save(fig, out, "g1_inconsistency_window")


def plot_g2(runs, results, out, threads, rate):
    base = ok(runs, "baseline")
    if base.empty:
        return []
    threads = nearest(base["threads"], threads)
    rate = nearest(base["failure_rate"], rate)
    base = base[(base["threads"] == threads) & (base["failure_rate"] == rate)]
    stats = [("p50", 50), ("p95", 95), ("p99", 99)]
    variants = variants_in(base)
    fig, ax = plt.subplots(figsize=(9, 4.2))
    width = 0.8 / len(variants)
    x = np.arange(len(stats))
    for i, v in enumerate(variants):
        values = merged(results, base[base["variant"] == v]["run_id"], raw_latencies)
        heights = [np.percentile(values, q) for _, q in stats]
        cis = [bootstrap_ci(values, lambda a, q=q: np.percentile(a, q)) for _, q in stats]
        yerr = np.array([[h - lo, hi - h] if not math.isnan(lo) else [0, 0] for h, (lo, hi) in zip(heights, cis)]).T
        ax.bar(x + (i - (len(variants) - 1) / 2) * width, heights, width, yerr=yerr, capsize=2, color=color(v),
               edgecolor="white", linewidth=1, label=NAMES.get(v, v), error_kw={"ecolor": TEXT_SECONDARY, "lw": 1})
    ax.set_xticks(x, [s for s, _ in stats])
    ax.set_ylabel("Latency per transfer (ms)")
    ax.set_title(f"G2 · Latency by variant · {percent(rate)} failures, {threads} threads")
    ax.legend(ncols=len(variants), loc="upper left")
    return save(fig, out, "g2_latency")


def plot_g3(runs, out):
    base = ok(runs, "baseline")
    if base.empty:
        return []
    rates = sorted(base["failure_rate"].unique())
    panels = [rates[0]] + ([nearest(rates, 0.2)] if len(rates) > 1 else [])
    fig, axes = plt.subplots(1, len(panels), figsize=(5.5 * len(panels), 4.2), squeeze=False, sharey=True)
    for ax, rate in zip(axes[0], panels):
        sub = base[base["failure_rate"] == rate]
        for v in variants_in(sub):
            points = [(t, *mean_ci(g["throughput_tps"])) for t, g in sub[sub["variant"] == v].groupby("threads")]
            t, m, h = zip(*points)
            ax.errorbar(t, m, yerr=h, color=color(v), marker="o", capsize=3, label=NAMES.get(v, v))
        ax.set_xscale("log", base=2)
        ticks = sorted(sub["threads"].unique())
        ax.set_xticks(ticks, [str(t) for t in ticks])
        ax.minorticks_off()
        ax.set_ylim(bottom=0)
        ax.set_xlabel("Client threads")
        ax.set_title(f"G3 · Throughput · {percent(rate)} failures")
    axes[0][0].set_ylabel("Throughput (transfers/s)")
    axes[0][0].legend(loc="upper left")
    return save(fig, out, "g3_throughput")


def plot_g5(runs, out, threads):
    base = ok(runs, "baseline")
    if base.empty:
        return []
    threads = nearest(base["threads"], threads)
    base = base[base["threads"] == threads]
    variants = variants_in(base)
    fig, axes = plt.subplots(1, len(variants), figsize=(3.2 * len(variants), 4), sharey=True, squeeze=False)
    shades = [CATEGORICAL[0], CATEGORICAL[1], CATEGORICAL[2], CATEGORICAL[3], TEXT_SECONDARY]
    for ax, v in zip(axes[0], variants):
        sub = base[base["variant"] == v].groupby("failure_rate")[[c for c, _ in OUTCOMES] + ["transfers"]].sum()
        bottom = np.zeros(len(sub))
        labels = [percent(r) for r in sub.index]
        for (col, name), shade in zip(OUTCOMES, shades):
            share = (sub[col] / sub["transfers"] * 100).to_numpy()
            ax.bar(labels, share, bottom=bottom, color=shade, edgecolor="white", linewidth=1, label=name)
            bottom += share
        ax.set_title(NAMES.get(v, v))
        ax.set_xlabel("Failure rate")
    axes[0][0].set_ylabel(f"Share of transfers (%) · {threads} threads")
    axes[0][-1].legend(loc="lower right", fontsize=8)
    fig.suptitle("G5 · Outcomes by variant", x=0.01, ha="left", fontweight="bold")
    return save(fig, out, "g5_outcomes")


def plot_g6(runs, out):
    base = ok(runs, "baseline")
    if base.empty:
        return []
    variants = variants_in(base)
    table = base.groupby(["variant", "threads", "failure_rate"])["throughput_tps"].mean()
    vmax = table.max()
    fig, axes = plt.subplots(1, len(variants), figsize=(3.4 * len(variants), 3.6), squeeze=False)
    cmap = plt.matplotlib.colors.LinearSegmentedColormap.from_list("ramp", ["#cde2fb"] + ORDINAL_RAMP)
    for ax, v in zip(axes[0], variants):
        grid = table[v].unstack("failure_rate").sort_index(ascending=False)
        ax.imshow(grid.to_numpy(), cmap=cmap, vmin=0, vmax=vmax, aspect="auto")
        ax.set_xticks(range(grid.shape[1]), [percent(r) for r in grid.columns])
        ax.set_yticks(range(grid.shape[0]), [str(t) for t in grid.index])
        for (i, j), value in np.ndenumerate(grid.to_numpy()):
            if not math.isnan(value):
                ax.text(j, i, f"{value:.0f}", ha="center", va="center", fontsize=8,
                        color="white" if value > vmax * 0.55 else "black")
        ax.set_title(NAMES.get(v, v))
        ax.set_xlabel("Failure rate")
        ax.grid(False)
    axes[0][0].set_ylabel("Client threads")
    fig.suptitle("G6 · Throughput (transfers/s)", x=0.01, ha="left", fontweight="bold")
    return save(fig, out, "g6_heatmap")


def plot_g7(runs, results, out):
    written = []
    outage = runs[runs["scenario"] == "outage"]
    if not outage.empty:
        variants = variants_in(outage)
        fig, axes = plt.subplots(len(variants), 1, figsize=(9, 1.9 * len(variants) + 0.6), sharex=True, squeeze=False)
        for ax, v in zip(axes[:, 0], variants):
            run = outage[outage["variant"] == v].sort_values("repetition").iloc[0]
            samples = raw_inflight(results, run["run_id"])
            events = raw_events(results, run["run_id"])
            start = events[events["event"].str.startswith("outage_start")]["elapsed_ms"]
            end = events[events["event"].str.startswith("outage_end")]["elapsed_ms"]
            if len(start) and len(end):
                ax.axvspan(start.iloc[0] / 1000, end.iloc[0] / 1000, color=GRID, alpha=0.8, lw=0, label="Beta Bank down")
            ax.step(samples["elapsed_ms"] / 1000, samples["inflight_money"], where="post", color=color(v))
            ax.set_ylabel("lei in flight")
            ax.set_title(f"{NAMES.get(v, v)} · {'gate OK' if run['gate_ok'] else 'GATE FAILED'}", fontsize=10)
            ax.set_ylim(bottom=0)
        axes[-1, 0].set_xlabel("Time since the load started (s)")
        axes[0, 0].legend(loc="upper right")
        fig.suptitle("G7 · Money in flight around a 10 s Beta Bank outage", x=0.01, ha="left", fontweight="bold")
        written += save(fig, out, "g7_outage_timeline")
    recovery_file = results / "recovery.csv"
    if recovery_file.exists():
        recovery = pd.read_csv(recovery_file)
        variants = variants_in(recovery)
        fig, ax = plt.subplots(figsize=(7, 3.8))
        for i, v in enumerate(variants):
            times = recovery[recovery["variant"] == v]["time_to_consistency_ms"] / 1000
            m, h = mean_ci(times)
            ax.bar(i, m, yerr=h, color=color(v), capsize=3, edgecolor="white")
            ax.text(i, m, f" {m:.1f} s", ha="center", va="bottom", fontsize=9)
        ax.set_xticks(range(len(variants)), [NAMES.get(v, v) for v in variants])
        ax.set_ylabel("Time to consistency (s)")
        ax.set_title("G7 · Recovery after kill -9")
        written += save(fig, out, "g7_crash_recovery")
    return written


def plot_g8_contention_latency(runs, out):
    written = []
    pool = ok(runs, "pool")
    if not pool.empty:
        fig, axes = plt.subplots(1, 2, figsize=(10, 4), sharey=True)
        for ax, threads in zip(axes, sorted(pool["threads"].unique())[-2:]):
            sub = pool[pool["threads"] == threads]
            for v in variants_in(sub):
                points = [(p, *mean_ci(g["throughput_tps"])) for p, g in sub[sub["variant"] == v].groupby("pool_size")]
                p, m, h = zip(*points)
                ax.errorbar(p, m, yerr=h, color=color(v), marker="o", capsize=3, label=NAMES.get(v, v))
            ax.set_xticks(sorted(sub["pool_size"].unique()))
            ax.set_xlabel("Connections per bank")
            ax.set_title(f"G8 · Throughput vs pool · {threads} threads")
            ax.set_ylim(bottom=0)
        axes[0].set_ylabel("Throughput (transfers/s)")
        axes[0].legend(loc="lower right")
        written += save(fig, out, "g8_pool")
    contention, base = ok(runs, "contention"), ok(runs, "baseline")
    if not contention.empty:
        threads = contention["threads"].max()
        variants = variants_in(contention)
        fig, ax = plt.subplots(figsize=(8, 4))
        for i, v in enumerate(variants):
            for k, (frame, label, alpha) in enumerate([(base, "100 accounts, uniform", 1.0),
                                                       (contention, "10 hot accounts (Zipf)", 0.45)]):
                rows = frame[(frame["variant"] == v) & (frame["threads"] == threads) & (frame["failure_rate"] == 0)]
                m, h = mean_ci(rows["throughput_tps"])
                if not math.isnan(m):
                    ax.bar(i + (k - 0.5) * 0.38, m, 0.36, yerr=h, color=color(v), alpha=alpha, capsize=3,
                           edgecolor="white", label=label if i == 0 else None)
        ax.set_xticks(range(len(variants)), [NAMES.get(v, v) for v in variants])
        ax.set_ylabel("Throughput (transfers/s)")
        ax.set_ylim(bottom=0)
        ax.set_title(f"Contention (H4) · {threads} threads, 0% failures")
        ax.legend(loc="upper right")
        written += save(fig, out, "contention")
    latency = runs[runs["scenario"].astype(str).str.startswith("latency") & runs["gate_ok"]].copy()
    if not latency.empty:
        latency["delay_ms"] = latency["scenario"].str.removeprefix("latency").astype(int)
        fig, ax = plt.subplots(figsize=(7, 4))
        for v in variants_in(latency):
            points = [(d, *mean_ci(g["latency_p50_ms"])) for d, g in latency[latency["variant"] == v].groupby("delay_ms")]
            d, m, h = zip(*points)
            ax.errorbar(d, m, yerr=h, color=color(v), marker="o", capsize=3, label=NAMES.get(v, v))
        ax.set_xlabel("Delay added to every Beta Bank response (ms)")
        ax.set_ylabel("Median latency per transfer (ms)")
        ax.set_title("Sensitivity to a slow Beta Bank")
        ax.legend(loc="upper left")
        written += save(fig, out, "latency_sensitivity")
    return written


# --- Table view ----------------------------------------------------------------------------------------------------

def fmt(value, pattern="{:.1f}"):
    return "" if value is None or (isinstance(value, float) and math.isnan(value)) else pattern.format(value)


def summary_table(runs, results) -> str:
    lines = ["# M2 benchmark results", "",
             f"Runs: {len(runs)} · passed the acceptance gate: {int(runs['gate_ok'].sum())} · "
             f"variants: {', '.join(variants_in(runs))} · git: {', '.join(sorted(runs['git_sha'].astype(str).unique()))}",
             "", "Percentiles on the merged raw values of each variant's repetitions; throughput mean ± 95% CI. "
             "V4 has no PENDING rows: its lock hold time (first PREPARE to last COMMIT PREPARED) stands in for the "
             "inconsistency window.", "",
             "| scenario | variant | failure | threads | pool | reps | completed | compensated | technical "
             "| window p95 ms | lock hold p95 ms | latency p50 ms | latency p95 ms | latency p99 ms | throughput tps |",
             "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
    keys = ["scenario", "variant", "failure_rate", "threads", "pool_size"]
    for (scenario, variant, rate, threads, pool), group in runs[runs["gate_ok"]].groupby(keys, sort=False):
        lat = [raw_latencies(results, r) for r in group["run_id"]]
        win = merged(results, group["run_id"], raw_windows)
        tput, half = mean_ci(group["throughput_tps"])
        n = group["transfers"].sum()
        lines.append(
            f"| {scenario} | {variant} | {percent(rate)} | {threads} | {pool} | {len(group)} "
            f"| {group['completed'].sum() / n:.1%} | {group['compensated'].sum() / n:.1%} "
            f"| {int(group['failed_technical'].sum())} | {fmt(merged_percentile([win], 95))} "
            f"| {fmt(group['lock_hold_p95_ms'].mean())} | {fmt(merged_percentile(lat, 50))} "
            f"| {fmt(merged_percentile(lat, 95))} | {fmt(merged_percentile(lat, 99))} | {tput:.0f} ± {half:.0f} |")
    recovery_file = results / "recovery.csv"
    if recovery_file.exists():
        recovery = pd.read_csv(recovery_file)
        lines += ["", "## Recovery after kill -9", "",
                  "| variant | checks | unfinished at start | lei missing at start | time to consistency s | money lost | PENDING left |",
                  "|---|---|---|---|---|---|---|"]
        for v in variants_in(recovery):
            g = recovery[recovery["variant"] == v]
            m, h = mean_ci(g["time_to_consistency_ms"] / 1000)
            lines.append(f"| {v} | {len(g)} | {g['pending_at_start'].mean():.0f} | {g['money_missing_at_start'].mean():.2f} "
                         f"| {m:.1f} ± {h:.1f} | {g['money_lost'].sum():.2f} | {int(g['pending_left'].sum())} |")
    failed = runs[~runs["gate_ok"]]
    lines += ["", "## Runs excluded by the acceptance gate", ""]
    lines += ([f"- `{r.run_id}`: money_lost={r.money_lost}, pending_left={r.pending_left}" for r in failed.itertuples()]
              or ["None: every run kept all the money and left nothing PENDING."])
    return "\n".join(lines) + "\n"


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--results", type=Path, default=Path("results/m2"))
    parser.add_argument("--out", type=Path, default=None)
    parser.add_argument("--threads", type=int, default=8, help="threads shown in G1, G2, G5 (default 8)")
    parser.add_argument("--rate", type=float, default=0.1, help="failure rate shown in G2 (default 0.1)")
    args = parser.parse_args(argv)
    if not (args.results / "runs.csv").exists():
        print(f"{args.results / 'runs.csv'} not found; run scripts/run-m2.sh first", file=sys.stderr)
        return 1
    out = args.out or args.results / "plots"
    apply_style()
    runs = load_runs(args.results)
    written = []
    written += plot_g1(runs, args.results, out, args.threads)
    written += plot_g2(runs, args.results, out, args.threads, args.rate)
    written += plot_g3(runs, out)
    written += plot_g5(runs, out, args.threads)
    written += plot_g6(runs, out)
    written += plot_g7(runs, args.results, out)
    written += plot_g8_contention_latency(runs, out)
    summary = args.results / "summary.md"
    summary.write_text(summary_table(runs, args.results), encoding="utf-8")
    for path in written + [summary]:
        print(f"wrote {path}")
    excluded = int((~runs["gate_ok"]).sum())
    if excluded:
        print(f"{excluded} runs broke the acceptance gate and are not in the charts (see {summary})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
