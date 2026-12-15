#!/usr/bin/env python3
"""Score Photo to Docs offline-OCR benchmark results against ground truth (plan.md, Phase 0).

Inputs
  --truth DIR    Ground truth: <page>.md per photo (same Markdown the app writes: $$...$$ display math,
                 \\( ... \\) inline math, '#' headings). Optional <page>.json: {"category": ..., "language": ...}.
  --results DIR  A run folder pulled from the phone (contains device.json and <page>.<variant>.json),
                 or a folder of runs (the newest run is used).
Outputs
  A Markdown report (stdout, or --report FILE) and optionally a JSON summary (--json FILE).

Metrics (OmniDocBench-style, simplified):
  text CER / WER   normalised edit distance of the prose with math and images removed
  formula distance normalised token edit distance of matched LaTeX (1.0 for a missed equation)
  reading order    normalised edit distance between the predicted order of matched prose blocks and the true order
Only the Python standard library is required; `rapidfuzz` is used for speed when installed.
"""
from __future__ import annotations

import argparse
import json
import re
import statistics
import sys
import unicodedata
from pathlib import Path

try:  # optional, much faster on long pages
    from rapidfuzz.distance import Levenshtein as _RF  # type: ignore
except Exception:  # pragma: no cover - depends on the machine
    _RF = None

DISPLAY = re.compile(r"\$\$(.+?)\$\$", re.S)
INLINE_PAREN = re.compile(r"\\\((.+?)\\\)", re.S)
INLINE_DOLLAR = re.compile(r"(?<![\\$])\$(?!\$)(.+?)(?<![\\$])\$(?!\$)", re.S)
IMAGE = re.compile(r"!\[[^\]]*\]\([^)]*\)")
ESCAPED = re.compile(r"\\([\\*_{}\[\]#$|+\-.()!`>])")
LIST_MARK = re.compile(r"^\s*(?:[-+*•·▪◦]|\(?[0-9a-zA-Z]{1,3}[.)])\s+")
HEADING = re.compile(r"^\s{0,3}#{1,6}\s+")
SPACING = re.compile(r"\\(?:left|right|displaystyle|textstyle|quad|qquad|,|;|:|!| )(?![A-Za-z])")
LATEX_TOKEN = re.compile(r"\\[A-Za-z]+|\\.|\S")


# ---------------------------------------------------------------- distances

def levenshtein(a, b) -> int:
    """Edit distance between two strings or two lists."""
    if _RF is not None and isinstance(a, str) and isinstance(b, str):
        return _RF.distance(a, b)
    if len(a) < len(b):
        a, b = b, a
    previous = list(range(len(b) + 1))
    for i, x in enumerate(a, 1):
        current = [i]
        for j, y in enumerate(b, 1):
            current.append(min(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + (x != y)))
        previous = current
    return previous[-1]


def error_rate(truth, predicted) -> float:
    """Edit distance divided by the truth length (CER for strings, WER for word lists)."""
    if not truth:
        return 0.0 if not predicted else 1.0
    return levenshtein(truth, predicted) / len(truth)


def normalised_distance(a, b) -> float:
    """Edit distance divided by the longer length, so it stays in 0..1."""
    longest = max(len(a), len(b))
    return 0.0 if longest == 0 else levenshtein(a, b) / longest


# ---------------------------------------------------------------- parsing

def normalise_text(text: str) -> str:
    return re.sub(r"\s+", " ", unicodedata.normalize("NFKC", text)).strip()


def parse_markdown(markdown: str) -> dict:
    """Splits app-style Markdown into prose blocks and display / inline LaTeX lists."""
    text = unicodedata.normalize("NFKC", markdown.replace("\r\n", "\n"))
    display = [m.strip() for m in DISPLAY.findall(text)]
    text = DISPLAY.sub("\n\n", text)
    inline = [m.strip() for m in INLINE_PAREN.findall(text)]
    text = INLINE_PAREN.sub(" ", text)
    inline += [m.strip() for m in INLINE_DOLLAR.findall(text)]
    text = INLINE_DOLLAR.sub(" ", text)
    text = IMAGE.sub(" ", text)
    blocks = []
    for raw in re.split(r"\n\s*\n", text):
        lines = [HEADING.sub("", LIST_MARK.sub("", line)) for line in raw.split("\n")]
        block = normalise_text(ESCAPED.sub(r"\1", " ".join(lines)))
        block = block.replace("[Text needs review]", "").replace("[Equation needs review]", "").strip()
        if block:
            blocks.append(block)
    return {"blocks": blocks, "display": display, "inline": inline}


