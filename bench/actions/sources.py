"""Build transcript/audio excerpts from the downloaded bench/actions sources.

Everything here is read-only over ``bench/actions/data/raw``; it produces plain
dicts that generate.py consumes.

Speaker-turn provenance, per dataset:

* **AMI** - real speaker turns with real times. ``words/<meeting>.<spk>.words.xml``
  holds word-level ``starttime``/``endtime``; ``segments/<meeting>.<spk>.segments.xml``
  groups them into transcriber segments. One segment = one turn. The meeting date
  and start time come from ``corpusResources/meetings.xml``, so a case's
  ``recording_datetime`` is a real fact, not an invention.
* **MeetingBank** - flat transcripts, no speaker labels and no timing. Turns are
  sentence-grouped chunks with ``speaker=null`` and ``start_s/end_s=null``. The
  recording date comes from the ``uid`` (``City_MMDDYYYY_item``) with a documented
  fixed start-of-meeting time; duration is estimated from word count at 150 wpm
  and labelled ``estimated-150wpm``.
* **QMSum** - ``Speaker: text`` dialogue, real speaker labels, no timing. Rows are
  (meeting, query) pairs whose ``input`` repeats the whole meeting, so excerpts are
  de-duplicated by dialogue hash.
"""
from __future__ import annotations

import hashlib
import json
import re
import subprocess
import zipfile
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path

RAW = Path(__file__).resolve().parent / "data" / "raw"

WORDS_PER_MINUTE = 150  # documented estimation rate for untimed corpora
#: Shortest excerpt kept, in words: the plan's 10-minute floor at 150 wpm.
MIN_EXCERPT_WORDS = 1500
MISSING_AMI = ("IS1002a",)

AMI_MEETING_ORDER = [
    "ES2002a", "ES2003a", "ES2004a", "ES2005a", "IS1000a", "IS1001a",
    "IB4001", "TS3003a", "EN2001a",
]

#: Fixed start-of-meeting time for corpora that record only a date. City councils
#: sit in the evening; the value is part of the case contract and is documented in
#: SOURCES.md.
MEETINGBANK_START = (18, 0)


@dataclass
class Excerpt:
    """One usable piece of a source corpus."""

    source: str
    uid: str
    recording_datetime: str
    duration_s: float
    duration_source: str
    turns: list[dict]
    license: str
    url: str
    audio_path: str | None = None
    audio_start_s: float | None = None
    note: str | None = None

    @property
    def words(self) -> int:
        return sum(len(t["text"].split()) for t in self.turns)

    def text(self) -> str:
        return "\n".join(
            (f"{t['speaker']}: {t['text']}" if t["speaker"] else t["text"]) for t in self.turns
        )

    def window(self, start_s: float, end_s: float) -> "Excerpt":
        turns = [t for t in self.turns if t["start_s"] is not None and start_s <= t["start_s"] < end_s]
        return Excerpt(
            source=self.source,
            uid=self.uid,
            recording_datetime=self.recording_datetime,
            duration_s=round(end_s - start_s, 1),
            duration_source="audio-timestamps",
            turns=turns,
            license=self.license,
            url=self.url,
            audio_path=self.audio_path,
            audio_start_s=start_s,
            note=f"window {start_s:.0f}-{end_s:.0f}s of {self.uid}",
        )


# --------------------------------------------------------------------------- #
# AMI
# --------------------------------------------------------------------------- #

#: AMI word layer. ``<w>`` elements always come in pairs, but ``<gap/>``,
#: ``<vocalsound/>`` and ``<disfmarker/>`` are usually self-closing, so the pattern
#: has to handle both forms. The previous single-alternative pattern
#: (``<(w|gap|...)...>(.*?)</\1>`` with ``re.S``) made every self-closing element
#: scan the rest of the document for a closer that never arrives: ~2 s per 3 KB of
#: XML, i.e. minutes per file across 687 word files. Splitting the two forms makes
#: it linear (48 KB in ~1 ms).
_AMI_WORD_RE = re.compile(
    r'<(?P<tag>w|gap|vocalsound|disfmarker)\b(?P<attrs>[^>]*?)/>'
    r'|<(?P<ptag>w|gap|vocalsound|disfmarker)\b(?P<pattrs>[^>]*?)>(?P<body>.*?)</(?P=ptag)>',
    re.S,
)
_AMI_ATTR_RE = re.compile(r'([A-Za-z_:][\w:.\-]*)="([^"]*)"')


