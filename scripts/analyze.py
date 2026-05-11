#!/usr/bin/env python3
"""
analyze.py — Reads experiment CSVs from results/ and produces:
  - figures/E1_latency_vs_qps.png        (E1: load ramp)
  - figures/E2_cache_affinity.png         (E2: cache hit rate + CDF)
  - figures/E3_replica_distribution.png   (E3: heterogeneous routing)
  - figures/E4_burst_timeline.png         (E4: spike handling)
  - figures/convergence_weights.png       (adaptive tuner weight evolution)
  - figures/summary_table.csv             (all results in one place)

Usage:
  pip install pandas matplotlib numpy scipy
  python3 scripts/analyze.py results/
"""

import sys
import os
import glob
import pandas as pd
import numpy as np
import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import matplotlib.ticker as mticker
from scipy import stats

RESULTS_DIR = sys.argv[1] if len(sys.argv) > 1 else "results"
FIGURES_DIR = "figures"
os.makedirs(FIGURES_DIR, exist_ok=True)

STRATEGIES   = ["round-robin", "least-queue", "intelligent", "cache-affinity"]
COLORS       = {"round-robin": "#ef4444", "least-queue": "#f97316",
                "intelligent": "#22c55e", "cache-affinity": "#3b82f6"}
STRATEGY_LABELS = {"round-robin": "Round-Robin", "least-queue": "Least-Queue (P2C)",
                   "intelligent": "Intelligent", "cache-affinity": "Cache-Affinity"}

plt.rcParams.update({"font.size": 11, "axes.spines.top": False, "axes.spines.right": False})


# ── Helpers ──────────────────────────────────────────────────────────────────

def load_experiment(prefix):
    """Load all CSVs matching prefix, concatenate, return per-strategy DataFrames."""
    dfs = {}
    for strategy in STRATEGIES:
        pattern = os.path.join(RESULTS_DIR, f"{prefix}_{strategy}_*.csv")
        files = glob.glob(pattern)
        if not files:
            continue
        df = pd.concat([pd.read_csv(f) for f in files], ignore_index=True)
        df = df[df["status"] == 200].copy()
        df["latency_ms"] = pd.to_numeric(df["latency_ms"])
        dfs[strategy] = df
    return dfs

def percentile(series, p):
    return np.percentile(series, p)

def mean_ci(series, confidence=0.95):
    n = len(series)
    if n < 2:
        return series.mean(), 0, 0
    se = stats.sem(series)
    h = se * stats.t.ppf((1 + confidence) / 2, n - 1)
    return series.mean(), series.mean() - h, series.mean() + h


# ── E1: Latency vs QPS ───────────────────────────────────────────────────────

def plot_e1():
    qps_levels = [50, 100, 200, 400]
    fig, axes = plt.subplots(1, 3, figsize=(15, 5))
    fig.suptitle("E1: Latency vs Load — All Strategies", fontsize=13, fontweight="bold")

    for ax, pct, pct_label in zip(axes, [50, 95, 99], ["p50", "p95", "p99"]):
        for strategy in STRATEGIES:
            y_vals, y_lo, y_hi = [], [], []
            for qps in qps_levels:
                pattern = os.path.join(RESULTS_DIR, f"E1_{strategy}_qps{qps}_run*.csv")
                files = glob.glob(pattern)
                if not files:
                    continue
                lats = pd.concat([pd.read_csv(f) for f in files])
                lats = lats[lats["status"] == 200]["latency_ms"].dropna()
                runs = [percentile(pd.read_csv(f)[pd.read_csv(f)["status"]==200]["latency_ms"], pct)
                        for f in files]
                m, lo, hi = mean_ci(pd.Series(runs))
                y_vals.append(m); y_lo.append(lo); y_hi.append(hi)

            if y_vals:
                ax.plot(qps_levels[:len(y_vals)], y_vals,
                        color=COLORS[strategy], label=STRATEGY_LABELS[strategy],
                        marker="o", linewidth=2)
                ax.fill_between(qps_levels[:len(y_vals)], y_lo, y_hi,
                                color=COLORS[strategy], alpha=0.15)

        ax.set_title(pct_label)
        ax.set_xlabel("Target QPS")
        ax.set_ylabel("Latency (ms)")
        ax.legend(fontsize=9)

    plt.tight_layout()
    out = os.path.join(FIGURES_DIR, "E1_latency_vs_qps.png")
    plt.savefig(out, dpi=150)
    print(f"Saved {out}")
    plt.close()


# ── E2: Cache hit rate + Latency CDF ─────────────────────────────────────────