def latex_tokens(latex: str) -> list:
    """LaTeX tokens without spacing commands; braces around a single token are dropped (c^{2} == c^2)."""
    tokens = LATEX_TOKEN.findall(SPACING.sub(" ", latex))
    out = []
    i = 0
    while i < len(tokens):
        if tokens[i] == "{" and i + 2 < len(tokens) and tokens[i + 2] == "}" and tokens[i + 1] not in ("{", "}"):
            out.append(tokens[i + 1])
            i += 3
            continue
        out.append(tokens[i])
        i += 1
    return out


# ---------------------------------------------------------------- page metrics

def match_formulas(truth: list, predicted: list, limit: float = 0.8):
    """Greedy best-first matching on token distance. Returns (distances per truth formula, extra predictions)."""
    t_tokens = [latex_tokens(x) for x in truth]
    p_tokens = [latex_tokens(x) for x in predicted]
    pairs = sorted(((normalised_distance(t, p), i, j) for i, t in enumerate(t_tokens) for j, p in enumerate(p_tokens)))
    used_t, used_p, distances = set(), set(), [1.0] * len(truth)
    for distance, i, j in pairs:
        if distance > limit or i in used_t or j in used_p:
            continue
        used_t.add(i); used_p.add(j); distances[i] = distance
    return distances, len(predicted) - len(used_p)


def reading_order_distance(truth_blocks: list, predicted_blocks: list):
    """Normalised edit distance between predicted and true block order; None with fewer than two matched blocks."""
    order = []
    for block in predicted_blocks:
        best, best_score = None, 0.5
        for index, candidate in enumerate(truth_blocks):
            score = 1 - normalised_distance(candidate, block)
            if score > best_score:
                best, best_score = index, score
        if best is not None and best not in order:
            order.append(best)
    if len(order) < 2:
        return None
    return normalised_distance(order, sorted(order))


MIN_PROSE = 20  # pages with less true prose than this are "mostly math": their text CER is not meaningful


def page_tokens(markdown: str) -> list:
    """The whole page as one token stream (prose characters and LaTeX tokens), ignoring math delimiters, images and
    Markdown markers, so it does not matter whether something was read as text or as an equation."""
    text = unicodedata.normalize("NFKC", markdown)
    text = IMAGE.sub(" ", text).replace("$$", " ").replace("\\(", " ").replace("\\)", " ")
    text = "\n".join(HEADING.sub("", LIST_MARK.sub("", line)) for line in text.split("\n"))
    text = text.replace("[Text needs review]", " ").replace("[Equation needs review]", " ")
    return latex_tokens(ESCAPED.sub(r"\1", text))


def score_page(truth_md: str, predicted_md: str) -> dict:
    truth, predicted = parse_markdown(truth_md), parse_markdown(predicted_md)
    truth_text, predicted_text = " ".join(truth["blocks"]), " ".join(predicted["blocks"])
    text_edits = levenshtein(truth_text, predicted_text)
    formulas = truth["display"] + truth["inline"]
    found = predicted["display"] + predicted["inline"]
    distances, extra = match_formulas(formulas, found)
    mostly_math = len(truth_text) < MIN_PROSE
    return {
        "pageDistance": normalised_distance(page_tokens(truth_md), page_tokens(predicted_md)),
        "cer": None if mostly_math else error_rate(truth_text, predicted_text),
        "wer": None if mostly_math else error_rate(truth_text.split(), predicted_text.split()),
        "textEdits": None if mostly_math else text_edits,
        "textChars": None if mostly_math else len(truth_text),
        "formulaDistance": statistics.fmean(distances) if distances else None,
        "formulasExpected": len(formulas),
        "displayExpected": len(truth["display"]),
        "inlineExpected": len(truth["inline"]),
        "formulasFound": len(found),
        "formulasMissed": sum(1 for d in distances if d >= 1.0),
        "formulasExtra": extra,
        "readingOrder": reading_order_distance(truth["blocks"], predicted["blocks"]),
    }


# ---------------------------------------------------------------- traces

def stage_groups(trace: dict) -> dict:
    groups = {}
    for stage in trace.get("stages", []):
        group = stage["stage"].split(".")[0]
        groups[group] = groups.get(group, 0.0) + stage["ms"]
    return groups


def stage_ms(trace: dict, prefix: str) -> float:
    return sum(s["ms"] for s in trace.get("stages", []) if s["stage"].split(".")[0] == prefix)


# ---------------------------------------------------------------- run loading

def find_run(results: Path) -> Path:
    if (results / "device.json").is_file():
        return results
    runs = sorted(p for p in results.iterdir() if p.is_dir() and (p / "device.json").is_file())
    if not runs:
        raise SystemExit(f"No benchmark run (device.json) found in {results}")
    return runs[-1]


