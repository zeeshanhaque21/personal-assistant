#!/usr/bin/env python3
"""Download the bench/actions source datasets into bench/actions/data/raw/.

Resumable (HTTP Range) so an interrupted run can just be re-invoked.
Raw data is gitignored via the root `.gitignore` rule `/bench/*/data/`.

  uv run bench/actions/fetch_data.py [name ...]
"""
from __future__ import annotations

import os
import sys
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path

RAW = Path(__file__).resolve().parent / "data" / "raw"
UA = {"User-Agent": "note-buddy-bench-fetch/1.0"}

AMI_MEETINGS = [
    "ES2002a", "ES2003a", "ES2004a", "IS1000a", "IS1001a",
    "IB4001", "TS3003a", "EN2001a", "ES2005a", "IS1002a",
]

SOURCES: dict[str, tuple[str, str]] = {
    # MeetingBank transcripts (huuuyeah/meetingbank, CC-BY-NC-SA-4.0 per card)
    "meetingbank_train": (
        "https://huggingface.co/datasets/huuuyeah/meetingbank/resolve/main/train.json",
        "meetingbank_train.json",
    ),
    # QMSum via pszemraj/qmsum-cleaned (Apache-2.0 packaging of QMSum, MIT)
    "qmsum_train": (
        "https://huggingface.co/datasets/pszemraj/qmsum-cleaned/resolve/main/data/train-00000-of-00001.parquet",
        "qmsum_train.parquet",
    ),
    # google/mobile-actions (CC-BY-4.0)
    "mobile_actions": (
        "https://huggingface.co/datasets/google/mobile-actions/resolve/main/dataset.jsonl",
        "mobile_actions.jsonl",
    ),
    # nvidia/When2Call (CC-BY-4.0)
    "when2call": (
        "https://huggingface.co/datasets/nvidia/When2Call/resolve/main/test/when2call_test_llm_judge.jsonl",
        "when2call_judge.jsonl",
    ),
    # SLURP audio + intents (CC-BY-4.0); test split has 13078 clips.
    "slurp_test_0": (
        "https://huggingface.co/datasets/yhfang/slurp_dataset_audio_subset/resolve/main/data/test-00000-of-00002-fb930e3f9671bc33.parquet",
        "slurp_test_0.parquet",
    ),
    "slurp_test_1": (
        "https://huggingface.co/datasets/yhfang/slurp_dataset_audio_subset/resolve/main/data/test-00001-of-00002-c20c576ba1dfe2ff.parquet",
        "slurp_test_1.parquet",
    ),
    # SLURP transcripts + intent labels (no audio); joined to the audio parquets by slurp_id.
    "slurp_text_test_0": (
        "https://huggingface.co/datasets/qmeeus/slurp/resolve/main/data/test-00000-of-00002-252f381b70e1d25d.parquet",
        "slurp_text_test_0.parquet",
    ),
    "slurp_text_test_1": (
        "https://huggingface.co/datasets/qmeeus/slurp/resolve/main/data/test-00001-of-00002-98f9c20d1ab96932.parquet",
        "slurp_text_test_1.parquet",
    ),
    # MeetingBank audio, Seattle city council MP3s (CC-BY-NC-SA-4.0)
    "meetingbank_audio_seattle_1": (
        "https://huggingface.co/datasets/huuuyeah/MeetingBank_Audio/resolve/main/Seattle/mp3/Seattle-mp3-1.zip",
        "Seattle-mp3-1.zip",
    ),
    # AMI annotations (CC-BY-4.0) and headset-mix audio from the official mirror
    "ami_annotations": (
        "https://groups.inf.ed.ac.uk/ami/AMICorpusAnnotations/ami_public_manual_1.6.2.zip",
        "ami_annotations.zip",
    ),
}
for _m in AMI_MEETINGS:
    SOURCES[f"ami_{_m}"] = (
        f"https://groups.inf.ed.ac.uk/ami/AMICorpusMirror/amicorpus/{_m}/audio/{_m}.Mix-Headset.wav",
        f"ami_{_m}.wav",
    )


def _remote_size(url: str) -> int | None:
    req = urllib.request.Request(url, headers=UA, method="HEAD")
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            n = r.headers.get("Content-Length")
            return int(n) if n else None
    except Exception:
        return None


def download(name: str) -> str:
    url, filename = SOURCES[name]
    dest = RAW / filename
    dest.parent.mkdir(parents=True, exist_ok=True)
    have = dest.stat().st_size if dest.exists() else 0
    total = _remote_size(url)
    if total is not None and have == total:
        return f"{name}: cached {have / 1e6:.1f} MB"
    headers = dict(UA)
    if have:
        headers["Range"] = f"bytes={have}-"
    started = time.time()
    req = urllib.request.Request(url, headers=headers)
    mode = "ab" if have else "wb"
    try:
        with urllib.request.urlopen(req, timeout=600) as r, open(dest, mode) as f:
            if have and r.status != 206:
                f.seek(0)
                f.truncate()
                have = 0
            while True:
                chunk = r.read(1 << 20)
                if not chunk:
                    break
                f.write(chunk)
    except urllib.error.HTTPError as e:
        if have and e.code == 416:  # already complete
            return f"{name}: cached {have / 1e6:.1f} MB"
        raise
    size = dest.stat().st_size
    dt = max(time.time() - started, 0.001)
    return f"{name}: {size / 1e6:.1f} MB in {dt:.0f}s ({size / 1e6 / dt:.1f} MB/s)"


def main() -> int:
    names = sys.argv[1:] or list(SOURCES)
    unknown = [n for n in names if n not in SOURCES]
    if unknown:
        print("unknown source(s):", ", ".join(unknown), file=sys.stderr)
        print("available:", ", ".join(SOURCES), file=sys.stderr)
        return 2
    RAW.mkdir(parents=True, exist_ok=True)
    with ThreadPoolExecutor(max_workers=6) as pool:
        futures = {pool.submit(download, n): n for n in names}
        for fut in as_completed(futures):
            name = futures[fut]
            try:
                print(fut.result(), flush=True)
            except Exception as e:  # noqa: BLE001 - report and continue
                print(f"{name}: FAILED {type(e).__name__}: {e}", flush=True)
    print("total bytes:", sum(p.stat().st_size for p in RAW.iterdir() if p.is_file()))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
