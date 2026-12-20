#!/usr/bin/env python3
"""Makes the title font, a subset of JetBrains Mono ExtraBold, and the logo for the README.
Needs fonttools.

    tools/brand.py JetBrainsMono-ExtraBold.ttf app/src/main/res/font/title.ttf docs/logo.svg
"""
import sys

from fontTools.pens.svgPathPen import SVGPathPen
from fontTools.pens.transformPen import TransformPen
from fontTools.subset import Options, Subsetter
from fontTools.ttLib import TTFont

# Latin, Greek, Cyrillic and punctuation. Android has the rest.
RANGES = [(0x20, 0x52F), (0x1E00, 0x1FFF), (0x2010, 0x2044), (0x20AC, 0x20AC)]
MINT, NIGHT, NAVY, PAPER = "#5EF2B5", "#0A0F1C", "#111A2E", "#E6EDF7"

source, target, logo = sys.argv[1:]

font = TTFont(source)
glyphs, names = font.getGlyphSet(), font.getBestCmap()
size, left, baseline = 112, 240, 157
letters = []
x = left
for index, letter in enumerate("shellock"):
    pen = SVGPathPen(glyphs, ntos=lambda value: f"{value:.2f}".rstrip("0").rstrip("."))
    scale = size / font["head"].unitsPerEm
    glyph = glyphs[names[ord(letter)]]
    glyph.draw(TransformPen(pen, (scale, 0, 0, -scale, x, baseline)))
    letters.append(f'<path fill="{PAPER if index < 5 else MINT}" d="{pen.getCommands()}"/>')
    x += glyph.width * scale - 0.04 * size

edge = [(x, y) for y in range(18, 89, 14) for x in range(18, 89, 14) if x in (18, 88) or y == 18]
dots = "".join(f'<circle cx="{x}" cy="{y}" r="1.4"/>' for x, y in edge)
with open(logo, "w") as out:
    out.write(f"""<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 790 240" role="img" aria-label="Shellock">
<rect width="790" height="240" rx="32" fill="{NIGHT}"/>
<g transform="translate(40 40) scale({160 / 108:.4f})">
<rect width="108" height="108" rx="26" fill="{NAVY}"/>
<g fill="{MINT}" opacity="0.16">{dots}</g>
<g fill="{MINT}" opacity="0.55"><circle cx="32" cy="32" r="1.8"/><circle cx="74" cy="32" r="1.8"/></g>
<path d="M40 50V40a14 14 0 0 1 28 0V50" fill="none" stroke="{MINT}" stroke-width="7" stroke-linecap="round"/>
<rect x="28" y="48" width="52" height="40" rx="9" fill="{MINT}"/>
<path d="M39 61L47 68L39 75" fill="none" stroke="{NIGHT}" stroke-width="4.5" stroke-linecap="round" stroke-linejoin="round"/>
<rect x="52" y="71.5" width="16" height="4.5" rx="2.25" fill="{NIGHT}"/>
</g>
{"".join(letters)}
</svg>
""")

options = Options()
# Without ligatures: names are shown as they were typed.
options.layout_features = ["ccmp", "locl", "mark", "mkmk"]
options.hinting = False
subsetter = Subsetter(options)
subsetter.populate(unicodes=[code for code in names if any(first <= code <= last for first, last in RANGES)])
subsetter.subset(font)
font.save(target)