def load_results(run: Path) -> dict:
    """{variant: {page: result}}"""
    by_variant = {}
    for file in sorted(run.glob("*.json")):
        if file.name == "device.json" or file.name.startswith("summary"):
            continue
        data = json.loads(file.read_text(encoding="utf-8"))
        if "variant" in data and "page" in data:
            by_variant.setdefault(data["variant"], {})[data["page"]] = data
    return by_variant


def evaluate(truth_dir: Path | None, run: Path) -> dict:
    device = json.loads((run / "device.json").read_text(encoding="utf-8"))
    variants = load_results(run)
    pages = {}
    for variant, results in variants.items():
        for page, result in results.items():
            row = {"variant": variant, "page": page}
            meta_file = truth_dir / f"{page}.json" if truth_dir else None
            if meta_file and meta_file.is_file():
                row.update({k: v for k, v in json.loads(meta_file.read_text(encoding="utf-8")).items() if k in ("category", "language")})
            if "skipped" in result:
                row["skipped"] = result["skipped"]
            elif "error" in result:
                row["error"] = result["error"]
            trace = result.get("trace") or {}
            if trace:
                memory = trace.get("peakMemory", {})
                row.update({
                    "ms": trace.get("totalMs"), "loadMs": trace.get("loadMs"), "runMs": trace.get("runMs"), "cpuMs": trace.get("cpuMs"),
                    "groups": stage_groups(trace), "counts": trace.get("counts", {}),
                    "layoutMs": stage_ms(trace, "layout"), "mfdMs": stage_ms(trace, "mfd"), "formulaMs": stage_ms(trace, "formula"),
                    "peakNativeMB": memory.get("nativeBytes", 0) / 1e6, "peakJavaMB": memory.get("javaBytes", 0) / 1e6,
                    "peakPssMB": memory.get("pssKb", 0) * 1024 / 1e6,
                })
            truth_file = truth_dir / f"{page}.md" if truth_dir else None
            draft = result.get("draft")
            if draft is not None and truth_file and truth_file.is_file():
                row.update(score_page(truth_file.read_text(encoding="utf-8"), draft.get("markdown", "")))
            pages.setdefault(variant, []).append(row)
    return {"run": run.name, "device": device, "pages": pages}


# ---------------------------------------------------------------- report

def mean(values):
    values = [v for v in values if v is not None]
    return statistics.fmean(values) if values else None


def median(values):
    values = [v for v in values if v is not None]
    return statistics.median(values) if values else None


def pct(value):
    return "—" if value is None else f"{value * 100:.1f}%"


def num(value, digits=0):
    return "—" if value is None else f"{value:,.{digits}f}"


