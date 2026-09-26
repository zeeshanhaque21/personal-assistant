#!/usr/bin/env python3
"""Score benchmark outputs against the shared references in bench/data.

  bench/score.py wer <hypothesis.txt> [reference.json]
  bench/score.py der <hypothesis.rttm> [reference.rttm]

Run through uv so the metric libraries are available:
  uv run --with jiwer --with pyannote.metrics bench/score.py ...
"""
import json
import re
import sys
from pathlib import Path

DATA = Path(__file__).resolve().parent / "data"
REF_TEXT = DATA / "ref_openai_gpt-4o-transcribe.json"
REF_RTTM = DATA / "pyannote_sample.rttm"


def normalize(text):
    text = text.lower().replace("-", " ")
    text = re.sub(r"[^a-z0-9' ]+", " ", text)
    return " ".join(text.split())


def wer(hyp_path, ref_path=REF_TEXT):
    import jiwer

    ref = json.loads(Path(ref_path).read_text())["text"]
    hyp = Path(hyp_path).read_text()
    out = jiwer.process_words(normalize(ref), normalize(hyp))
    print(json.dumps({"wer": round(out.wer, 4), "sub": out.substitutions, "del": out.deletions, "ins": out.insertions, "ref_words": len(normalize(ref).split())}))


def load_rttm(path):
    from pyannote.core import Annotation, Segment

    ann = Annotation()
    for i, line in enumerate(Path(path).read_text().splitlines()):
        f = line.split()
        if len(f) >= 8 and f[0] == "SPEAKER":
            start, dur = float(f[3]), float(f[4])
            ann[Segment(start, start + dur), i] = f[7]
    return ann


def der(hyp_path, ref_path=REF_RTTM):
    from pyannote.metrics.diarization import DiarizationErrorRate

    ref, hyp = load_rttm(ref_path), load_rttm(hyp_path)
    result = {}
    for collar in (0.0, 0.25):
        metric = DiarizationErrorRate(collar=collar, skip_overlap=False)
        d = metric(ref, hyp, detailed=True)
        result[f"collar_{collar}"] = {
            "der": round(d["diarization error rate"], 4),
            "miss": round(d["missed detection"] / d["total"], 4),
            "false_alarm": round(d["false alarm"] / d["total"], 4),
            "confusion": round(d["confusion"] / d["total"], 4),
        }
    result["hyp_speakers"] = len(hyp.labels())
    print(json.dumps(result))


if __name__ == "__main__":
    if len(sys.argv) < 3 or sys.argv[1] not in ("wer", "der"):
        sys.exit(__doc__)
    {"wer": wer, "der": der}[sys.argv[1]](*sys.argv[2:])
