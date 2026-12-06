#!/usr/bin/env python3
"""
Generates a properly padded 512x512 Android Adaptive Icon source image
(62% logo centered on #F5F7F4 background) so Android launcher masks
never zoom or crop the MyServer logo.
"""
import sys
from pathlib import Path
from PIL import Image

src = Path(sys.argv[1])
dst = Path(sys.argv[2])

canvas_size = 512
logo_size = int(canvas_size * 0.62)  # ~19% safe-zone padding on each side

bg = Image.new("RGBA", (canvas_size, canvas_size), (245, 247, 244, 255))
logo = Image.open(src).convert("RGBA").resize((logo_size, logo_size), Image.Resampling.LANCZOS)
offset = ((canvas_size - logo_size) // 2, (canvas_size - logo_size) // 2)
bg.paste(logo, offset, logo)
dst.parent.mkdir(parents=True, exist_ok=True)
bg.save(dst, "PNG")
print(f"Generated adaptive icon {dst} ({canvas_size}x{canvas_size}, logo {logo_size}px centered)")
