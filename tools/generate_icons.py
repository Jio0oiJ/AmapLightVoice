"""Generate launcher icons for AmapLightVoice.

Run: python tools/generate_icons.py
Outputs legacy PNG icons and adaptive-icon foreground PNGs into app/src/main/res.
"""
import os
from PIL import Image, ImageDraw, ImageFont

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES = os.path.join(ROOT, "app", "src", "main", "res")
FONT_BOLD = "C:/Windows/Fonts/arialbd.ttf"

BG_TOP = (33, 38, 66)
BG_BOTTOM = (17, 21, 40)
LIGHT_GLASS = (44, 50, 72)
LIGHT_EDGE = (86, 94, 124)
RED = (255, 72, 72)
AMBER = (104, 88, 48)
GREEN = (48, 92, 68)
WHITE = (245, 248, 255)


def rounded_rect(draw, box, radius, fill=None, outline=None, width=1):
    draw.rounded_rectangle(box, radius=radius, fill=fill, outline=outline, width=width)


def draw_gradient_bg(size, circular=False):
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    for y in range(size):
        t = y / max(1, size - 1)
        c = tuple(int(BG_TOP[i] * (1 - t) + BG_BOTTOM[i] * t) for i in range(3))
        d.line((0, y, size, y), fill=c + (255,))
    mask = Image.new("L", (size, size), 0)
    md = ImageDraw.Draw(mask)
    if circular:
        md.ellipse((0, 0, size, size), fill=255)
    else:
        r = int(size * 0.22)
        md.rounded_rectangle((0, 0, size, size), radius=r, fill=255)
    img.putalpha(mask)
    return img


def draw_content(img, scale=1.0):
    """Draw traffic light + countdown digit + voice waves centered on img."""
    d = ImageDraw.Draw(img, "RGBA")
    S = img.size[0]
    K = S / 512.0  # design space is 512x512

    def P(x, y):
        return ((256 + (x - 256) * scale) * K, (256 + (y - 256) * scale) * K)

    def U(v):
        return max(1, int(v * K * scale))

    # --- traffic light housing ---
    l, t = P(104, 72)
    r, b = P(238, 444)
    rounded_rect(d, (l, t, r, b), 40 * K * scale,
                 fill=LIGHT_GLASS + (255,), outline=LIGHT_EDGE + (255,), width=U(5))

    # top visor
    cl, ct = P(112, 58)
    cr, cb = P(230, 92)
    rounded_rect(d, (cl, ct, cr, cb), 14 * K * scale, fill=(30, 34, 52, 255))

    # --- lamps ---
    lamps = [((170, 148), RED, True), ((170, 258), AMBER, False), ((170, 368), GREEN, False)]
    for (lx, ly), color, on in lamps:
        px, py = P(lx, ly)
        radius = 33 * K * scale
        if on:
            for gr, ga in [(radius * 2.3, 20), (radius * 1.7, 44), (radius * 1.3, 80)]:
                d.ellipse((px - gr, py - gr, px + gr, py + gr), fill=color + (ga,))
            d.ellipse((px - radius, py - radius, px + radius, py + radius), fill=(255, 118, 118, 255))
            d.ellipse((px - radius + U(6), py - radius + U(6),
                       px + radius - U(6), py + radius - U(6)), fill=color + (255,))
            d.ellipse((px - radius + U(10), py - radius + U(10),
                       px + radius - U(10), py + radius - U(10)), fill=(255, 196, 196, 110))
        else:
            d.ellipse((px - radius, py - radius, px + radius, py + radius), fill=color + (110,))
            d.ellipse((px - radius, py - radius, px + radius, py + radius),
                      outline=(20, 24, 38, 220), width=U(4))

    # --- countdown digit ---
    size = int(200 * K * scale)
    try:
        font = ImageFont.truetype(FONT_BOLD, size)
    except OSError:
        font = ImageFont.load_default()
    tx, ty = P(380, 244)
    d.text((tx + 4 * K * scale, ty + 6 * K * scale), "5", font=font, anchor="mm", fill=(0, 0, 0, 100))
    d.text((tx, ty), "5", font=font, anchor="mm", fill=WHITE + (255,))

    # --- voice waves ---
    wx, wy = P(336, 400)
    for radius, width, alpha in [(26, 7, 220), (52, 6, 160), (78, 5, 100)]:
        rr = radius * K * scale
        d.arc((wx - rr, wy - rr, wx + rr, wy + rr), start=300, end=60,
              fill=WHITE + (alpha,), width=U(width))


def make_legacy(size, circular=False):
    img = draw_gradient_bg(size, circular=circular)
    draw_content(img, scale=1.0)
    return img


def make_foreground(size):
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    draw_content(img, scale=0.62)
    return img


DENSITIES = [("mipmap-mdpi", 48), ("mipmap-hdpi", 72), ("mipmap-xhdpi", 96),
             ("mipmap-xxhdpi", 144), ("mipmap-xxxhdpi", 192)]
FG_DENSITIES = [("mipmap-mdpi", 108), ("mipmap-hdpi", 162), ("mipmap-xhdpi", 216),
                ("mipmap-xxhdpi", 324), ("mipmap-xxxhdpi", 432)]


def main():
    for folder, size in DENSITIES:
        out = os.path.join(RES, folder)
        os.makedirs(out, exist_ok=True)
        make_legacy(size).save(os.path.join(out, "ic_launcher.png"))
        make_legacy(size, circular=True).save(os.path.join(out, "ic_launcher_round.png"))
    for folder, size in FG_DENSITIES:
        out = os.path.join(RES, folder)
        os.makedirs(out, exist_ok=True)
        make_foreground(size).save(os.path.join(out, "ic_launcher_foreground.png"))
    print("Icons generated in", RES)


if __name__ == "__main__":
    main()
