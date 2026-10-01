"""Generate the on-device 1-bit icon bitmaps and the sleep-screen logo.

Usage: uv run --with resvg-py --with pillow python tools/icons/gen_icons.py

Icons come from Lucide (ISC, tools/icons/lucide/LICENSE), which is drawn on a 24-unit grid with 2-unit strokes.
Each icon is rendered at 8x its panel size, box-filtered down and thresholded at 50 %, so strokes land on whole
pixels instead of the jagged outlines the old hand-coded circles and lines produced. The stroke width is set per
size so every icon in a family has the same line weight on the panel.

Writes note_buddy/src/app/icon_bitmaps.h and note_buddy/logo_bitmap.h, plus build/icons-preview.png.
"""

import io
import pathlib
import re

import resvg_py
from PIL import Image, ImageDraw, ImageFont

import speechbuddy

HERE = pathlib.Path(__file__).resolve().parent
REPO = HERE.parent.parent
LUCIDE = HERE / "lucide"
FONT = HERE / "fonts" / "Nunito-Variable.ttf"
SS = 8  # supersampling factor

# (C name, Lucide icon, panel size in px, stroke in panel px)
ICONS = [
    # Menu tiles: 24 px, 2 px strokes.
    ("NOTES_24", "notebook-text", 24, 2),
    ("TAG_24", "tag", 24, 2),
    ("SYNC_24", "refresh-cw", 24, 2),
    ("SETTINGS_24", "settings", 24, 2),
    # USB mode mounts the SD card as a drive; Lucide's diagonal "usb" trident is noise at 24 px.
    ("DRIVE_24", "hard-drive", 24, 2),
    ("CAT_24", "cat", 24, 2),
    # Status screens: 48 px, 3 px strokes.
    ("CHECK_48", "circle-check", 48, 3),
    ("ERROR_48", "circle-x", 48, 3),
    ("WIFI_48", "wifi", 48, 3),
    ("SYNC_48", "refresh-cw", 48, 3),
    ("VAULT_48", "cloud-upload", 48, 3),
    ("DOWNLOAD_48", "download", 48, 3),
    ("DRIVE_48", "hard-drive", 48, 3),
    ("NOTES_48", "notebook-text", 48, 3),
    ("WAITING_48", "audio-lines", 48, 3),
    ("CAT_48", "cat", 48, 3),
    # Recording and low battery: 64 px, 4 px strokes.
    ("MIC_64", "mic", 64, 4),
    ("BATTERY_LOW_64", "battery-low", 64, 4),
]


def render_svg(name: str, size: int, stroke_px: float) -> Image.Image:
    svg = (LUCIDE / f"{name}.svg").read_text()
    svg = re.sub(r"<!--.*?-->", "", svg, flags=re.S)
    svg = re.sub(r'stroke-width="[^"]+"', f'stroke-width="{stroke_px * 24 / size:.4f}"', svg)
    svg = svg.replace("currentColor", "#000")
    png = bytes(resvg_py.svg_to_bytes(svg_string=svg, width=size * SS, height=size * SS))
    rgba = Image.open(io.BytesIO(png)).convert("RGBA")
    ink = rgba.getchannel("A")
    return threshold(ink, size, size)


def threshold(ink_ss: Image.Image, w: int, h: int) -> Image.Image:
    """ink_ss: L image at SS scale, 255 = ink. Returns a 1-bit image at panel size, 1 = ink."""
    small = ink_ss.resize((w, h), Image.BOX)
    return small.point(lambda v: 255 if v >= 128 else 0).convert("1")


def pack(img: Image.Image) -> list[int]:
    w, h = img.size
    px = img.load()
    out = []
    for y in range(h):
        for bx in range(0, w, 8):
            b = 0
            for i in range(8):
                x = bx + i
                if x < w and px[x, y]:
                    b |= 0x80 >> i
            out.append(b)
    return out


def c_array(name: str, data: list[int]) -> str:
    rows = [", ".join(f"0x{b:02X}" for b in data[i : i + 16]) for i in range(0, len(data), 16)]
    return f"static const uint8_t {name}[] PROGMEM = {{\n  " + ",\n  ".join(rows) + "\n};\n"


def font(size: int, weight: str = "ExtraBold") -> ImageFont.FreeTypeFont:
    f = ImageFont.truetype(str(FONT), size * SS)
    f.set_variation_by_name(weight)
    return f