def report(summary: dict) -> str:
    device, pages = summary["device"], summary["pages"]
    out = [f"# Offline OCR benchmark · run {summary['run']}", ""]
    out.append(f"Device: {device.get('manufacturer', '?')} {device.get('model', '?')} · SoC {device.get('soc', '?')} · "
               f"Android {device.get('android', '?')} · RAM {num(device.get('totalRamBytes', 0) / 1e9, 1)} GB · "
               f"app {device.get('app', '?')} · ONNX Runtime threads {device.get('ortThreads', '?')} · "
               f"layout models {'installed' if device.get('layoutInstalled') else 'not installed'}")
    native, cpu = device.get("nativeLibraryAbi", ""), device.get("deviceAbi", "")
    if native and cpu:
        out[-1] += f" · native code {native} on {cpu}"
        if not cpu.startswith(native.split("-")[0]):
            out += ["", f"**Warning:** the app's native code ({native}) ran through CPU translation on this {cpu} device. "
                        "Timings are not representative; rebuild with `-PpreviewAbi` matching the device."]
    out += ["", "## Summary by variant", "",
            "Page distance: whole page as one token stream, 0 = perfect, 1 = nothing right. Text CER is pooled over pages with "
            f"at least {MIN_PROSE} characters of true prose (math-only pages are left out).", "",
            "| Variant | Pages | Errors | Page distance | Text CER (pooled) | Formula dist. | Missed / expected equations | Reading order | Median time | Model loading | Peak native | Peak Java heap |",
            "|---|---|---|---|---|---|---|---|---|---|---|---|"]
    for variant, rows in pages.items():
        ran = [r for r in rows if "skipped" not in r]
        if not ran:
            reason = rows[0].get("skipped", "") if rows else ""
            out.append(f"| {variant} | 0 (skipped: {reason}) | — | — | — | — | — | — | — | — | — | — |")
            continue
        load_share = mean([(r["loadMs"] / r["ms"]) if r.get("ms") else None for r in ran])
        missed = sum(r.get("formulasMissed", 0) for r in ran)
        expected = sum(r.get("formulasExpected", 0) for r in ran)
        chars = sum(r.get("textChars") or 0 for r in ran)
        pooled = (sum(r.get("textEdits") or 0 for r in ran) / chars) if chars else None
        out.append(f"| {variant} | {len(ran)} | {sum(1 for r in ran if 'error' in r)} | {num(mean(r.get('pageDistance') for r in ran), 3)} | "
                   f"{pct(pooled)} | {num(mean(r.get('formulaDistance') for r in ran), 3)} | {missed} / {expected} | "
                   f"{num(mean(r.get('readingOrder') for r in ran), 3)} | {num(median(r.get('ms') for r in ran))} ms | {pct(load_share)} | "
                   f"{num(max([r.get('peakNativeMB') or 0 for r in ran] or [0]))} MB | {num(max([r.get('peakJavaMB') or 0 for r in ran] or [0]))} MB |")

    primary = pages.get("app") or next(iter(pages.values()), [])
    if primary:
        totals = {}
        for row in primary:
            for group, ms in (row.get("groups") or {}).items():
                totals[group] = totals.get(group, 0.0) + ms
        grand = sum(r.get("ms") or 0 for r in primary)
        out += ["", "## Where the time goes (all pages, first variant)", "", "| Stage | Total ms | Share | Mean per page |", "|---|---|---|---|"]
        for group, ms in sorted(totals.items(), key=lambda item: -item[1]):
            out.append(f"| {group} | {num(ms)} | {pct(ms / grand if grand else None)} | {num(ms / len(primary))} |")
        out += ["", "## Per page (first variant)", "",
                "| Page | Category | Time | Page distance | Text CER | Formula dist. | Equations found / expected | Lines | Peak native | Note |", "|---|---|---|---|---|---|---|---|---|---|"]
        for row in sorted(primary, key=lambda r: r["page"]):
            counts = row.get("counts") or {}
            out.append(f"| {row['page']} | {row.get('category', '—')} | {num(row.get('ms'))} ms | {num(row.get('pageDistance'), 3)} | {pct(row.get('cer'))} | "
                       f"{num(row.get('formulaDistance'), 3)} | {row.get('formulasFound', '—')} / {row.get('formulasExpected', '—')} | "
                       f"{counts.get('text lines', '—')} | {num(row.get('peakNativeMB'))} MB | {row.get('error', row.get('skipped', ''))[:80]} |")

    if "app" in pages and "v3" in pages:
        v3 = {r["page"]: r for r in pages["v3"]}
        out += ["", "## Detector decision: pix2text-mfd (app) vs PP-DocLayoutV3 formula boxes (v3)", "",
                "Detector time for v3 is the app variant's `layout` time; the v3 trace itself has no detector stage.", "",
                "| Page | Expected inline / display | Missed (app / v3) | Extra (app / v3) | Formula dist. (app / v3) | Page distance (app / v3) | mfd ms | layout ms |",
                "|---|---|---|---|---|---|---|---|"]
        for row in sorted(pages["app"], key=lambda r: r["page"]):
            other = v3.get(row["page"], {})
            out.append(f"| {row['page']} | {row.get('inlineExpected', '—')} / {row.get('displayExpected', '—')} | "
                       f"{row.get('formulasMissed', '—')} / {other.get('formulasMissed', '—')} | {row.get('formulasExtra', '—')} / {other.get('formulasExtra', '—')} | "
                       f"{num(row.get('formulaDistance'), 3)} / {num(other.get('formulaDistance'), 3)} | {num(row.get('pageDistance'), 3)} / {num(other.get('pageDistance'), 3)} | "
                       f"{num(row.get('mfdMs'))} | {num(row.get('layoutMs'))} |")
    return "\n".join(out) + "\n"


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--results", required=True, type=Path)
    parser.add_argument("--truth", type=Path)
    parser.add_argument("--report", type=Path)
    parser.add_argument("--json", type=Path)
    args = parser.parse_args(argv)
    run = find_run(args.results)
    summary = evaluate(args.truth if args.truth and args.truth.is_dir() else None, run)
    text = report(summary)
    if args.report:
        args.report.write_text(text, encoding="utf-8")
        print(f"Report written to {args.report}")
    else:
        if hasattr(sys.stdout, "reconfigure"):
            sys.stdout.reconfigure(encoding="utf-8")
        sys.stdout.write(text)
    if args.json:
        args.json.write_text(json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
