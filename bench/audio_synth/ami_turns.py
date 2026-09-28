#!/usr/bin/env python3
"""Extract speaker-attributed dialogue turns from the AMI corpus annotation zip.

`bench/actions/data/raw/ami_annotations.zip` (downloaded by `bench/actions/fetch_data.py`) holds
per-speaker word XML (`words/<meeting>.<letter>.words.xml`): every word carries `starttime`/`endtime`
and its speaker is the file's letter (A/B/C/D), with punctuation as separate `punc="true"` elements.

Turns are rebuilt by walking the merged, time-ordered word stream of all speakers and cutting whenever
the speaker changes or the gap exceeds `--max-gap`. Overlaps are resolved by keeping the speaker that
starts first, so the rendered script never has two voices talking at once (the brief requires
overlap-free audio).

  uv run bench/audio_synth/ami_turns.py --list
  uv run bench/audio_synth/ami_turns.py --meeting ES2002a --out /tmp/es2002a.json
"""
from __future__ import annotations

import argparse
import json
import re
import zipfile
from dataclasses import dataclass
from pathlib import Path
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parent
REPO = ROOT.parent.parent
ZIP = REPO / "bench" / "actions" / "data" / "raw" / "ami_annotations.zip"
NS = "{http://nite.sourceforge.net/}"

#: Elements that carry no lexical content (breath, laughter, ...) and would render as noise.
NON_WORD_TAGS = {"vocalsound", "kinc", "gap", "disfmarker", "event"}

#: No space before these when joining words back into a sentence.
NO_SPACE_BEFORE = {",", ".", "?", "!", "'s", "n't", ":", ";", ")", "]", "%", "'", "’"}

#: Annotation markup rather than speech: AMI writes unlexicalised items as `_`-joined letters
#: (`N_X_T_`, `X_H_T_M_L_`), which Kokoro reads out as a string of letter names.
MARKUP = re.compile(r"_")


@dataclass
class Word:
    speaker: str
    text: str
    start: float
    end: float
    punc: bool
    trunc: bool = False


@dataclass
class Turn:
    speaker: str
    text: str
    start: float
    end: float


def meeting_names(zf: zipfile.ZipFile) -> list[str]:
    """Meeting ids that have at least one speaker's word file, sorted."""
    out = set()
    for name in zf.namelist():
        m = re.fullmatch(r"words/([A-Z]{2}\d{4}[a-z])\.([A-D])\.words\.xml", name)
        if m:
            out.add(m.group(1))
    return sorted(out)


def is_fragment(w: Word) -> bool:
    """True for AMI annotation that is not speech: a cut-off word or `_`-joined markup.

    AMI flags truncated words with `trunc="true"` (`th`, `p`, `br`, `Bi`, `interac`); the transcriber
    heard the speaker cut off mid-word, so the token is a fragment, not a lexical item. Unlexicalised
    items are written as `_`-joined letters (`N_X_T_`, `X_H_T_M_L_`). Kokoro reads both as strings of
    letter names, which no transcriber can match, so they only add unmatchable reference words.
    """
    return w.trunc or "_" in w.text


def parse_speaker(zf: zipfile.ZipFile, meeting: str, letter: str,
                  drop_fragments: bool = True) -> list[Word]:
    raw = zf.read(f"words/{meeting}.{letter}.words.xml")
    root = ElementTree.fromstring(raw)
    words: list[Word] = []
    for el in root:
        tag = el.tag.replace(NS, "")
        if tag in NON_WORD_TAGS:
            continue
        if tag != "w":
            continue
        text = (el.text or "").strip()
        if not text:
            continue
        w = Word(
            speaker=letter,
            text=text,
            start=float(el.get("starttime", 0.0)),
            end=float(el.get("endtime", 0.0)),
            punc=el.get("punc") == "true",
            trunc=el.get("trunc") == "true",
        )
        if drop_fragments and is_fragment(w):
            continue
        words.append(w)
    return words


def join_words(words: list[Word]) -> str:
    out = ""
    for w in words:
        t = w.text
        if not out:
            out = t
        elif w.punc or t in NO_SPACE_BEFORE:
            out += t
        else:
            out += " " + t
    return re.sub(r"\s+", " ", out).strip()


def to_turns(words: list[Word], max_gap: float = 1.5, min_words: int = 4) -> list[Turn]:
    """Merge all speakers' words into overlap-free turns.

    Overlap handling: a word whose start is before the running cursor is dropped when its speaker is not
    already the current one, so at most one voice is active at any instant.
    """
    words = sorted(words, key=lambda w: (w.start, w.speaker))
    turns: list[Turn] = []
    cur: list[Word] = []
    cur_speaker: str | None = None
    cursor = 0.0

    def flush() -> None:
        nonlocal cur
        if not cur:
            return
        lexical = [w for w in cur if not w.punc]
        if len(lexical) >= min_words:
            turns.append(
                Turn(
                    speaker=cur_speaker or "A",
                    text=join_words(cur),
                    start=cur[0].start,
                    end=max(w.end for w in cur),
                )
            )
        cur = []

    for w in words:
        if cur and (w.speaker != cur_speaker or w.start - cursor > max_gap):
            flush()
        if cur and w.start < cursor:
            # Backchannel/interjection inside the current turn: fold it in only when the same speaker.
            if w.speaker != cur_speaker:
                continue
        if not cur:
            cur_speaker = w.speaker
        cur.append(w)
        cursor = max(cursor, w.end)
    flush()
    return turns


def meeting_turns(zf: zipfile.ZipFile, meeting: str, **kw) -> list[Turn]:
    words: list[Word] = []
    for letter in "ABCD":
        try:
            words += parse_speaker(zf, meeting, letter)
        except KeyError:
            continue
    return to_turns(words, **kw)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--list", action="store_true")
    ap.add_argument("--meeting")
    ap.add_argument("--out")
    ap.add_argument("--max-gap", type=float, default=1.5)
    ap.add_argument("--min-words", type=int, default=4)
    a = ap.parse_args()

    with zipfile.ZipFile(ZIP) as zf:
        if a.list:
            for m in meeting_names(zf):
                turns = meeting_turns(zf, m, max_gap=a.max_gap, min_words=a.min_words)
                words = sum(len(t.text.split()) for t in turns)
                by: dict[str, int] = {}
                for t in turns:
                    by[t.speaker] = by.get(t.speaker, 0) + len(t.text.split())
                total = sum(by.values()) or 1
                shares = ",".join(f"{v / total:.4f}" for _, v in sorted(by.items()))
                print(f"{m}\tturns={len(turns)}\twords={words}\tspeakers={len(by)}\tshares={shares}")
            return 0
        turns = meeting_turns(zf, a.meeting, max_gap=a.max_gap, min_words=a.min_words)
    payload = [{"speaker": t.speaker, "text": t.text, "start": t.start, "end": t.end} for t in turns]
    if a.out:
        Path(a.out).write_text(json.dumps(payload, indent=1))
    else:
        print(json.dumps(payload[:10], indent=1))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
