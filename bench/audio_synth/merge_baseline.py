#!/usr/bin/env python3
"""Rebuild bench/audio_synth/baseline/results.json from the per-run transcripts.

`run_baseline.sh` scores each run into `baseline/runs/<stamp>/results.json`, so a file that was
re-run later leaves a stale row behind in the aggregate. This picks the newest run directory per
file id (stamp-named, so lexical order is chronological) and re-scores it with score.py, which keeps
`baseline/results.json` - the table `score.py --baseline` prints - reproducible from the run dirs.

`--note` stamps a caveat on every row and on the file: use it when the ground truth has moved since the
hypotheses were recorded (e.g. `--note 'interim: hypothesis from old audio'` after the AMI fragment
strip changed the rendered audio), so a reader is never told a stale number is the current baseline.

    bench/audio_synth/.venv/bin/python bench/audio_synth/merge_baseline.py [--note TEXT] [file-id ...]
"""
import argparse
import glob
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))
import score  # noqa: E402


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("files", nargs="*", default=["conv_005_a", "conv_005_b", "conv_005_c"])
    ap.add_argument("--note", help="caveat stamped on every row (e.g. hypotheses recorded against "
                                   "the pre-fragment-strip audio, so the ground truth has since moved)")
    ap.add_argument("--out", default=str(ROOT / "baseline" / "results.json"))
    a = ap.parse_args(argv[1:])

    files = a.files or ["conv_005_a", "conv_005_b", "conv_005_c"]
    runs = []
    for fid in files:
        hyps = sorted(glob.glob(str(ROOT / "baseline" / "runs" / "*" / f"{fid}.transcript.json")))
        if not hyps:
            print(f"{fid}: no transcript in any run dir, skipped", file=sys.stderr)
            continue
        hyp = Path(hyps[-1])
        r = score.score_one(ROOT / "gt" / f"{fid}.json", hyp)
        r["id"] = fid
        r["hyp"] = str(hyp)
        r["run"] = hyp.parent.name
        if a.note:
            r["note"] = a.note
        runs.append(r)
        print(
            f"{fid} from {r['run']}: WER {r['wer']}  DER {r['der']['collar_0.25']['der']}  "
            f"cpWER {r['cpwer']['cpwer']}"
        )
    if not runs:
        print("nothing to merge", file=sys.stderr)
        return 1
    out = Path(a.out)
    payload: dict = {"runs": runs}
    if a.note:
        payload["note"] = a.note
    json.dump(payload, out.open("w"), indent=1)
    print(f"wrote {len(runs)} runs to {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
