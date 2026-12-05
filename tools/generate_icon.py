#!/usr/bin/env python3
"""Generate ikon launcher Muse Hub dari referensi user.

Sumber: ~/workspace/circle-muse-rebuild/ui-mockups/referensi-icon-neon-m.jpg
(logo "M" neon gradien ungu-pink-cyan motif jaringan di atas hitam,
2048x2048, referensi dari user 5 Des 2026).

Output:
- mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher.png (legacy, full-bleed)
- mipmap-*/ic_launcher_foreground.png (logo M di atas transparan,
  diskalakan ke safe zone adaptive icon ~66% dari 108dp)
- mipmap-*/ic_launcher_background.png (hitam solid)
- mipmap-anydpi-v26/ic_launcher.xml + ic_launcher_round.xml
"""
from PIL import Image
import os

SRC = "/home/hatch/workspace/circle-muse-rebuild/ui-mockups/referensi-icon-neon-m.jpg"
RES = "/home/hatch/workspace/muse-hub/app/src/main/res"

# Crop logo "M" beserta glow-nya dari referensi (diukur dari gambar 2048x2048:
# M membentang kira-kira x 18%-82%, y 27%-72%; crop dilebarkan sedikit
# supaya glow neon tidak terpotong).
CROP = (int(2048 * 0.13), int(2048 * 0.21), int(2048 * 0.87), int(2048 * 0.78))

DENSITIES = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}

img = Image.open(SRC).convert("RGB")
assert img.size == (2048, 2048), img.size

# --- Legacy launcher: full-bleed gambar referensi ---
for name, px in DENSITIES.items():
    d = os.path.join(RES, f"mipmap-{name}")
    os.makedirs(d, exist_ok=True)
    img.resize((px, px), Image.LANCZOS).save(os.path.join(d, "ic_launcher.png"))

# --- Adaptive icon ---
logo = img.crop(CROP)  # ~1515 x 1167
# Foreground: logo di tengah kanvas transparan, lebar maks 66% dari 108dp
# (safe zone adaptive icon) -> pada xxxhdpi (432px): logo <= 285px.
for name, px in DENSITIES.items():
    fg_px = int(px * 108 / 48)  # foreground 108dp -> mdpi 108px, xxxhdpi 432px
    scale = min((fg_px * 0.66) / logo.width, (fg_px * 0.66) / logo.height)
    lw, lh = int(logo.width * scale), int(logo.height * scale)
    fg = Image.new("RGBA", (fg_px, fg_px), (0, 0, 0, 0))
    fg.paste(logo.resize((lw, lh), Image.LANCZOS), ((fg_px - lw) // 2, (fg_px - lh) // 2))
    d = os.path.join(RES, f"mipmap-{name}")
    fg.save(os.path.join(d, "ic_launcher_foreground.png"))
    bg = Image.new("RGB", (fg_px, fg_px), (0, 0, 0))
    bg.save(os.path.join(d, "ic_launcher_background.png"))

# Round icon = legacy (sudah persegi penuh; launcher membulatkan sendiri).
for name, px in DENSITIES.items():
    d = os.path.join(RES, f"mipmap-{name}")
    img.resize((px, px), Image.LANCZOS).save(os.path.join(d, "ic_launcher_round.png"))

anydpi = os.path.join(RES, "mipmap-anydpi-v26")
os.makedirs(anydpi, exist_ok=True)
adaptive = """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@mipmap/ic_launcher_background" />
    <foreground android:drawable="@mipmap/ic_launcher_foreground" />
</adaptive-icon>
"""
open(os.path.join(anydpi, "ic_launcher.xml"), "w").write(adaptive)
open(os.path.join(anydpi, "ic_launcher_round.xml"), "w").write(adaptive)
print("OK - ikon dibuat di", RES)
for name in DENSITIES:
    print(name, sorted(os.listdir(os.path.join(RES, f"mipmap-{name}"))))
print("anydpi-v26:", sorted(os.listdir(anydpi)))
