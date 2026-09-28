#!/usr/bin/env python3
"""Score benchmark outputs against the shared references in bench/data.

  bench/score.py wer <hypothesis.txt> [reference.json]
  bench/score.py der <hypothesis.rttm> [reference.rttm]

Run through uv so the metric libraries are available:
  uv run --with jiwer --with pyannote.metrics bench/score.py ...

Text normalization is Whisper's `EnglishTextNormalizer` when `whisper-normalizer` is importable
(installed in `bench/audio_synth/.venv`), otherwise the equivalent rules implemented below.
Both sides of every comparison go through the same `normalize`, and `wer` reports which one ran
under the `normalizer` key, so scores from different environments are never silently compared.
"""
import json
import re
import sys
import unicodedata
from pathlib import Path

DATA = Path(__file__).resolve().parent / "data"
REF_TEXT = DATA / "ref_openai_gpt-4o-transcribe.json"
REF_RTTM = DATA / "pyannote_sample.rttm"

#: Filler words dropped from both sides (`EnglishTextNormalizer.ignore_patterns`).
FILLERS = r"\b(hmm|mm|mhm|mmm|uh|um)\b"

#: Contractions expanded on both sides (`EnglishTextNormalizer.replacers`).
CONTRACTIONS = {
    r"\bwon't\b": "will not", r"\bcan't\b": "can not", r"\blet's\b": "let us",
    r"\bain't\b": "aint", r"\by'all\b": "you all", r"\bwanna\b": "want to",
    r"\bkinda\b": "kind of", r"\bsorta\b": "sort of", r"\bdunno\b": "do not know",
    r"\bgotta\b": "got to", r"\bgonna\b": "going to", r"\bi'ma\b": "i am going to",
    r"\bimma\b": "i am going to", r"\bwoulda\b": "would have", r"\bcoulda\b": "could have",
    r"\bshoulda\b": "should have", r"\bcause\b": "because", r"\bma'am\b": "madam",
    r"\bmr\b": "mister ", r"\bmrs\b": "missus ", r"\bst\b": "saint ", r"\bdr\b": "doctor ",
    r"\bprof\b": "professor ", r"\bcapt\b": "captain ", r"\bgov\b": "governor ",
    r"\bald\b": "alderman ", r"\bgen\b": "general ", r"\bsen\b": "senator ",
    r"\brep\b": "representative ", r"\bpres\b": "president ", r"\brev\b": "reverend ",
    r"\bhon\b": "honorable ", r"\basst\b": "assistant ", r"\bassoc\b": "associate ",
    r"\blt\b": "lieutenant ", r"\bcol\b": "colonel ", r"\bjr\b": "junior ",
    r"\bsr\b": "senior ", r"\besq\b": "esquire ",
    r"'d been\b": " had been", r"'s been\b": " has been", r"'d gone\b": " had gone",
    r"'s gone\b": " has gone", r"'d done\b": " had done", r"'s got\b": " has got",
    r"n't\b": " not", r"'re\b": " are", r"'s\b": " is", r"'d\b": " would",
    r"'ll\b": " will", r"'t\b": " not", r"'ve\b": " have", r"'m\b": " am",
}

#: Common British spellings mapped to American ones (the library ships a larger list).
UK_US = {
    "behaviour": "behavior", "behaviours": "behaviors", "colour": "color", "colours": "colors",
    "favour": "favor", "favourite": "favorite", "flavour": "flavor", "honour": "honor",
    "humour": "humor", "labour": "labor", "neighbour": "neighbor", "rumour": "rumor",
    "centre": "center", "centres": "centers", "metre": "meter", "metres": "meters",
    "litre": "liter", "litres": "liters", "fibre": "fiber", "theatre": "theater",
    "organise": "organize", "organised": "organized", "organising": "organizing",
    "realise": "realize", "realised": "realized", "realising": "realizing",
    "recognise": "recognize", "recognised": "recognized", "apologise": "apologize",
    "analyse": "analyze", "analysed": "analyzed", "catalogue": "catalog",
    "programme": "program", "programmes": "programs", "defence": "defense",
    "offence": "offense", "licence": "license", "practise": "practice",
    "travelling": "traveling", "travelled": "traveled", "cancelled": "canceled",
    "modelling": "modeling", "labelled": "labeled", "grey": "gray",
}

_UNITS = {
    "zero": 0, "one": 1, "two": 2, "three": 3, "four": 4, "five": 5, "six": 6, "seven": 7,
    "eight": 8, "nine": 9, "ten": 10, "eleven": 11, "twelve": 12, "thirteen": 13,
    "fourteen": 14, "fifteen": 15, "sixteen": 16, "seventeen": 17, "eighteen": 18,
    "nineteen": 19,
}
_TENS = {"twenty": 20, "thirty": 30, "forty": 40, "fifty": 50, "sixty": 60, "seventy": 70,
         "eighty": 80, "ninety": 90}
_SCALES = {"hundred": 100, "thousand": 1000, "million": 10 ** 6, "billion": 10 ** 9}
_ORDINALS = {
    "first": "1st", "second": "2nd", "third": "3rd", "fourth": "4th", "fifth": "5th",
    "sixth": "6th", "seventh": "7th", "eighth": "8th", "ninth": "9th", "tenth": "10th",
    "eleventh": "11th", "twelfth": "12th", "thirteenth": "13th", "fourteenth": "14th",
    "fifteenth": "15th", "sixteenth": "16th", "seventeenth": "17th", "eighteenth": "18th",
    "nineteenth": "19th", "twentieth": "20th", "thirtieth": "30th", "fortieth": "40th",
    "fiftieth": "50th", "sixtieth": "60th", "seventieth": "70th", "eightieth": "80th",
    "ninetieth": "90th", "hundredth": "100th", "thousandth": "1000th", "millionth": "1000000th",
}
_NUMBER_WORDS = set(_UNITS) | set(_TENS) | set(_SCALES)


