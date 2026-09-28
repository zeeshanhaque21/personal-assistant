#!/usr/bin/env python3
"""Score a hypothesis transcript against a rendered Kokoro conversation's ground truth.

The ground truth is `gt/<id>.json` (plus `<id>.rttm`) written by `render.py`. The hypothesis is a
transcript in the app's note format - the `transcript` object of a note file, or the whole note object:

    {"text": "...", "segments": [{"speakerId": 0, "startMs": 0, "endMs": 1200, "text": "..."}],
     "speakers": [{"id": 0, "label": "Speaker 1"}]}

Three metrics are reported per file:

* **WER** - normalized word error rate over the whole transcript (text only, no speaker information).
* **DER** - diarization error rate from the hypothesis speaker turns against the ground-truth RTTM, at
  collars 0.0 and 0.25 s, with miss / false-alarm / confusion broken out.
* **cpWER** - concatenated minimum-permutation WER (MeetEval formulation). Each speaker's turns are
  concatenated in time order on both sides, then hypothesis speakers are assigned to reference speakers
  by a minimum-error assignment over a *padded* cost matrix: every reference speaker is either matched
  to a hypothesis speaker (word errors) or to a spare slot (all its words counted as deletions), and
  every hypothesis speaker is either matched or matched to a spare row (all its words as insertions).
  The padding is what makes the metric punish a diarizer that merges speakers - without it, reference
  speakers left unassigned would contribute no errors. Plain WER and DER can both miss that.

Normalization and RTTM loading are reused from `bench/score.py` rather than duplicated here.

    uv run --with jiwer --with pyannote.metrics --with numpy bench/audio_synth/score.py \
        bench/audio_synth/data/gt/conv_005_a.json <hyp.json>

`--all <dir>` scores every ground truth against `<dir>/<id>.json`; `--baseline <file>` prints a table of
every baseline run recorded in that JSON; `--selftest` checks the metrics' own invariants against the
rendered ground truth (perfect -> 0, collapsed speakers -> cpWER and DER must rise, permuted ids ->
unchanged) and exits non-zero on failure.

When the probe log for a hypothesis is beside it (`<id>.log`, the line carrying `per_chunk=[...]` and
`starts=[...]`), `score_one` also reports `empty_chunks.wer_excl_empty`: the WER over the audio the
recognizer actually decoded. Chunks it transcribed as zero words are excluded from both sides, because
every reference word inside them is an automatic deletion that measures the decoder's output coverage,
not its accuracy. The key is absent when no log is available, so it is never confused with a real 0.
"""
from __future__ import annotations

import argparse
import importlib.util
import itertools
import json
import re
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
BENCH = ROOT.parent

_spec = importlib.util.spec_from_file_location("bench_score", BENCH / "score.py")
bench_score = importlib.util.module_from_spec(_spec)
assert _spec.loader is not None
_spec.loader.exec_module(bench_score)
normalize = bench_score.normalize
load_rttm = bench_score.load_rttm

COLLARS = (0.0, 0.25)


#: One probe log line per file, written by the on-device STT driver next to the transcript:
#: `... words=929 chunks=29 per_chunk=[47, 47, 0, ...] starts=[0.0, 12.36, ...]`.
_CHUNKS = re.compile(r"per_chunk=\[([0-9,\s]*)\]")
_STARTS = re.compile(r"starts=\[([0-9.,\s]*)\]")


def empty_chunk_windows(log_path: Path, duration_s: float) -> list[tuple[float, float]]:
    """`(start_s, end_s)` of every audio window the probe decoded with zero words.

    The probe splits the file at fixed marks and transcribes each chunk independently; a chunk whose
    transcript is empty means the recognizer heard nothing there, so every reference word inside it is
    an automatic deletion that says nothing about the model. Excluding those windows separates "the
    recognizer is bad" from "the recognizer produced no output for this stretch of audio".
    """
    text = Path(log_path).read_text()
    counts = _CHUNKS.search(text)
    starts = _STARTS.search(text)
    if not counts or not starts:
        return []
    n = [int(x) for x in counts.group(1).replace(" ", "").split(",") if x != ""]
    s = [float(x) for x in starts.group(1).replace(" ", "").split(",") if x != ""]
    windows = []
    for i, c in enumerate(n):
        if c or i >= len(s):
            continue
        windows.append((s[i], s[i + 1] if i + 1 < len(s) else duration_s))
    return windows


