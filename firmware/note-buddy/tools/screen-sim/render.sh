#!/usr/bin/env bash
# Render every on-device screen on the Mac with the firmware's real drawing code.
# Usage: tools/screen-sim/render.sh [out_dir]   (default: build/screens)
# Writes one PNG per screen at 3x plus sheet.png, a labelled contact sheet at 2x.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
src="$repo/note_buddy"
gfx="${ADAFRUIT_GFX:-$HOME/Documents/Arduino/libraries/Adafruit_GFX_Library}"
out="$(mkdir -p "${1:-$repo/build/screens}" && cd "${1:-$repo/build/screens}" && pwd)"
mkdir -p "$repo/build"
tree="$(mktemp -d "$repo/build/screen-sim.XXXXXX")"

# Mirror the sketch layout so ui.cpp's relative includes resolve, then shadow the ESP32-only headers with stubs.
mkdir -p "$tree/src/app" "$tree/src/display" "$tree/out"
cp "$src"/config.h "$src"/types.h "$src"/logo_bitmap.h "$tree/"
cp "$src"/src/app/*.h "$tree/src/app/"
cp "$src"/src/app/draw.cpp "$src"/src/app/ui.cpp "$src"/src/app/battery.cpp "$tree/src/app/"
[ -f "$src/src/app/icons.cpp" ] && cp "$src/src/app/icons.cpp" "$tree/src/app/"
cp "$here"/stubs/globals.h "$here"/stubs/sounds.h "$tree/"
cp "$here"/stubs/epaper_driver_bsp.h "$tree/src/display/"

cd "$tree"
clang++ -std=c++17 -O1 -w -I "$here/stubs" -I "$gfx" -I . \
  "$here/sim.cpp" src/app/*.cpp -o sim
./sim "${SCREEN_SIM_ONLY:-}"

uv run -q --with pillow python - "$tree/out" "$out" <<'PY'
import sys, pathlib
from PIL import Image, ImageDraw
src, out = map(pathlib.Path, sys.argv[1:3])
files = sorted(src.glob("*.pbm"))
cols, scale, pad, label = 6, 2, 16, 18
cell_w, cell_h = 200 * scale + pad, 200 * scale + pad + label
sheet = Image.new("RGB", (cols * cell_w + pad, ((len(files) + cols - 1) // cols) * cell_h + pad), (40, 40, 44))
d = ImageDraw.Draw(sheet)
for i, f in enumerate(files):
    img = Image.open(f).convert("L")
    img.resize((600, 600), Image.NEAREST).save(out / (f.stem + ".png"))
    x, y = pad + (i % cols) * cell_w, pad + (i // cols) * cell_h
    d.text((x, y), f.stem, fill=(220, 220, 220))
    sheet.paste(img.resize((200 * scale, 200 * scale), Image.NEAREST).convert("RGB"), (x, y + label))
sheet.save(out / "sheet.png")
print(f"{len(files)} screens -> {out}")
PY
