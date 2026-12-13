#!/usr/bin/env python3
"""G9: structural code metrics per transfer variant (hypothesis H8).

    .venv/bin/python analysis/code_metrics.py [--results results/m2] [--src src/main/java]

Pure Python, so it reads Java 25 source without depending on a parser that may lag behind the language. It is an
approximation, documented as a limit in docs/experiments.md:
  * classes   - class, interface, enum and record declarations, nested ones included;
  * loc       - non-blank lines after removing comments;
  * methods   - method and constructor bodies found by declaration pattern and brace matching;
  * cc        - McCabe per method: 1 + if/for/while/case/catch + && + || + ternary;
  * cbo       - per file: distinct other ro.saga.transfer types named in it (coupling between objects).
Writes <results>/metrics.csv and <results>/plots/g9_code_metrics.{svg,png}.
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

import matplotlib.pyplot as plt
import pandas as pd

sys.path.insert(0, str(Path(__file__).resolve().parent))
from plot_m1 import CATEGORICAL, apply_style, save  # noqa: E402

VARIANTS = {"V1": "plain", "V2": "orchestration", "V3": "choreography", "V4": "twophase"}
NAMES = {"V1": "V1 Plain", "V2": "V2 Orchestrated", "V3": "V3 Choreographed", "V4": "V4 2PC"}
ROOT = Path("ro/saga/transfer")

TYPE_DECL = re.compile(r"(?<![.\w])(?:class|interface|enum|record)\s+([A-Z]\w*)")
METHOD_DECL = re.compile(
    r"(?:(?:public|private|protected|static|final|abstract|synchronized|default|native)\s+)*"
    r"(?:<[^>{};]+>\s+)?(?:[\w.<>\[\]?, ]+\s+)?(\w+)\s*\([^;{}()]*(?:\([^)]*\)[^;{}()]*)*\)\s*"
    r"(?:throws\s+[\w.,\s]+)?\{")
NOT_METHODS = {"if", "for", "while", "switch", "catch", "synchronized", "return", "new", "else", "try", "do"}
BRANCHES = re.compile(r"\b(?:if|for|while|case|catch)\b|&&|\|\||\?(?=\s)(?<!<\?)")


def strip(source: str) -> str:
    """Removes comments and the content of string and char literals, keeping line breaks."""
    out, i, n = [], 0, len(source)
    while i < n:
        if source.startswith("//", i):
            while i < n and source[i] != "\n":
                i += 1
        elif source.startswith("/*", i):
            end = source.find("*/", i + 2)
            end = n if end < 0 else end + 2
            out.append("\n" * source.count("\n", i, end))
            i = end
        elif source.startswith('"""', i):
            end = source.find('"""', i + 3)
            end = n if end < 0 else end + 3
            out.append('""' + "\n" * source.count("\n", i, end))
            i = end
        elif source[i] in "\"'":
            quote, j = source[i], i + 1
            while j < n and source[j] != quote:
                j += 2 if source[j] == "\\" else 1
            out.append(quote * 2)
            i = j + 1
        else:
            out.append(source[i])
            i += 1
    return "".join(out)


def bodies(code: str) -> list[str]:
    """The body of every method and constructor."""
    found = []
    for match in METHOD_DECL.finditer(code):
        name = match.group(1)
        # "record Point(int x, int y) {" declares a type, not a method.
        if name in NOT_METHODS or re.search(r"\b(?:record|class|interface|enum)\s+" + re.escape(name) + r"\b",
                                            match.group(0)):
            continue
        depth, start = 0, match.end() - 1
        for k in range(start, len(code)):
            depth += {"{": 1, "}": -1}.get(code[k], 0)
            if depth == 0:
                found.append(code[start:k + 1])
                break
    return found


def complexity(body: str) -> int:
    return 1 + len(BRANCHES.findall(body))


def measure(src: Path) -> pd.DataFrame:
    base = src / ROOT
    all_types = {m.group(1) for f in base.rglob("*.java") for m in TYPE_DECL.finditer(strip(f.read_text()))}
    rows = []
    for variant, package in VARIANTS.items():
        files = sorted((base / package).rglob("*.java"))
        files = [f for f in files if f.name != "package-info.java"]
        if not files:
            continue
        classes = loc = 0
        ccs, cbos = [], []
        for f in files:
            code = strip(f.read_text())
            own = {m.group(1) for m in TYPE_DECL.finditer(code)}
            classes += len(own)
            loc += sum(1 for line in code.splitlines() if line.strip())
            ccs += [complexity(b) for b in bodies(code)]
            words = set(re.findall(r"\b[A-Z]\w*\b", code))
            cbos.append(len((words & all_types) - own))
        rows.append({"variant": variant, "package": package, "classes": classes, "loc": loc,
                     "methods": len(ccs), "cc_mean": round(sum(ccs) / len(ccs), 2) if ccs else 0.0,
                     "cc_max": max(ccs, default=0), "cbo_mean": round(sum(cbos) / len(cbos), 2), "tool": "python"})
    return pd.DataFrame(rows)


def plot(metrics: pd.DataFrame, out: Path) -> list[Path]:
    panels = [("classes", "Types (classes, records, …)"), ("loc", "Lines of code"),
              ("cc_mean", "Cyclomatic complexity per method"), ("cbo_mean", "Coupling (CBO) per file")]
    fig, axes = plt.subplots(1, 4, figsize=(14, 3.8))
    colors = [CATEGORICAL[list(VARIANTS).index(v)] for v in metrics["variant"]]
    labels = [NAMES[v] for v in metrics["variant"]]
    for ax, (column, title) in zip(axes, panels):
        ax.bar(range(len(metrics)), metrics[column], color=colors, edgecolor="white")
        for i, value in enumerate(metrics[column]):
            ax.text(i, value, f"{value:g}", ha="center", va="bottom", fontsize=9)
        ax.set_xticks(range(len(metrics)), labels, rotation=25, ha="right")
        ax.set_title(title, fontsize=10)
    fig.suptitle("G9 · Code structure by variant (H8)", x=0.01, ha="left", fontweight="bold")
    return save(fig, out, "g9_code_metrics")


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--results", type=Path, default=Path("results/m2"))
    parser.add_argument("--src", type=Path, default=Path("src/main/java"))
    args = parser.parse_args(argv)
    metrics = measure(args.src)
    if metrics.empty:
        print(f"no variant packages under {args.src / ROOT}", file=sys.stderr)
        return 1
    args.results.mkdir(parents=True, exist_ok=True)
    metrics.to_csv(args.results / "metrics.csv", index=False)
    apply_style()
    for path in [args.results / "metrics.csv"] + plot(metrics, args.results / "plots"):
        print(f"wrote {path}")
    print(metrics.drop(columns=["tool"]).to_string(index=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
