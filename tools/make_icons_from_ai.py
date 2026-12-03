"""Turn the AI-generated icon (watermark removed) into Android launcher icons."""
import os
import glob
from PIL import Image

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES = os.path.join(ROOT, "app", "src", "main", "res")
SRC_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "icon_source")

srcs = glob.glob(os.path.join(SRC_DIR, "*.png"))
if not srcs:
    raise SystemExit("No source PNG found in " + SRC_DIR)
src = Image.open(srcs[-1]).convert("RGBA")
W, H = src.size

# Remove the bottom-right "AI生成 / WORKBUDDY" watermark by cloning nearby
# background rows. The background there is a smooth radial gradient, so a
# vertical clone from just above the watermark blends cleanly.
px = src.load()
start_x = int(W * 0.86)
start_y = int(H * 0.93)
for y in range(start_y, H):
    sy = start_y - 1 - ((y - start_y) % 8)
    for x in range(start_x, W):
        px[x, y] = px[x, sy]

# The whole image is the icon art. Use it directly.
def with_mask(size, circular):
    img = src.resize((size, size), Image.LANCZOS)
    mask = Image.new("L", (size, size), 0)
    md = __import__("PIL.ImageDraw", fromlist=["Draw"]).Draw(mask)
    if circular:
        md.ellipse((0, 0, size, size), fill=255)
    else:
        md.rounded_rectangle((0, 0, size, size), radius=int(size * 0.22), fill=255)
    img.putalpha(mask)
    return img

DENSITIES = [("mipmap-mdpi", 48), ("mipmap-hdpi", 72), ("mipmap-xhdpi", 96),
             ("mipmap-xxhdpi", 144), ("mipmap-xxxhdpi", 192)]

for folder, size in DENSITIES:
    out = os.path.join(RES, folder)
    os.makedirs(out, exist_ok=True)
    with_mask(size, False).save(os.path.join(out, "ic_launcher.png"))
    with_mask(size, True).save(os.path.join(out, "ic_launcher_round.png"))
    # adaptive foreground: full-bleed art; background color defined in values.
    src.resize((int(size * 2.25), int(size * 2.25)), Image.LANCZOS).save(
        os.path.join(out, "ic_launcher_foreground.png"))

# Adaptive foreground densities are 2.25x of legacy densities (108dp vs 48dp).
FG_DENSITIES = [("mipmap-mdpi", 108), ("mipmap-hdpi", 162), ("mipmap-xhdpi", 216),
                ("mipmap-xxhdpi", 324), ("mipmap-xxxhdpi", 432)]
for folder, size in FG_DENSITIES:
    out = os.path.join(RES, folder)
    os.makedirs(out, exist_ok=True)
    src.resize((size, size), Image.LANCZOS).save(os.path.join(out, "ic_launcher_foreground.png"))

print("AI-based icons generated in", RES)
