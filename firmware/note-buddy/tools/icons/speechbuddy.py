"""The Note Buddy mascot on a 1-bit e-paper panel.

The supplied brand mark is a rounded speech-bubble with two nubs and a face. The
panel has no colour at all (DRIVER_COLOR_WHITE/BLACK only), so the bubble is
drawn solid with the face knocked out: the character reads as a shape rather than
as a colour scheme, and stays legible at 40 px.

Proportions are set for w=88 and scale with w, matching the other icons in
gen_icons.py.
"""
from PIL import Image, ImageDraw


def threshold(img, w, h):
    """Box-downsample the supersampled ink and cut it at 50 %, so strokes land
    on whole pixels instead of the jagged outline raw scaling leaves."""
    return img.resize((w, h), Image.BOX).point(lambda v: 255 if v >= 128 else 0)

SS = 8   # supersampling factor, matching gen_icons.py

def speechbuddy_face(d: ImageDraw.ImageDraw, cx: int, top: int, w: int, h: int) -> None:
    """Draw the mascot at SS scale. `d` paints white (ink) on a black field."""
    s = SS
    k = w / 88
    px = lambda v: round(v * s)          # noqa: E731  - short local scale helper
    f  = lambda v: round(v * k * s)      # noqa: E731  - scales with the icon size

    x0, y0 = (cx - w // 2) * s, top * s
    x1 = (cx + w // 2) * s

    # The bubble is wide and sits low; the nubs are short stubs on top rather
    # than antennae, and they must overlap the body or they read as floating.
    body_top = y0 + f(16)
    body_bot = y0 + h * s - f(2)
    radius = f(40)

    nub_w = f(16)
    for nx, ntop in ((cx * s - f(30), y0 + f(1)),
                     (cx * s,          y0 + f(0)),
                     (cx * s + f(30),  y0 + f(1))):
        d.rounded_rectangle([nx - nub_w // 2, ntop, nx + nub_w // 2, body_top + f(10)],
                            radius=nub_w // 2, fill=255)

    # Body, then a tail sweeping down-left. Drawn after the nubs so the
    # junction is solid.
    d.rounded_rectangle([x0, body_top, x1, body_bot], radius=radius, fill=255)
    d.polygon([(x0 + f(2),  body_bot - f(30)),
               (x0 - f(2),  body_bot + f(16)),
               (x0 + f(34), body_bot - f(2))], fill=255)

    # Face, knocked out of the solid bubble.
    eye_r = f(7)
    eye_y = body_top + (body_bot - body_top) * 0.40
    for sx in (-1, 1):
        ex = cx * s + sx * f(20)
        d.ellipse([ex - eye_r, eye_y - eye_r * 1.2, ex + eye_r, eye_y + eye_r * 1.2], fill=0)

    # A wide shallow arc reads as a smile; a narrow one reads as an open mouth.
    mw = f(40)
    my = eye_y + f(18)
    d.arc([cx * s - mw // 2, my - mw // 2, cx * s + mw // 2, my + mw // 2],
          25, 155, fill=0, width=f(6))


def speechbuddy(w: int, h: int) -> Image.Image:
    img = Image.new("L", ((w + 2) * SS, (h + 2) * SS), 0)
    speechbuddy_face(ImageDraw.Draw(img), (w + 2) // 2, 1, w, h)
    return threshold(img, w + 2, h + 2)