def buddy_face(d: ImageDraw.ImageDraw, cx: int, top: int, w: int, h: int, stroke: int, smile: int) -> None:
    """The mascot: a note card with a folded corner and a friendly face, drawn at SS scale.
    Proportions are set for w=88 and scale with w."""
    s = SS
    k = w / 88
    x0, y0, x1, y1 = (cx - w // 2) * s, top * s, (cx + w // 2) * s, (top + h) * s
    fold = round(18 * k * s)
    r = round(12 * k * s)
    sw = stroke * s
    # Card outline with the top-right corner cut for the fold.
    d.rounded_rectangle([x0, y0, x1, y1], radius=r, fill=255)
    d.polygon([(x1 - fold, y0 - s), (x1 + s, y0 - s), (x1 + s, y0 + fold)], fill=0)
    inner = [x0 + sw, y0 + sw, x1 - sw, y1 - sw]
    d.rounded_rectangle(inner, radius=r - sw, fill=0)
    # Restore the cut edge as a diagonal stroke and draw the folded flap.
    d.line([(x1 - fold, y0 + sw // 2), (x1 - sw // 2, y0 + fold)], fill=255, width=sw)
    d.polygon([(x1 - fold, y0), (x1 - fold, y0 + fold), (x1, y0 + fold)], fill=255)
    # Face.
    ey = y0 + round(h * 0.45 * s)
    ex = round(w * 0.2 * s)
    er = round(5 * k * s)
    for sx in (-1, 1):
        d.ellipse([cx * s + sx * ex - er, ey - er, cx * s + sx * ex + er, ey + er], fill=255)
    mw = round(w * 0.36 * s)
    my = ey + round(7 * k * s)
    d.arc([cx * s - mw // 2, my - mw // 3, cx * s + mw // 2, my + mw // 2], 20, 160, fill=255, width=smile * s)


def buddy(w: int, h: int, stroke: int, smile: int) -> Image.Image:
    img = Image.new("L", ((w + 2) * SS, (h + 2) * SS), 0)
    buddy_face(ImageDraw.Draw(img), (w + 2) // 2, 1, w, h, stroke, smile)
    return threshold(img, w + 2, h + 2)


def logo() -> Image.Image:
    W = H = 200
    img = Image.new("L", (W * SS, H * SS), 0)
    d = ImageDraw.Draw(img)
    buddy_face(d, 100, 22, 88, 96, 6, 4)
    f = font(30)
    text = "Note Buddy"
    bbox = d.textbbox((0, 0), text, font=f)
    tw = bbox[2] - bbox[0]
    d.text(((W * SS - tw) // 2 - bbox[0], 140 * SS - bbox[1]), text, font=f, fill=255)
    return threshold(img, W, H)


def main() -> None:
    parts = [
        "#pragma once\n",
        "// Generated by tools/icons/gen_icons.py from Lucide icons (ISC). Do not edit by hand.\n",
        "// 1bpp, row-major, MSB first, 1 = ink. Draw with drawIcon() in ui.cpp.\n",
        "#include <Arduino.h>\n#include <pgmspace.h>\n\n",
        "struct IconBitmap { uint8_t w, h; const uint8_t* bits; };\n\n",
    ]
    previews = []
    for cname, lucide, size, stroke in ICONS:
        img = render_svg(lucide, size, stroke)
        previews.append((cname, img))
        arr = f"ICON_{cname}_BITS"
        parts.append(c_array(arr, pack(img)))
        parts.append(f"static const IconBitmap ICON_{cname} = {{ {size}, {size}, {arr} }};\n\n")
    # The idle-screen mascot: the brand mark reduced to a silhouette, because the
    # panel has no colour (see speechbuddy.py for why it lives in its own file).
    img = speechbuddy.speechbuddy(38, 42)
    previews.append(("BUDDY", img))
    parts.append(c_array("ICON_BUDDY_BITS", pack(img)))
    parts.append(f"static const IconBitmap ICON_BUDDY = {{ {img.size[0]}, {img.size[1]}, ICON_BUDDY_BITS }};\n\n")
    (REPO / "note_buddy/src/app/icon_bitmaps.h").write_text("".join(parts))

    lg = logo()
    (REPO / "note_buddy/logo_bitmap.h").write_text(
        "#pragma once\n#include <Arduino.h>\n\n"
        "// Generated by tools/icons/gen_icons.py. Do not edit by hand.\n"
        "// 1bpp bitmap, row-major, MSB-first, 1 = ink (drawn in black).\n"
        '// Sleep screen: the Note Buddy mascot and wordmark (Nunito ExtraBold, OFL).\n'
        "// width: 200, height: 200, length: 5000\n"
        "#define LOGO_WIDTH  200\n#define LOGO_HEIGHT 200\n\n"
        + c_array("logo_bitmap", pack(lg)).replace("static const", "const")
    )

    # Preview: every icon at 4x on white, plus the logo.
    z = 4
    cells = [(n, im) for n, im in previews]
    width = sum(im.size[0] * z + 16 for _, im in cells) + 16
    sheet = Image.new("L", (max(width, 200 * 2 + 32), 64 * z + 32 + 200 * 2 + 16), 200)
    x = 16
    for _, im in cells:
        inv = im.convert("L").point(lambda v: 0 if v else 255).resize((im.size[0] * z, im.size[1] * z), Image.NEAREST)
        sheet.paste(inv, (x, 16))
        x += im.size[0] * z + 16
    sheet.paste(lg.convert("L").point(lambda v: 0 if v else 255).resize((400, 400), Image.NEAREST), (16, 64 * z + 32))
    (REPO / "build").mkdir(exist_ok=True)
    sheet.save(REPO / "build/icons-preview.png")
    print(f"{len(ICONS)} icons + logo written")


if __name__ == "__main__":
    main()