def drop_windows(segments: list[dict], windows: list[tuple[float, float]]) -> list[dict]:
    """Segments with every window removed, by interval subtraction (a straddling segment is split)."""
    out = []
    for seg in segments:
        pieces = [(seg.get("startMs", 0) / 1000.0, seg.get("endMs", 0) / 1000.0)]
        for ws, we in windows:
            nxt: list[tuple[float, float]] = []
            for lo, hi in pieces:
                if we <= lo or ws >= hi:
                    nxt.append((lo, hi))
                    continue
                if lo < ws:
                    nxt.append((lo, ws))
                if we < hi:
                    nxt.append((we, hi))
            pieces = nxt
        out.extend(dict(seg, startMs=int(round(lo * 1000)), endMs=int(round(hi * 1000)))
                   for lo, hi in pieces if hi > lo)
    return out


def load_hyp(path: Path) -> dict:
    """Accept either a bare transcript object or a whole note object."""
    obj = json.loads(Path(path).read_text())
    if isinstance(obj, dict) and "transcript" in obj and isinstance(obj["transcript"], dict):
        obj = obj["transcript"]
    if not isinstance(obj, dict) or "segments" not in obj:
        raise SystemExit(f"{path}: not a transcript JSON (no `segments`)")
    return obj


def hyp_text(hyp: dict) -> str:
    if hyp.get("text"):
        return hyp["text"]
    return " ".join(s.get("text", "") for s in hyp["segments"])


def segment_speaker(s: dict) -> str:
    """One key resolution for a hypothesis segment, shared by cpWER and DER.

    The app writes `speakerId` (NoteStore.kt:59); hand-written fixtures sometimes use `speaker`.
    Keeping a single resolver matters for DER: if it read a key the segments do not carry, every
    row collapsed onto one label and a *perfect* hypothesis scored ~0.31 confusion (found 2026-09-27
    by scoring a perfect round-trip of the ground truth).
    """
    return str(s.get("speakerId", s.get("speaker", "?")))


def speaker_streams(segments: list[dict]) -> dict[str, str]:
    """Concatenate each speaker's text in time order: `{speaker_key: normalized_text}`."""
    ordered = sorted(segments, key=lambda s: (s.get("startMs", 0), s.get("endMs", 0)))
    out: dict[str, list[str]] = {}
    for s in ordered:
        out.setdefault(segment_speaker(s), []).append(s.get("text", ""))
    return {k: normalize(" ".join(v)) for k, v in out.items()}


def cpwer(ref: dict, hyp: dict) -> dict:
    """Concatenated minimum-permutation WER with the chosen speaker mapping."""
    import jiwer

    r = speaker_streams(ref["segments"])
    h = speaker_streams(hyp["segments"])
    r = {k: v for k, v in r.items() if v}
    h = {k: v for k, v in h.items() if v}
    rk, hk = sorted(r), sorted(h)
    if not rk:
        return {"cpwer": None, "error": "ground truth has no speech"}

    # cost[i][j] = word errors when hypothesis speaker j is assigned to reference speaker i.
    cost = []
    for i in rk:
        row = []
        for j in hk:
            mm = jiwer.process_words(r[i], h[j])
            row.append(mm.substitutions + mm.deletions + mm.insertions)
        cost.append(row)

    # Padded assignment (the MeetEval formulation), so a hypothesis with fewer speakers than the
    # reference still pays for the reference speakers it dropped. Rows are the reference speakers plus
    # one spare slot per hypothesis speaker; columns are the hypothesis speakers plus one spare slot per
    # reference speaker. A reference speaker matched to a spare column is a pure deletion; a hypothesis
    # speaker matched to a spare row is a pure insertion; spare-to-spare costs nothing. Without the
    # padding, `len(hk) < len(rk)` left trailing reference speakers unassigned and their words uncounted
    # (a diarizer that collapses 3 speakers into 1 scored far too well).
    INF = float("inf")
    n = len(rk) + len(hk)
    ref_word_counts = [len(r[k].split()) for k in rk]
    hyp_words = [len(h[kk].split()) for kk in hk]
    m = [[INF] * n for _ in range(n)]
    for i in range(len(rk)):
        for j in range(len(hk)):
            m[i][j] = cost[i][j]
        m[i][len(hk) + i] = ref_word_counts[i]  # this reference speaker dropped -> deletions
    for j in range(len(hk)):
        m[len(rk) + j][j] = hyp_words[j]  # this hypothesis speaker unused -> insertions
        for i in range(len(rk)):
            m[len(rk) + j][len(hk) + i] = 0

    if n <= 8:  # exact; covers every cast size this bench renders (<=5 speakers a side)
        best, pairs = None, None
        for perm in itertools.permutations(range(n)):
            tot = 0
            for i, j in enumerate(perm):
                if m[i][j] == INF:
                    tot = None
                    break
                tot += m[i][j]
            if tot is not None and (best is None or tot < best):
                best, pairs = tot, [(i, j) for i, j in enumerate(perm)]
        errors = best
    else:  # pragma: no cover - not reachable with the rendered sets
        import numpy as np
        from scipy.optimize import linear_sum_assignment

        big = int(sum(ref_word_counts) + sum(hyp_words)) + 1
        a = np.array([[big if v == INF else v for v in row] for row in m])
        rows, cols = linear_sum_assignment(a)
        errors = int(sum(a[i, j] for i, j in zip(rows, cols)))
        pairs = list(zip(rows, cols))

    mapping = {rk[i]: hk[j] for i, j in pairs if i < len(rk) and j < len(hk)}

    ref_words = sum(len(r[k].split()) for k in rk)
    return {
        "cpwer": round(errors / ref_words, 4) if ref_words else None,
        "errors": errors,
        "ref_words": ref_words,
        "mapping": mapping,
        "ref_speakers": len(rk),
        "hyp_speakers": len(hk),
    }