def plot_e2():
    dfs = load_experiment("E2")
    if not dfs:
        print("No E2 data found, skipping.")
        return

    # Cache hit rate bar chart
    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(13, 5))
    fig.suptitle("E2: Repeat-User Workload — Cache Affinity Impact", fontsize=13, fontweight="bold")

    strategies_present = [s for s in STRATEGIES if s in dfs]
    hit_rates = []
    hit_rate_errs = []
    for strategy in strategies_present:
        df = dfs[strategy]
        if "cache_hit" not in df.columns:
            hit_rates.append(0); hit_rate_errs.append(0); continue
        per_run = []
        pattern = os.path.join(RESULTS_DIR, f"E2_{strategy}_run*.csv")
        for f in glob.glob(pattern):
            run = pd.read_csv(f)
            run = run[run["status"] == 200]
            if len(run):
                per_run.append((run["cache_hit"] == True).mean())
        m, lo, hi = mean_ci(pd.Series(per_run)) if per_run else (0, 0, 0)
        hit_rates.append(m * 100)
        hit_rate_errs.append((m - lo) * 100)

    bars = ax1.bar([STRATEGY_LABELS[s] for s in strategies_present],
                   hit_rates, color=[COLORS[s] for s in strategies_present],
                   yerr=hit_rate_errs, capsize=5, edgecolor="white")
    ax1.set_ylabel("KV-Cache Hit Rate (%)")
    ax1.set_title("Cache Hit Rate per Strategy")
    ax1.yaxis.set_major_formatter(mticker.PercentFormatter())
    for bar, val in zip(bars, hit_rates):
        ax1.text(bar.get_x() + bar.get_width()/2, bar.get_height() + 1,
                 f"{val:.1f}%", ha="center", fontsize=9)

    # Latency CDF
    for strategy in strategies_present:
        lats = sorted(dfs[strategy]["latency_ms"].dropna().tolist())
        cdf  = np.arange(1, len(lats)+1) / len(lats)
        ax2.plot(lats, cdf * 100, color=COLORS[strategy],
                 label=STRATEGY_LABELS[strategy], linewidth=2)

    ax2.set_xlabel("Latency (ms)")
    ax2.set_ylabel("CDF (%)")
    ax2.set_title("Latency CDF (all requests)")
    ax2.legend()
    ax2.set_xlim(left=0)

    plt.tight_layout()
    out = os.path.join(FIGURES_DIR, "E2_cache_affinity.png")
    plt.savefig(out, dpi=150)
    print(f"Saved {out}")
    plt.close()


# ── E3: Replica distribution ──────────────────────────────────────────────────

def plot_e3():
    dfs = load_experiment("E3")
    if not dfs:
        print("No E3 data found, skipping.")
        return

    strategies_present = [s for s in STRATEGIES if s in dfs]
    replicas = sorted({r for df in dfs.values() for r in df["replica_id"].dropna().unique()})

    fig, ax = plt.subplots(figsize=(10, 5))
    fig.suptitle("E3: Heterogeneous Replicas — Traffic Distribution",
                 fontsize=13, fontweight="bold")

    x = np.arange(len(replicas))
    width = 0.8 / len(strategies_present)

    for i, strategy in enumerate(strategies_present):
        df = dfs[strategy]
        counts = df["replica_id"].value_counts()
        total = len(df)
        fracs = [(counts.get(r, 0) / total * 100) for r in replicas]
        ax.bar(x + i * width, fracs, width, label=STRATEGY_LABELS[strategy],
               color=COLORS[strategy], edgecolor="white")

    ax.set_xticks(x + width * (len(strategies_present) - 1) / 2)
    ax.set_xticklabels(replicas)
    ax.set_ylabel("% of requests routed here")
    ax.set_title("replica-2 is 2× slower — intelligent routing should avoid it")
    ax.legend()
    ax.axhline(100 / len(replicas), linestyle="--", color="grey",
               linewidth=1, label="Equal share")

    plt.tight_layout()
    out = os.path.join(FIGURES_DIR, "E3_replica_distribution.png")
    plt.savefig(out, dpi=150)
    print(f"Saved {out}")
    plt.close()


# ── E4: Burst spike timeline ──────────────────────────────────────────────────

def plot_e4():
    fig, ax = plt.subplots(figsize=(13, 5))
    fig.suptitle("E4: Burst Spike — p99 over Time", fontsize=13, fontweight="bold")

    for strategy in STRATEGIES:
        pattern = os.path.join(RESULTS_DIR, f"E4_{strategy}_run1.csv")
        files = glob.glob(pattern)
        if not files:
            continue
        df = pd.read_csv(files[0])
        df = df[df["status"] == 200].copy()
        df["timestamp_ms"] = pd.to_numeric(df["timestamp_ms"])
        df["latency_ms"]   = pd.to_numeric(df["latency_ms"])
        df["t_s"] = (df["timestamp_ms"] - df["timestamp_ms"].min()) / 1000

        # Rolling p99 in 5-second windows
        df = df.sort_values("t_s")
        window_size = 5
        p99_vals, t_vals = [], []
        max_t = int(df["t_s"].max())
        for t in range(0, max_t - window_size + 1):
            window = df[(df["t_s"] >= t) & (df["t_s"] < t + window_size)]["latency_ms"]
            if len(window) > 5:
                p99_vals.append(np.percentile(window, 99))
                t_vals.append(t + window_size / 2)

        ax.plot(t_vals, p99_vals, label=STRATEGY_LABELS[strategy],
                color=COLORS[strategy], linewidth=2)

    ax.axvspan(20, 30, alpha=0.08, color="red", label="Spike (500 rps)")
    ax.set_xlabel("Time (s)")
    ax.set_ylabel("p99 Latency (ms) — 5s rolling window")
    ax.legend()

    plt.tight_layout()
    out = os.path.join(FIGURES_DIR, "E4_burst_timeline.png")
    plt.savefig(out, dpi=150)
    print(f"Saved {out}")
    plt.close()


