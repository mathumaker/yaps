# Renders the phone's launcher icon (app/src/main/res/drawable/ic_launcher_foreground.xml) as yaps.ico.
# Rounded-square tile, 4x supersampled, sizes 16..256.
import sys
from PIL import Image, ImageDraw
S = 1024; k = S / 108.0
img = Image.new("RGBA", (S, S), (0, 0, 0, 0))
d = ImageDraw.Draw(img)
d.rounded_rectangle([0, 0, S - 1, S - 1], radius=int(S * 0.2), fill="#111315")
def p(pts): return [(x * k, y * k) for x, y in pts]
w = lambda v: int(round(v * k))
d.line(p([(34,84),(34,24),(64,24),(74,34),(74,84),(34,84),(34,24)]), fill="#F8FAFC", width=w(3.5), joint="curve")
d.line(p([(62,24),(62,36),(74,36)]), fill="#F8FAFC", width=w(3), joint="curve")
d.ellipse([w(44), w(48), w(64), w(68)], outline="#8FA8FF", width=w(3.5))
d.ellipse([w(50.5), w(54.5), w(57.5), w(61.5)], fill="#8FA8FF")
# crop the 108dp adaptive canvas to its central 76dp so the glyph fills the tile like a launcher does
c = int(16 * k); tile = Image.new("RGBA", (S, S), (0, 0, 0, 0))
inner = img.crop((c, c, S - c, S - c)).resize((S, S), Image.LANCZOS)
mask = Image.new("L", (S, S), 0); ImageDraw.Draw(mask).rounded_rectangle([0, 0, S - 1, S - 1], radius=int(S * 0.2), fill=255)
tile.paste(inner, (0, 0), mask)
tile.resize((256, 256), Image.LANCZOS).save(sys.argv[1], sizes=[(16,16),(24,24),(32,32),(48,48),(64,64),(128,128),(256,256)])
tile.resize((512, 512), Image.LANCZOS).save(sys.argv[1].replace(".ico", ".png"))
