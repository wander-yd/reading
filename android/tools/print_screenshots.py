"""Print a small JPEG of every screenshot in DIR as base64, between markers.

usage: print_screenshots.py DIR
"""
import base64
import io
import sys
from pathlib import Path

from PIL import Image

for path in sorted(Path(sys.argv[1]).glob("*.png")):
    image = Image.open(path).convert("RGB")
    image.thumbnail((540, 1200))
    buffer = io.BytesIO()
    image.save(buffer, "JPEG", quality=70)
    print(f"IMAGE-BEGIN {path.stem}")
    print(base64.b64encode(buffer.getvalue()).decode())
    print("IMAGE-END")