def _ami_word_layer(xml: str) -> list[dict]:
    """Parse a ``*.words.xml`` into ``[{id, start, end, text}]`` in document order."""
    out: list[dict] = []
    for m in _AMI_WORD_RE.finditer(xml):
        attrs = _AMI_ATTR_RE.findall(m.group("attrs") or m.group("pattrs") or "")
        wid = next((v for k, v in attrs if k.endswith("id")), None)
        if not wid:
            continue
        start = next((v for k, v in attrs if k == "starttime"), None)
        end = next((v for k, v in attrs if k == "endtime"), None)
        out.append(
            {
                "id": wid,
                "start": float(start) if start else None,
                "end": float(end) if end else None,
                "text": _xml_unescape((m.group("body") or "").strip()),
            }
        )
    return out


_AMI_SEG_RE = re.compile(
    r'<segment [^>]*transcriber_start="([\d.]+)"[^>]*transcriber_end="([\d.]+)"[^>]*>\s*'
    r'<nite:child href="[^"]*#id\(([^)]+)\)(?:\.\.id\(([^)]+)\))?"',
    re.S,
)

#: Gap between two same-speaker segments below which they are one turn.
AMI_TURN_GAP_S = 1.5
#: Segments shorter than this are still kept; they are merged instead of dropped.
AMI_MIN_TURN_WORDS = 4


def _xml_unescape(text: str) -> str:
    return (
        text.replace("&quot;", '"')
        .replace("&apos;", "'")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")
    )


def _ami_meeting_meta(zf: zipfile.ZipFile) -> dict[str, dict]:
    xml = zf.read("corpusResources/meetings.xml").decode("utf-8", "replace")
    meta: dict[str, dict] = {}
    for block in re.findall(r"<meeting\b[^>]*>", xml):
        obs = re.search(r'observation="([^"]+)"', block)
        if not obs:
            continue
        date_only = re.search(r'dateOnly="([^"]+)"', block)
        start = re.search(r'startTime="([^"]+)"', block)
        duration = re.search(r'duration="([\d.]+)"', block)
        if not date_only:
            continue
        raw_date = date_only.group(1)
        for fmt in ("%d-%m-%Y", "%d-%m-%y"):
            try:
                day = datetime.strptime(raw_date, fmt)
                break
            except ValueError:
                day = None
        if day is None:
            continue
        hour, minute = 10, 0
        if start and start.group(1):
            m = re.match(r"(\d{1,2})h(\d{0,2})", start.group(1))
            if m:
                hour, minute = int(m.group(1)), int(m.group(2) or 0)
        meta[obs.group(1)] = {
            "datetime": day.replace(hour=hour, minute=minute).strftime("%Y-%m-%dT%H:%M:%S"),
            "duration_s": float(duration.group(1)) if duration else None,
        }
    return meta