# ── E5: Adaptive weight convergence ──────────────────────────────────────────

def plot_convergence():
    path = os.path.join(RESULTS_DIR, "convergence.csv")
    if not os.path.exists(path):
        print("No convergence.csv found, skipping.")
        return

    df = pd.read_csv(path)
    if df.empty:
        print("convergence.csv is empty, skipping.")
        return

    fig, axes = plt.subplots(1, 3, figsize=(16, 5))
    fig.suptitle("Adaptive Weight Tuner — Convergence Over Time",
                 fontsize=13, fontweight="bold")

    # Panel 1: scoring weights over epochs
    ax = axes[0]
    ax.plot(df["elapsed_s"] / 60, df["w_queue"],  label="w_queue",  color="#3b82f6", linewidth=2)
    ax.plot(df["elapsed_s"] / 60, df["w_prompt"], label="w_prompt", color="#22c55e", linewidth=2)
    ax.plot(df["elapsed_s"] / 60, df["w_output"], label="w_output", color="#f97316", linewidth=2)
    ax.set_xlabel("Elapsed (minutes)")
    ax.set_ylabel("Weight value")
    ax.set_title("Weight Evolution")
    ax.legend(fontsize=9)
    # Mark initial defaults
    ax.axhline(90.0,  linestyle=":", color="#3b82f6", alpha=0.4, linewidth=1)
    ax.axhline(0.3,   linestyle=":", color="#22c55e", alpha=0.4, linewidth=1)
    ax.axhline(2.0,   linestyle=":", color="#f97316", alpha=0.4, linewidth=1)

    # Panel 2: prediction error ratio (should converge toward 1.0)
    ax = axes[1]
    ax.plot(df["elapsed_s"] / 60, df["avg_ratio"], color="#8b5cf6", linewidth=2)
    ax.axhline(1.0, linestyle="--", color="grey", linewidth=1, label="perfect prediction")
    ax.fill_between(df["elapsed_s"] / 60, 0.9, 1.1, alpha=0.08, color="grey")
    ax.set_xlabel("Elapsed (minutes)")
    ax.set_ylabel("avg (actual / predicted)")
    ax.set_title("Prediction Error Ratio\n(target = 1.0)")
    ax.legend(fontsize=9)

    # Panel 3: EWM MAE over time (should decrease)
    ax = axes[2]
    ax.plot(df["elapsed_s"] / 60, df["mae_ms"], color="#ef4444", linewidth=2)
    ax.set_xlabel("Elapsed (minutes)")
    ax.set_ylabel("EWM MAE (ms)")
    ax.set_title("Mean Absolute Error\n(lower = better calibration)")
    ax.set_ylim(bottom=0)

    plt.tight_layout()
    out = os.path.join(FIGURES_DIR, "convergence_weights.png")
    plt.savefig(out, dpi=150)
    print(f"Saved {out}")
    plt.close()


# ── Summary table ─────────────────────────────────────────────────────────────

def build_summary():
    rows = []
    for exp in ["E1", "E2", "E3", "E4"]:
        for strategy in STRATEGIES:
            pattern = os.path.join(RESULTS_DIR, f"{exp}_{strategy}_*.csv")
            files = glob.glob(pattern)
            if not files:
                continue
            df = pd.concat([pd.read_csv(f) for f in files])
            ok = df[df["status"] == 200]
            lats = ok["latency_ms"].dropna()
            if len(lats) == 0:
                continue
            cache_hit_rate = (ok["cache_hit"] == True).mean() if "cache_hit" in ok.columns else float("nan")
            rows.append({
                "experiment": exp, "strategy": strategy,
                "n_success": len(ok), "n_total": len(df),
                "success_rate": len(ok) / len(df),
                "p50_ms": percentile(lats, 50),
                "p95_ms": percentile(lats, 95),
                "p99_ms": percentile(lats, 99),
                "mean_ms": lats.mean(),
                "cache_hit_rate": cache_hit_rate,
            })

    summary = pd.DataFrame(rows)
    out = os.path.join(FIGURES_DIR, "summary_table.csv")
    summary.to_csv(out, index=False, float_format="%.1f")
    print(f"\nSummary table saved to {out}")
    print(summary.to_string(index=False))
    return summary


# ── Main ──────────────────────────────────────────────────────────────────────

if __name__ == "__main__":
    print(f"Reading from: {RESULTS_DIR}/")
    print(f"Writing figures to: {FIGURES_DIR}/\n")

    plot_e1()
    plot_e2()
    plot_e3()
    plot_e4()
    plot_convergence()
    build_summary()

    print("\nDone. Figures written to figures/")
