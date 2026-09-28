#!/usr/bin/env bash
# Render a text file (logcat / a summary table) to a PNG, for the progress page.
#   ./text2png.sh <in.txt> <out.png> [title]
# Uses Pillow via `uv run`; no project dependency is added.
set -euo pipefail
IN="${1:?in}"; OUT="${2:?out}"; TITLE="${3:-}"
exec uv run --quiet --with pillow --python 3.12 python - "$IN" "$OUT" "$TITLE" <<'PY'
import sys, textwrap
from PIL import Image, ImageDraw, ImageFont
src, out, title = sys.argv[1], sys.argv[2], sys.argv[3]
text = open(src, errors="replace").read().rstrip("\n")

MONO = "/System/Library/Fonts/Menlo.ttc"
def font(size):
    try: return ImageFont.truetype(MONO, size)
    except Exception: return ImageFont.load_default()

body_f, title_f = font(15), font(20)
COLS, PAD, LH = 150, 24, 20
lines = []
for para in text.split("\n"):
    lines += textwrap.wrap(para, COLS, replace_whitespace=False, drop_whitespace=False) or [""]

H = PAD * 2 + LH * len(lines) + (LH + 10 if title else 0)
W = PAD * 2 + 9 * COLS
img = Image.new("RGB", (W, H), (18, 18, 22))
d = ImageDraw.Draw(img)
y = PAD
if title:
    d.text((PAD, y), title, font=title_f, fill=(140, 210, 255)); y += LH + 10
for ln in lines:
    d.text((PAD, y), ln, font=body_f, fill=(225, 225, 228)); y += LH
img.save(out)
print(f"wrote {out} {W}x{H} lines={len(lines)}")
PY
