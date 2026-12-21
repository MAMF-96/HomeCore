#!/usr/bin/env python3
"""Generates packaging/icons/{icon.png,icon.ico,icon.icns} from the Android launcher house glyph."""
import io, os, struct
from PIL import Image, ImageDraw

out = os.path.join(os.path.dirname(__file__), "..", "packaging", "icons")
S = 1024
img = Image.new("RGBA", (S, S), (0, 0, 0, 0))
d = ImageDraw.Draw(img)
d.rounded_rectangle((0, 0, S - 1, S - 1), radius=S // 5, fill=(11, 18, 32, 255))
# Glyph path "M20,40v-12h8v12h10v-16h6L24,6 4,24h6v16z" scaled into the tile.
pts = [(20,40),(20,28),(28,28),(28,40),(38,40),(38,24),(44,24),(24,6),(4,24),(10,24),(10,40)]
sc, ox, oy = 17.0, 512 - 24 * 17.0, 512 - 23 * 17.0
d.polygon([(x * sc + ox, y * sc + oy) for x, y in pts], fill=(79, 216, 235, 255))
os.makedirs(out, exist_ok=True)
img.resize((512, 512), Image.LANCZOS).save(os.path.join(out, "icon.png"))
img.save(os.path.join(out, "icon.ico"), sizes=[(s, s) for s in (16, 32, 48, 64, 128, 256)])

def png(sz):
    b = io.BytesIO(); img.resize((sz, sz), Image.LANCZOS).save(b, "PNG"); return b.getvalue()
chunks = b""
for t, sz in [(b"icp4",16),(b"icp5",32),(b"icp6",64),(b"ic07",128),(b"ic08",256),(b"ic09",512),(b"ic10",1024)]:
    p = png(sz); chunks += t + struct.pack(">I", len(p) + 8) + p
open(os.path.join(out, "icon.icns"), "wb").write(b"icns" + struct.pack(">I", len(chunks) + 8) + chunks)
