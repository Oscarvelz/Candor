#!/usr/bin/env python3
"""Build the Candor launcher icon set from Oscar's chosen mockup (the eraser).

The reference art sits high in its square; the final drawing centers it:
we take the full width and the middle 80% of the height, then pad it back
to a square with the artwork's own black, so the eraser lands centered.
"""
import os
from PIL import Image

SRC = os.path.expanduser(
    "~/workspace/magic-eraser-work/icons/media-generation-candor-08-eraser-0-32cf8ec7-1cc0-44ea-81de-42a10e8a44ab.webp")
RES = os.path.expanduser("~/workspace/candor-work/app/src/main/res")

src = Image.open(SRC).convert("RGB")
w, h = src.size
corner = src.getpixel((4, 4))
print("corner color", corner)

crop = src.crop((0, int(h * 0.10), w, int(h * 0.90)))  # w x 0.8h
square = Image.new("RGB", (w, w), corner)
square.paste(crop, (0, int(w * 0.10)))

for folder, size in [("mipmap-mdpi", 48), ("mipmap-hdpi", 72),
                     ("mipmap-xhdpi", 96), ("mipmap-xxhdpi", 144),
                     ("mipmap-xxxhdpi", 192)]:
    d = os.path.join(RES, folder)
    os.makedirs(d, exist_ok=True)
    im = square.resize((size, size), Image.LANCZOS)
    im.save(os.path.join(d, "ic_launcher.png"))
    im.save(os.path.join(d, "ic_launcher_round.png"))

fg_dir = os.path.join(RES, "mipmap-xxxhdpi")
canvas = Image.new("RGBA", (432, 432), (0, 0, 0, 0))
art = square.resize((300, 300), Image.LANCZOS).convert("RGBA")
canvas.paste(art, (66, 66))
canvas.save(os.path.join(fg_dir, "ic_launcher_foreground.png"))
print("icon set written")