def ami_excerpts(min_duration_s: float = 480.0) -> list[Excerpt]:
    """One Excerpt per AMI meeting (full meeting, real turns, real times)."""
    path = RAW / "ami_annotations.zip"
    out: list[Excerpt] = []
    with zipfile.ZipFile(path) as zf:
        meta = _ami_meeting_meta(zf)
        names = set(zf.namelist())
        for meeting in AMI_MEETING_ORDER:
            if meeting not in meta:
                continue
            audio = RAW / f"ami_{meeting}.wav"
            raw_turns: list[dict] = []
            for seg_name in sorted(n for n in names if n.startswith(f"segments/{meeting}.")):
                speaker = seg_name.split("/")[1].split(".")[1]
                words_name = f"words/{meeting}.{speaker}.words.xml"
                if words_name not in names:
                    continue
                word_xml = zf.read(words_name).decode("utf-8", "replace")
                layer = _ami_word_layer(word_xml)
                words: dict[str, dict] = {
                    w["id"]: {"start": w["start"], "end": w["end"], "text": w["text"]} for w in layer
                }
                order: list[str] = [w["id"] for w in layer]
                index = {wid: i for i, wid in enumerate(order)}
                seg_xml = zf.read(seg_name).decode("utf-8", "replace")
                for start, end, first, last in _AMI_SEG_RE.findall(seg_xml):
                    last = last or first
                    lo, hi = index.get(first), index.get(last)
                    if lo is None or hi is None or hi < lo:
                        continue
                    span = [words[order[i]] for i in range(lo, hi + 1)]
                    text = " ".join(w["text"] for w in span if w["text"]).strip()
                    text = re.sub(r"\s+([,.?!])", r"\1", text)
                    if not text:
                        continue
                    raw_turns.append(
                        {
                            "speaker": f"{meeting}_{speaker}",
                            "start_s": round(float(start), 2),
                            "end_s": round(float(end), 2),
                            "text": text,
                        }
                    )
            raw_turns.sort(key=lambda t: t["start_s"])
            # Merge consecutive segments of one speaker separated by a short pause:
            # the AMI segmenter breaks on breathing pauses, so unmerged segments
            # produce one- and two-word turns that are not real speaker turns.
            turns: list[dict] = []
            for turn in raw_turns:
                prev = turns[-1] if turns else None
                if (
                    prev is not None
                    and prev["speaker"] == turn["speaker"]
                    and turn["start_s"] - (prev["end_s"] or prev["start_s"]) <= AMI_TURN_GAP_S
                ):
                    prev["text"] = f"{prev['text']} {turn['text']}".strip()
                    prev["end_s"] = max(prev["end_s"] or 0.0, turn["end_s"] or 0.0)
                    prev["text"] = re.sub(r"\s+([,.?!])", r"\1", prev["text"])
                else:
                    turns.append(dict(turn))
            turns = [t for t in turns if len(t["text"].split()) >= AMI_MIN_TURN_WORDS]
            if not turns:
                continue
            duration = meta[meeting]["duration_s"] or (turns[-1]["end_s"] or 0)
            out.append(
                Excerpt(
                    source="AMI",
                    uid=meeting,
                    recording_datetime=meta[meeting]["datetime"],
                    duration_s=duration,
                    duration_source="audio-timestamps",
                    turns=turns,
                    license="CC-BY-4.0",
                    url=f"https://groups.inf.ed.ac.uk/ami/corpus/overview.shtml ({meeting})",
                    audio_path=str(audio.relative_to(RAW)) if audio.exists() else None,
                    note=None if duration >= min_duration_s else "short meeting",
                )
            )
    return out


def ami_windows(excerpts: list[Excerpt], target_s: float, count: int, min_s: float = 480.0) -> list[Excerpt]:
    """Non-overlapping windows of roughly ``target_s`` from the AMI meetings."""
    out: list[Excerpt] = []
    for ex in excerpts:
        if len(out) >= count:
            break
        usable_end = ex.turns[-1]["end_s"] or ex.duration_s
        cursor = ex.turns[0]["start_s"] or 0.0
        while cursor + min_s <= usable_end and len(out) < count:
            end = min(cursor + target_s, usable_end)
            window = ex.window(cursor, end)
            if window.turns and (window.turns[-1]["end_s"] or 0) - (window.turns[0]["start_s"] or 0) >= min_s:
                out.append(window)
            cursor = end + 30.0
    return out


# --------------------------------------------------------------------------- #
# MeetingBank
# --------------------------------------------------------------------------- #

_MB_UID_RE = re.compile(r"^(?P<city>[A-Za-z]+?)_(?P<md>\d{2})(?P<dd>\d{2})(?P<yyyy>\d{4})_(?P<item>.+)$")


