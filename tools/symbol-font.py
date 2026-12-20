#!/usr/bin/env python3
"""Makes the terminal's symbol font: a subset of Adwaita Mono, which has cells of the same
width as Android's monospace font. Needs fonttools.

    tools/symbol-font.py AdwaitaMono-Regular.ttf app/src/main/res/font/terminal_symbols.ttf
"""
import sys
import unicodedata

from fontTools.pens.recordingPen import DecomposingRecordingPen
from fontTools.pens.transformPen import TransformPen
from fontTools.pens.ttGlyphPen import TTGlyphPen
from fontTools.subset import Options, Subsetter
from fontTools.ttLib import TTFont

# Keep in step with isSymbol() in termlib's TerminalTextPaint.kt.
RANGES = [(0x2190, 0x24FF), (0x25A0, 0x2BFF), (0xE0A0, 0xE0D4), (0x1FB00, 0x1FBFF)]
# Shapes that join up with those in neighbouring cells, so they must fill the cell exactly.
JOINING = [(0xE0B0, 0xE0D4), (0x1FB00, 0x1FBAF)]
# The extent of a full block in Adwaita Mono, and of a line in Android's Droid Sans Mono.
SOURCE = (-285, 965)
TARGET = (-244, 928)


def within(code, ranges):
    return any(first <= code <= last for first, last in ranges)


source, target = sys.argv[1:]
font = TTFont(source)
codes = {
    code for code in font.getBestCmap()
    # Symbols of two cells are emoji, which Android has in colour.
    if within(code, RANGES) and unicodedata.east_asian_width(chr(code)) not in "WF"
}

options = Options()
options.layout_features = []
options.hinting = False
options.name_IDs = ["*"]
options.notdef_outline = True
subsetter = Subsetter(options)
subsetter.populate(unicodes=codes)
subsetter.subset(font)

scale = (TARGET[1] - TARGET[0]) / (SOURCE[1] - SOURCE[0])
shift = TARGET[1] - SOURCE[1] * scale
glyphs, names = font.getGlyphSet(), font.getBestCmap()
stretched = {}
for name in {names[code] for code in codes if within(code, JOINING)}:
    outline = DecomposingRecordingPen(glyphs)
    glyphs[name].draw(outline)
    pen = TTGlyphPen(None)
    outline.replay(TransformPen(pen, (1, 0, 0, scale, 0, shift)))
    stretched[name] = pen.glyph()
for name, glyph in stretched.items():
    font["glyf"][name] = glyph
    glyph.recalcBounds(font["glyf"])
    font["hmtx"][name] = (font["hmtx"][name][0], getattr(glyph, "xMin", 0))

for record in list(font["name"].names):
    if record.nameID in (1, 4, 16, 21):
        record.string = "Shellock symbols"
    elif record.nameID in (3, 6):
        record.string = "shellock-symbols"
font.save(target)
print(len(codes), "symbols")
