#!/usr/bin/env python3
"""Renders the markdown tables of ``bench/llm/RESULTS.md`` from the raw run JSONs.

Every number in the tables comes from a file a run actually wrote, so the document cannot drift from the
evidence: it is regenerated with

    /usr/bin/python3 bench/llm/summary.py

Run JSONs live in ``bench/llm/results/<tag>.json`` (pulled from the device) or
``bench/llm/results/remote-<tag>.json`` (written on the Mac). Conditions come from ``conditions.tsv``
(written by the driver, one row per lock acquisition) and thermals from ``thermal.tsv`` (sampled every 30 s
while the driver ran, because ``batt_temp`` is not readable on this device).
"""
from __future__ import annotations

import json
import statistics
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
RESULTS = HERE / "results"

sys.path.insert(0, str(HERE))
import score  # noqa: E402 - sibling module in the same directory

#: Runs that are controls, not measurements: kept out of the tables (the corrupt-file negative control).
SKIP_TAGS = {"garbage-cpu", "garbage-cpu-acc2"}

#: Runs kept as evidence of a *defect*, not as a model measurement. The pre-repair MiniCPM5 run measured the
#: template bug (every turn aborted, `calls=0`), so listing it next to real runs would read as MiniCPM5's
#: accuracy rather than as the bug it is. It is cited in RESULTS.md §7 instead.
EVIDENCE_TAGS = {"minicpm-cpu-PREFIX-broken"}


def device_runs() -> list[tuple[str, dict]]:
    """Every device run in `results/`, in tag order.

    Discovered from the files rather than a hardcoded list: a run that was planned but never happened must
    not appear as a row of "not measured", and a tag that was added later must not be silently dropped.
    """
    runs = []
    for path in sorted(RESULTS.glob("*.json")):
        if path.name.startswith("remote-") or path.name.endswith(".scored.json"):
            continue
        tag = path.stem
        if tag in SKIP_TAGS or tag in EVIDENCE_TAGS:
            continue
        rep = load(tag)
        if rep is not None:
            runs.append((tag, rep))
    return runs


def load(tag: str) -> dict | None:
    path = RESULTS / f"{tag}.json"
    if not path.is_file():
        return None
    try:
        return json.loads(path.read_text())
    except json.JSONDecodeError:
        return None


def scored(tag: str, rep: dict) -> dict:
    """The run's accuracy summary, computed from the raw rows when the file does not carry one.

    Device JSONs hold the raw rows the service wrote; scoring them into the same path would destroy the
    evidence, so the summary is derived here on the fly.
    """
    if rep.get("summary"):
        return rep["summary"]
    if not rep.get("snippets"):
        return {}
    snippets = {x["id"]: x for x in json.loads((HERE / "snippets.json").read_text())["snippets"]}
    return score.summarize(score.score_file(RESULTS / f"{tag}.json", snippets))


def conditions() -> dict[str, dict]:
    path = RESULTS / "conditions.tsv"
    if not path.is_file():
        return {}
    lines = path.read_text().splitlines()
    head = lines[0].split("\t")
    return {parts[0]: dict(zip(head, parts)) for parts in (l.split("\t") for l in lines[1:]) if parts}


def thermal_peak() -> tuple[str, str] | None:
    path = RESULTS / "thermal.tsv"
    if not path.is_file():
        return None
    rows = [l.split("\t") for l in path.read_text().splitlines()[1:] if l.strip()]
    vals = [(r[1], r[3]) for r in rows if len(r) >= 4 and r[1].isdigit()]
    if not vals:
        return None
    return (max(vals, key=lambda v: int(v[0]))[0], max(vals, key=lambda v: int(v[1]))[1])


def num(v, scale: float = 1.0, digits: int = 1) -> str:
    if v is None:
        return "not measured"
    return f"{v / scale:.{digits}f}"