def _run_to_int(words):
    """`['four', 'thousand', 'two', 'hundred']` -> 4200, or None if it does not parse."""
    total = cur = 0
    for w in words:
        if w in _UNITS:
            cur += _UNITS[w]
        elif w in _TENS:
            cur += _TENS[w]
        elif w in _SCALES:
            scale = _SCALES[w]
            if scale == 100:
                cur = (cur or 1) * 100
            else:
                total += (cur or 1) * scale
                cur = 0
        else:
            return None
    return total + cur


def _strip_symbols(text, keep=".%$¢€£"):
    """Replace diacritics and symbol/punctuation characters with a space, keeping `keep`.

    Matches `whisper_normalizer.basic.remove_symbols_and_diacritics`, which separates on
    punctuation rather than deleting it (`late'because` -> `late because`).
    """
    text = unicodedata.normalize("NFKD", text)
    return "".join(c if c in keep or unicodedata.category(c) not in ("Mn",) and unicodedata.category(c)[0] not in "MSP" else " " for c in text)


class _FallbackEnglishNormalizer:
    """Stand-in for `whisper_normalizer.EnglishTextNormalizer` when the package is not installed.

    Implements the same rule order: brackets/parentheses, fillers, contractions, digit commas,
    trailing periods, symbols, number words -> digits (including ordinals), UK -> US spelling.
    """

    def __call__(self, s: str) -> str:
        s = s.lower()
        s = re.sub(r"[<\[][^>\]]*[>\]]", "", s)
        s = re.sub(r"\(([^)]+?)\)", "", s)
        s = re.sub(FILLERS, "", s)
        s = re.sub(r"\s+'", "'", s)
        for pattern, replacement in CONTRACTIONS.items():
            s = re.sub(pattern, replacement, s)
        s = re.sub(r"(\d),(\d)", r"\1\2", s)
        s = re.sub(r"\.([^0-9]|$)", r" \1", s)
        s = _strip_symbols(s)
        out, run = [], []

        def flush():
            if not run:
                return
            value = _run_to_int(run)
            out.append(str(value) if value is not None else " ".join(run))
            run.clear()

        for token in s.split():
            if token in _NUMBER_WORDS:
                run.append(token)
                continue
            ordinal = _ORDINALS.get(token)
            if ordinal is not None and ordinal[:-2].isdigit() and int(ordinal[:-2]) < 10:
                # `twenty` + `fifth` -> `25th`, the way `EnglishNumberNormalizer` joins them.
                value = _run_to_int(run) if run else 0
                if run and value is not None and value % 10 == 0:
                    out.append(f"{value + int(ordinal[:-2])}th")
                    run.clear()
                    continue
            flush()
            out.append(ordinal or UK_US.get(token, token))
        flush()
        s = " ".join(out)
        s = re.sub(r"[.$¢€£]([^0-9])", r" \1", s)
        s = re.sub(r"([^0-9])%", r"\1 ", s)
        return " ".join(s.split())


_NORMALIZER = None


def _normalizer():
    """`(name, callable)`, resolved once: the Whisper library when installed, else the fallback."""
    global _NORMALIZER
    if _NORMALIZER is None:
        try:
            from whisper_normalizer.english import EnglishTextNormalizer

            _NORMALIZER = ("whisper_normalizer", EnglishTextNormalizer())
        except ImportError:
            _NORMALIZER = ("fallback", _FallbackEnglishNormalizer())
    return _NORMALIZER


def normalize(text):
    """Canonical text form shared by reference and hypothesis, so WER is not punctuation noise."""
    return _normalizer()[1](text)


def normalizer_name():
    """Name of the active normalizer, reported alongside every WER so runs stay comparable."""
    return _normalizer()[0]


def wer(hyp_path, ref_path=REF_TEXT):
    import jiwer

    ref = json.loads(Path(ref_path).read_text())["text"]
    hyp = Path(hyp_path).read_text()
    out = jiwer.process_words(normalize(ref), normalize(hyp))
    print(json.dumps({"wer": round(out.wer, 4), "sub": out.substitutions, "del": out.deletions, "ins": out.insertions, "ref_words": len(normalize(ref).split()), "normalizer": normalizer_name()}))


def load_rttm(path):
    from pyannote.core import Annotation, Segment

    ann = Annotation()
    for i, line in enumerate(Path(path).read_text().splitlines()):
        f = line.split()
        if len(f) >= 8 and f[0] == "SPEAKER":
            start, dur = float(f[3]), float(f[4])
            # RTTM labels may contain spaces (e.g. `Speaker 1`), which pushes the line past 10
            # fields and shifts the trailing `<NA> <NA>`. Reading field 7 alone then truncates every
            # label to `Speaker` and collapses all speakers into one, so a *perfect* hypothesis
            # scores ~100% DER instead of 0. Take everything between `stype` and the trailing NAs.
            label = f[7:]
            if label[-2:] == ["<NA>", "<NA>"]:
                label = label[:-2]
            ann[Segment(start, start + dur), i] = " ".join(label)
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