def _rttm_rows(path: Path) -> list[tuple[str, str, str, str]]:
    """`(tbeg, tdur, label, raw)` per SPEAKER row.

    The label is every field between `stype` and the trailing `<NA> <NA>`, because the rendered ground
    truth uses the human-readable `Speaker 1` (with a space) in the name field. `bench/score.py`'s
    `load_rttm` reads field 7 only, so a spaced label there would collapse all turns onto one speaker.
    """
    rows = []
    for line in Path(path).read_text().splitlines():
        f = line.split()
        if len(f) >= 9 and f[0] == "SPEAKER":
            tail = f[7:]
            if tail[-2:] == ["<NA>", "<NA>"]:
                tail = tail[:-2]
            rows.append((f[3], f[4], " ".join(tail), line))
    return rows


def der(ref_rttm: Path, hyp: dict, name: str) -> dict:
    """DER against the rendered ground-truth turns."""
    from pyannote.metrics.diarization import DiarizationErrorRate

    ref_rows = _rttm_rows(ref_rttm)
    if not ref_rows:
        return {"error": f"no SPEAKER rows in {ref_rttm}"}
    ref_labels = {lab: f"ref{i}" for i, lab in enumerate(sorted({r[2] for r in ref_rows}))}
    ref_tmp = Path(tempfile.mkstemp(suffix=".ref.rttm")[1])
    ref_tmp.write_text(
        "".join(f"SPEAKER {name} 1 {tbeg} {tdur} <NA> <NA> {ref_labels[lab]} <NA> <NA>\n"
                for tbeg, tdur, lab, _ in ref_rows)
    )

    rows = []
    for s in sorted(hyp["segments"], key=lambda s: s.get("startMs", 0)):
        start = s.get("startMs", 0) / 1000.0
        dur = max(0.0, (s.get("endMs", 0) - s.get("startMs", 0)) / 1000.0)
        if dur <= 0:
            continue
        rows.append(f"SPEAKER {name} 1 {start:.3f} {dur:.3f} <NA> <NA> "
                    f"hyp{segment_speaker(s)} <NA> <NA>\n")
    tmp = Path(tempfile.mkstemp(suffix=".hyp.rttm")[1])
    tmp.write_text("".join(rows))
    try:
        ref, hp = load_rttm(ref_tmp), load_rttm(tmp)
        out: dict = {"hyp_speakers": len(hp.labels()), "ref_speakers": len(ref.labels())}
        for collar in COLLARS:
            d = DiarizationErrorRate(collar=collar, skip_overlap=False)(ref, hp, detailed=True)
            total = d["total"] or 1
            out[f"collar_{collar}"] = {
                "der": round(d["diarization error rate"], 4),
                "miss": round(d["missed detection"] / total, 4),
                "false_alarm": round(d["false alarm"] / total, 4),
                "confusion": round(d["confusion"] / total, 4),
            }
        return out
    finally:
        tmp.unlink(missing_ok=True)
        ref_tmp.unlink(missing_ok=True)