def meetingbank_excerpts() -> list[Excerpt]:
    out: list[Excerpt] = []
    with open(RAW / "meetingbank_train.json") as fh:
        for line in fh:
            row = json.loads(line)
            m = _MB_UID_RE.match(row["uid"])
            if not m:
                continue
            text = re.sub(r"\s+", " ", row["transcript"]).strip()
            words = len(text.split())
            if words < MIN_EXCERPT_WORDS:
                continue
            try:
                day = datetime(
                    int(m.group("yyyy")), int(m.group("md")), int(m.group("dd")),
                    *MEETINGBANK_START,
                )
            except ValueError:
                continue
            sentences = re.split(r"(?<=[.?!])\s+", text)
            turns, buf, buf_words = [], [], 0
            for sentence in sentences:
                buf.append(sentence)
                buf_words += len(sentence.split())
                if buf_words >= 45:
                    turns.append(
                        {"speaker": None, "start_s": None, "end_s": None, "text": " ".join(buf)}
                    )
                    buf, buf_words = [], 0
            if buf:
                turns.append({"speaker": None, "start_s": None, "end_s": None, "text": " ".join(buf)})
            out.append(
                Excerpt(
                    source="MeetingBank",
                    uid=row["uid"],
                    recording_datetime=day.strftime("%Y-%m-%dT%H:%M:%S"),
                    duration_s=round(words / WORDS_PER_MINUTE * 60, 1),
                    duration_source="estimated-150wpm",
                    turns=turns,
                    license="CC-BY-NC-SA-4.0",
                    url=f"https://huggingface.co/datasets/huuuyeah/meetingbank ({row['uid']})",
                )
            )
    return out


# --------------------------------------------------------------------------- #
# QMSum
# --------------------------------------------------------------------------- #

_QMSUM_MARKER = re.compile(r"\{[^}]*\}")
_QMSUM_SPEAKER = re.compile(r"^([A-Z][A-Za-z0-9 '\-]{1,40}):\s*(.*)$")


def qmsum_excerpts() -> list[Excerpt]:
    import pyarrow.parquet as pq

    table = pq.read_table(RAW / "qmsum_train.parquet", columns=["id", "input"])
    seen: set[str] = set()
    out: list[Excerpt] = []
    for cid, raw_input in zip(table["id"].to_pylist(), table["input"].to_pylist()):
        lines = raw_input.split("\n")
        body = [ln for ln in lines[1:] if _QMSUM_SPEAKER.match(ln)]
        if len(body) < 40:
            continue
        digest = hashlib.sha1("\n".join(body[:8]).encode()).hexdigest()[:16]
        if digest in seen:
            continue
        seen.add(digest)
        turns: list[dict] = []
        for line in body:
            m = _QMSUM_SPEAKER.match(line)
            text = _QMSUM_MARKER.sub(" ", m.group(2)).strip()
            text = re.sub(r"\s+", " ", text)
            if not text:
                continue
            speaker = m.group(1).strip()
            if turns and turns[-1]["speaker"] == speaker:
                turns[-1]["text"] = (turns[-1]["text"] + " " + text).strip()
            else:
                turns.append({"speaker": speaker, "start_s": None, "end_s": None, "text": text})
        words = sum(len(t["text"].split()) for t in turns)
        if words < MIN_EXCERPT_WORDS:
            continue
        out.append(
            Excerpt(
                source="QMSum",
                uid=cid,
                # QMSum carries no date; the anchor is assigned by the generator
                # from a fixed deterministic sequence and recorded per case.
                recording_datetime="",
                duration_s=round(words / WORDS_PER_MINUTE * 60, 1),
                duration_source="estimated-150wpm",
                turns=turns,
                license="CC-BY-4.0 (dialogue: QMSum MIT)",
                url=f"https://github.com/ZoomioFoundation/QuerySum (row {cid})",
            )
        )
    return out


# --------------------------------------------------------------------------- #
# SLURP
# --------------------------------------------------------------------------- #

def _flac_duration(blob: bytes) -> float:
    """Exact clip length from the FLAC STREAMINFO block.

    The test split has 13 078 clips; shelling out to ``ffprobe`` per clip cost
    ~400 s and the parse is 36 bits of header, so read it directly. STREAMINFO is
    the first metadata block: 4-byte "fLaC" + 4-byte block header + min/max
    block size (2+2), min/max frame size (3+3), then a packed 64-bit word holding
    sample rate (20) | channels (3) | bits per sample (5) | total samples (36).
    """
    if len(blob) >= 26 and blob[:4] == b"fLaC":
        packed = int.from_bytes(blob[18:26], "big")
        rate = packed >> 44
        total = packed & ((1 << 36) - 1)
        if rate and total:
            return total / rate
    proc = subprocess.run(
        ["ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", "-"],
        input=blob,
        capture_output=True,
    )
    try:
        return float(proc.stdout.decode().strip())
    except ValueError:
        return 0.0


