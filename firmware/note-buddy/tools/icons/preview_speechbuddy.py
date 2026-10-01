#!/usr/bin/env python3
"""Preview the 1-bit device mascot without running the full icon generator.

gen_icons.py needs resvg-py for the Lucide set; this only needs Pillow, so the
mascot can be checked on its own while it is being drawn.

    python3 firmware/note-buddy/tools/icons/preview_speechbuddy.py
"""
import pathlib
import sys

from PIL import Image

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import speechbuddy  # noqa: E402

SS = speechbuddy.SS


def threshold(img, w, h):
    return img.resize((w, h), Image.BOX).point(lambda v: 255 if v >= 128 else 0)


def main():
    for w, h in ((40, 44), (56, 60), (88, 94)):
        img = speechbuddy.speechbuddy(w, h)
        # The panel is white; ink is black, so invert for viewing.
        img = img.point(lambda v: 0 if v else 255).convert("L")
        scale = 6
        img = img.resize((img.width * scale, img.height * scale), Image.NEAREST)
        pad = 8
        canvas = Image.new("L", (img.width + pad * 2, img.height + pad * 2), 255)
        canvas.paste(img, (pad, pad))
        out = HERE.parent.parent / "build" / "brand" / f"speechbuddy_{w}x{h}.png"
        out.parent.mkdir(parents=True, exist_ok=True)
        canvas.save(out)
        print(f"  {w}x{h} -> {out}")


if __name__ == "__main__":
    main()