def score_one(gt_path: Path, hyp_path: Path, log_path: Path | None = None) -> dict:
    import jiwer

    gt = json.loads(gt_path.read_text())
    hyp = load_hyp(hyp_path)
    name = gt_path.stem
    ref_n, hyp_n = normalize(gt["text"]), normalize(hyp_text(hyp))
    w = jiwer.process_words(ref_n, hyp_n)
    out = {
        "id": name,
        "hyp": str(hyp_path),
        "duration_s": gt["duration_s"],
        "num_speakers": gt["num_speakers"],
        "ref_words": len(ref_n.split()),
        "hyp_words": len(hyp_n.split()),
        "wer": round(w.wer, 4),
        "sub": w.substitutions,
        "del": w.deletions,
        "ins": w.insertions,
        "cpwer": cpwer(gt, hyp),
        "der": der(gt_path.with_suffix(".rttm"), hyp, name),
    }
    # The probe log sits beside the transcript (`<id>.transcript.json` + `<id>.log`); without one the
    # empty-chunk view is simply absent rather than zero, so it is never mistaken for a real score.
    if log_path is None:
        cand = hyp_path.with_name(hyp_path.name.replace(".transcript.json", ".log"))
        log_path = cand if cand.exists() else None
    if log_path is not None and log_path.exists():
        windows = empty_chunk_windows(log_path, gt["duration_s"])
        if windows:
            r = " ".join(normalize(s.get("text", "")) for s in drop_windows(gt["segments"], windows))
            h = " ".join(normalize(s.get("text", "")) for s in drop_windows(hyp["segments"], windows))
            we = jiwer.process_words(r, h)
            out["empty_chunks"] = {
                "n_chunks": len(windows),
                "dropped_s": round(sum(we - ws for ws, we in windows), 2),
                "ref_words": len(r.split()),
                "wer_excl_empty": round(we.wer, 4),
                "sub": we.substitutions,
                "del": we.deletions,
                "ins": we.insertions,
            }
    return out