#: SLURP test-split intent label order (from the HF dataset card / feature metadata).
def slurp_intent_names() -> list[str]:
    import json

    import pyarrow.parquet as pq

    meta = pq.ParquetFile(RAW / "slurp_text_test_0.parquet").schema_arrow.metadata
    features = json.loads(meta[b"huggingface"])["info"]["features"]
    return list(features["intent"]["names"])


def slurp_clips(
    intents: set[str] | None = None,
    min_duration_s: float = 0.0,
    max_duration_s: float = 1e9,
) -> list[dict]:
    """SLURP test clips joined across the audio and transcript parquets.

    ``intents`` filters *before* the audio column is materialised: the test split
    is ~1.2 GB of FLAC and only the action-shaped intents are ever wanted.
    """
    import pyarrow.parquet as pq

    names = slurp_intent_names()
    wanted_ids: set[int] | None = None
    if intents is not None:
        wanted_ids = {names.index(i) for i in intents if i in names}

    text_rows: dict[int, dict] = {}
    for name in ("slurp_text_test_0.parquet", "slurp_text_test_1.parquet"):
        table = pq.read_table(
            RAW / name, columns=["slurp_id", "sentence", "annotation", "intent"]
        )
        for sid, sentence, annotation, intent in zip(
            table["slurp_id"].to_pylist(),
            table["sentence"].to_pylist(),
            table["annotation"].to_pylist(),
            table["intent"].to_pylist(),
        ):
            intent = int(intent)
            if wanted_ids is not None and intent not in wanted_ids:
                continue
            text_rows[sid] = {
                "sentence": sentence,
                "annotation": annotation,
                "intent": names[intent] if 0 <= intent < len(names) else str(intent),
                "intent_id": intent,
            }

    clips: list[dict] = []
    for name in ("slurp_test_0.parquet", "slurp_test_1.parquet"):
        parquet = pq.ParquetFile(RAW / name)
        for batch in parquet.iter_batches(batch_size=512, columns=["slurp_id", "audio"]):
            for sid, audio in zip(batch["slurp_id"].to_pylist(), batch["audio"].to_pylist()):
                meta = text_rows.get(sid)
                if not meta or not audio or not audio.get("bytes"):
                    continue
                blob = audio["bytes"]
                duration = _flac_duration(blob)
                if not (min_duration_s <= duration <= max_duration_s):
                    continue
                clips.append(
                    {
                        "slurp_id": sid,
                        "sentence": meta["sentence"],
                        "annotation": meta["annotation"],
                        "intent": meta["intent"],
                        "path": audio["path"],
                        "bytes": blob,
                        "duration_s": round(duration, 3),
                    }
                )
    return clips


def decode_flac_to_wav(blob: bytes, target_rate: int = 16000) -> bytes:
    proc = subprocess.run(
        ["ffmpeg", "-v", "error", "-i", "pipe:0", "-ac", "1", "-ar", str(target_rate),
         "-f", "wav", "pipe:1"],
        input=blob,
        capture_output=True,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"ffmpeg failed: {proc.stderr.decode()[:200]}")
    return proc.stdout


def wav_seconds(path: Path) -> float:
    proc = subprocess.run(
        ["ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", str(path)],
        capture_output=True,
    )
    try:
        return float(proc.stdout.decode().strip())
    except ValueError:
        return 0.0


def wav_pcm(data: bytes) -> tuple[bytes, int]:
    """Return (raw PCM payload, sample rate) from an in-memory WAV."""
    if data[:4] != b"RIFF" or data[8:12] != b"WAVE":
        raise ValueError("not a WAV stream")
    pos, rate, payload = 12, 16000, b""
    while pos + 8 <= len(data):
        cid, size = data[pos : pos + 4], int.from_bytes(data[pos + 4 : pos + 8], "little")
        body = data[pos + 8 : pos + 8 + size]
        if cid == b"fmt ":
            rate = int.from_bytes(body[4:8], "little")
        elif cid == b"data":
            payload = body
        pos += 8 + size + (size % 2)
    return payload, rate