def device_tables() -> str:
    cond = conditions()
    runs = device_runs()
    lines: list[str] = []

    # --- load, memory, backend ---
    lines.append("| tag | model | backend requested | backend chosen | cpus allowed | init ms | RSS after load MB | peak RSS MB | tools | snippets run |")
    lines.append("|---|---|---|---|---|---|---|---|---|---|")
    for tag, rep in runs:
        if rep.get("ok") is False:
            lines.append(f"| `{tag}` | `{rep.get('model')}` | {rep.get('backendRequested')} | failed | - | - | - | - | - | {rep.get('error')} |")
            continue
        n_snip = len(rep.get("snippets") or rep.get("rows") or [])
        lines.append(
            f"| `{tag}` | `{rep.get('model')}` | {rep.get('backendRequested')} | "
            f"{rep.get('backendName') or 'not measured'} | {rep.get('cpusAllowed') or 'not recorded'} | "
            f"{rep.get('initMs') or 'not measured'} | "
            f"{num(rep.get('rssAfterLoadKb'), 1024)} | {num(rep.get('peakRssKb'), 1024)} | "
            f"{rep.get('supportsFunctionCalling')} | {n_snip} |"
        )

    # --- prefill ---
    lines.append("")
    lines.append("| tag | prefill target tokens | prefill tokens | prefill tok/s | TTFT ms | decode tok/s | wall ms |")
    lines.append("|---|---|---|---|---|---|---|")
    for tag, rep in runs:
        for p in rep.get("prefill") or []:
            lines.append(
                f"| `{tag}` | {p.get('targetTokens')} | {p.get('prefillTokens')} | "
                f"{num(p.get('prefillTokPerSec'))} | {p.get('ttftMs')} | "
                f"{num(p.get('decodeTokPerSec'))} | {p.get('wallMs')} |"
            )

    # --- per-snippet decode ---
    lines.append("")
    lines.append("| tag | decode tok/s median | min-max | n |")
    lines.append("|---|---|---|---|")
    for tag, rep in runs:
        vals = [r["decodeTokPerSec"] for r in rep.get("snippets") or rep.get("rows") or [] if r.get("decodeTokPerSec")]
        if not vals:
            continue
        lines.append(
            f"| `{tag}` | {statistics.median(vals):.2f} | {min(vals):.2f}-{max(vals):.2f} | {len(vals)} |"
        )

    # --- tool-call accuracy ---
    lines.append("")
    lines.append("| tag | snippets | json | intent | time | grounded | keys | errors |")
    lines.append("|---|---|---|---|---|---|---|---|")
    for tag, rep in runs:
        s = scored(tag, rep)
        if not s:
            lines.append(f"| `{tag}` | 0 | not scored | | | | | |")
            continue
        lines.append(
            f"| `{tag}` | {s['n']} | {s['json_valid']}/{s['n_action']} | "
            f"{s['intent_correct']}/{s['n_action']} | {s['time_correct']}/{s['n_time']} | "
            f"{s['grounded']}/{s['n_action']} | {s['keys_exact']}/{s['n_keys']} | {s['errors']}/{s['n']} |"
        )

    # --- conditions ---
    lines.append("")
    lines.append("| tag | start thermal (battery C) | end thermal (battery C) | start UTC |")
    lines.append("|---|---|---|---|")
    for tag, _ in runs:
        c = cond.get(tag)
        if not c:
            lines.append(f"| `{tag}` | not recorded | not recorded | not recorded |")
            continue
        lines.append(f"| `{tag}` | {c.get('startTempC')} | {c.get('endTempC')} | {c.get('startUtc')} |")
    return "\n".join(lines)


def remote_table() -> str:
    lines = ["| tag | model | json | intent | time | grounded | keys | errors |", "|---|---|---|---|---|---|---|---|"]
    for path in sorted(RESULTS.glob("remote-*.json")):
        if path.name.endswith(".scored.json"):
            continue
        rep = json.loads(path.read_text())
        if isinstance(rep, list):
            # `score.py --json-out` writes a list of reports; that file is a derived report, not raw rows.
            rep = rep[0] if rep else {}
        s = scored(path.stem, rep)
        lines.append(
            f"| `{rep.get('tag')}` | `{rep.get('model')}` | {s['json_valid']}/{s['n_action']} | "
            f"{s['intent_correct']}/{s['n_action']} | {s['time_correct']}/{s['n_time']} | "
            f"{s['grounded']}/{s['n_action']} | {s['keys_exact']}/{s['n_keys']} | {s['errors']}/{s['n']} |"
        )
    return "\n".join(lines)


def main() -> int:
    peak = thermal_peak()
    print("## device tables\n")
    print(device_tables())
    print("\n## remote baseline\n")
    print(remote_table())
    if peak:
        # thermal.tsv samples are milli-Celsius (the device reports `batt_temp` as an integer in 0.001 C).
        print(f"\npeak sampled thermal: battery {int(peak[0]) / 1000:.1f} C, cpu-0-0 {int(peak[1]) / 1000:.1f} C")
    return 0


if __name__ == "__main__":
    sys.exit(main())