def selftest() -> int:
    """Invariant checks on the metrics themselves, run against the real rendered ground truth.

    Guards the failure mode found 2026-09-27: `der()` read a segment key the app never emits
    (`speakerId` is the only key `NoteStore`/the probe write), so every hypothesis row collapsed onto
    one label and a *perfect* transcript scored ~0.31 confusion. Nothing crashed - the number was
    simply wrong and plausible.

    The three cases pin the properties the metrics must keep:
      * perfect round-trip    -> zero error on all three metrics;
      * collapsed speakers    -> WER stays 0 (text is intact) while cpWER and DER blow up, which is
                                exactly why cpWER exists;
      * permuted speaker ids  -> unchanged (DER and cpWER are both label-permutation invariant).
    Skips cleanly when the rendered set is absent: `gt/` and `data/` are gitignored, so a fresh clone
    has no ground truth to check against.
    """
    import jiwer

    gt_path = ROOT / "gt" / "conv_005_a.json"
    rttm = gt_path.with_suffix(".rttm")
    if not gt_path.exists() or not rttm.exists():
        print(f"skip selftest: {gt_path.name} absent (rendered set is gitignored; render first)")
        return 0
    gt = json.loads(gt_path.read_text())
    name = gt_path.stem
    base = [dict(s) for s in gt["segments"]]
    ids = sorted({segment_speaker(s) for s in base})
    if len(ids) < 2:
        print(f"skip selftest: {name} has {len(ids)} speaker(s), need >=2")
        return 0
    rotate = {k: ids[(i + 1) % len(ids)] for i, k in enumerate(ids)}

    def measure(segments: list[dict]) -> tuple[float, float, float]:
        hyp = {"text": gt["text"], "segments": segments}
        w = jiwer.process_words(normalize(gt["text"]), normalize(hyp_text(hyp)))
        return w.wer, cpwer(gt, hyp)["cpwer"], der(rttm, hyp, name)["collar_0.0"]["der"]

    def bounds(**kw: tuple[float, float]) -> dict[str, tuple[float, float]]:
        return {"WER": kw.get("wer", (0.0, 1.0)),
                "cpWER": kw.get("cpwer", (0.0, 1.0)),
                "DER": kw.get("der", (0.0, 1.0))}

    checks = [
        # (label, segments, {metric: (lo, hi)}) - perfect and permuted must be ~0; the collapsed
        # transcript keeps WER at 0 but must drive cpWER and DER *up*, so those carry lower bounds.
        ("perfect", base, bounds(wer=(0.0, 1e-9), cpwer=(0.0, 1e-9), der=(0.0, 1e-3))),
        ("collapsed", [dict(s, speakerId=0) for s in base],
         bounds(wer=(0.0, 1e-9), cpwer=(0.25, 1.0), der=(0.20, 1.0))),
        ("permuted", [dict(s, speakerId=rotate[segment_speaker(s)]) for s in base],
         bounds(wer=(0.0, 1e-9), cpwer=(0.0, 1e-9), der=(0.0, 1e-3))),
    ]
    bad = 0
    print(f"selftest on {name}: {len(base)} segments, {len(ids)} speakers")
    for label, segs, exp in checks:
        wer, cp, d = measure(segs)
        got = {"WER": wer, "cpWER": cp, "DER": d}
        fails = [f"{k}={got[k]:.4f} not in [{lo}, {hi}]"
                 for k, (lo, hi) in exp.items() if not lo <= got[k] <= hi]
        bad += bool(fails)
        detail = "  ".join(f"{k} {got[k]:.4f} in [{lo}, {hi}]" for k, (lo, hi) in exp.items())
        print(f"  {'ok  ' if not fails else 'FAIL'} {label:10s} {detail}")
        for f in fails:
            print(f"         {f}")
    print("selftest " + ("PASSED" if not bad else f"FAILED ({bad} case(s))"))
    return 1 if bad else 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("gt", nargs="?", help="ground-truth JSON, or a directory with --all")
    ap.add_argument("hyp", nargs="?", help="hypothesis transcript JSON")
    ap.add_argument("--all", metavar="HYPDIR", help="score every gt/<id>.json against <HYPDIR>/<id>.json")
    ap.add_argument("--baseline", help="baseline results JSON to tabulate (see bench/audio_synth/baseline)")
    ap.add_argument("--out", help="write the per-file results to this JSON path")
    ap.add_argument("--selftest", action="store_true", help="check the metrics' own invariants and exit")
    a = ap.parse_args()

    if a.selftest:
        return selftest()

    if a.baseline:
        data = json.loads(Path(a.baseline).read_text())
        runs = data["runs"] if isinstance(data, dict) else data
        print(f"{'file':12s} {'wer':>7s} {'der0.0':>7s} {'der0.25':>8s} {'cpWER':>7s} {'spk':>4s} {'sec':>6s}")
        for r in runs:
            print(f"{r['id']:12s} {r['wer']:7.4f} {r['der']['collar_0.0']['der']:7.4f} "
                  f"{r['der']['collar_0.25']['der']:8.4f} {r['cpwer']['cpwer']:7.4f} "
                  f"{r['cpwer']['ref_speakers']:4d} {r['duration_s']:6.0f}")
        import statistics as st
        print(f"{'MEAN':12s} {st.mean(r['wer'] for r in runs):7.4f} "
              f"{st.mean(r['der']['collar_0.0']['der'] for r in runs):7.4f} "
              f"{st.mean(r['der']['collar_0.25']['der'] for r in runs):8.4f} "
              f"{st.mean(r['cpwer']['cpwer'] for r in runs):7.4f}")
        return 0

    if a.all:
        gts = sorted((ROOT / "gt").glob("*.json"))
        hypdir = Path(a.all)
        runs = []
        for g in gts:
            # `.transcript.json` first: the probe also writes `$name.json`, but that is its own
            # timing/PSS results object, not a transcript.
            h = next((c for c in (hypdir / f"{g.stem}.transcript.json", hypdir / f"{g.stem}.json")
                      if c.exists()), None)
            if h is None:
                print(f"skip {g.stem}: no {g.stem}.json in {hypdir}", file=sys.stderr)
                continue
            runs.append(score_one(g, h))
    else:
        if not a.gt or not a.hyp:
            raise SystemExit(__doc__)
        runs = [score_one(Path(a.gt), Path(a.hyp))]

    for r in runs:
        exc = r.get("empty_chunks", {}).get("wer_excl_empty")
        extra = f"  WER* {exc:.4f} (empty chunks excluded)" if exc is not None else ""
        print(json.dumps(r, indent=1) if len(runs) == 1 else
              f"{r['id']:12s} WER {r['wer']:.4f}  DER {r['der']['collar_0.25']['der']:.4f}  "
              f"cpWER {r['cpwer']['cpwer']:.4f}  ({r['duration_s']:.0f}s, {r['num_speakers']} spk){extra}")
    if a.out and runs:
        Path(a.out).write_text(json.dumps({"runs": runs}, indent=1))
        print(f"wrote {a.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
