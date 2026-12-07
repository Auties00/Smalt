#!/usr/bin/env python3
"""Writes the fonts of the fallback shaping tests of smalt-core: fonts that lack the layout tables a script needs,
so that a shaper falls back as HarfBuzz does (font-references.py writes HarfBuzz's shapings of them).

  smalt-fallback.ttf       DejaVu Sans 2.37 (hosted as dejavu-DejaVuSans.ttf) subset to Latin, combining marks,
                           Hebrew, Arabic and their presentation forms, without GSUB, GPOS, GDEF and kern, and
                           without the spaces U+2000 to U+200A, U+202F and U+205F; with a cmap format 14
                           subtable (A+VS1 a default sequence, B+VS2 mapped to the glyph of U+00DF, a+VS17 mapped
                           to the glyph of U+0251). Renamed "Smalt Fallback", as the Bitstream Vera licence
                           requires of a modified font.
  smalt-fallback-cff.otf   Source Sans 3 (hosted as adobe-SourceSans3-Regular.otf) subset to Latin and the
                           combining marks, without GSUB, GPOS and GDEF (PostScript outlines for the ink extents
                           of fallback mark positioning). Renamed "Smalt Fallback Cff", as the SIL Open Font
                           Licence requires of a modified font with a reserved name.
  smalt-fallback-thai.ttf  Noto Sans Thai (hosted as noto-NotoSansThai-Regular.ttf) without GSUB, GPOS and GDEF,
                           with the private-use glyphs of the Windows Thai fonts (U+F700 to U+F71A) added as
                           copies of the marks and consonants they stand for, shifted left (SL), down (SD), both
                           (SDL) or up (RD), the NIKHAHIT shifted left only at its Mac form U+F899. Renamed
                           "Smalt Fallback Thai".
  smalt-jamo.ttf           drawn from scratch: Hangul jamo (U+1100 to U+1112, U+1161 to U+1175, U+11A8 to U+11C2
                           and a few non-combining ones), some precomposed syllables, the tone marks U+302E
                           (with an advance) and U+302F (without), a dotted circle, Latin A and B; GSUB features
                           ljmo, vjmo and tjmo (each jamo to an alternate) and calt (a jamo context the shaper
                           must keep away from jamo, and A before B).
  smalt-win1256.ttf        drawn from scratch: 256 glyphs, each byte of the Windows-1256 code page mapped to the
                           glyph of its value, no presentation forms and no GSUB (HarfBuzz's Windows-1256
                           Arabic fallback).

The output is deterministic. Requires fontTools (MIT License), version 4.69.1.

Usage: make-fallback-fonts.py <directory of the hosted fonts> <output directory>
"""
import os
import sys

from fontTools import subset
from fontTools.feaLib.builder import addOpenTypeFeaturesFromString
from fontTools.fontBuilder import FontBuilder
from fontTools.pens.transformPen import TransformPen
from fontTools.pens.ttGlyphPen import TTGlyphPen
from fontTools.ttLib import TTFont
from fontTools.ttLib.tables._c_m_a_p import CmapSubtable

FIXED_TIME = 3786825600  # 2024-01-01, so that head dates do not change the output


def rename(font, family):
    names = font['name']
    for record in list(names.names):
        if record.nameID in (1, 3, 4, 6, 16, 17, 21, 22):
            names.removeNames(nameID=record.nameID)
    for platform, encoding, language in ((3, 1, 0x409), (1, 0, 0)):
        names.setName(family, 1, platform, encoding, language)
        names.setName('Regular', 2, platform, encoding, language)
        names.setName(family + ' Regular', 3, platform, encoding, language)
        names.setName(family, 4, platform, encoding, language)
        names.setName(family.replace(' ', ''), 6, platform, encoding, language)


def finish(font, path):
    font['head'].created = FIXED_TIME
    font['head'].modified = FIXED_TIME
    font.recalcTimestamp = False
    font.save(path)


def derived(source, unicodes, family, drop):
    options = subset.Options()
    options.layout_features = ['*']
    options.name_IDs = ['*']
    options.name_languages = ['*']
    options.hinting = False
    options.notdef_outline = True
    options.drop_tables += ['MATH', 'FFTM', 'DSIG', 'BASE']
    font = TTFont(source)
    subsetter = subset.Subsetter(options)
    subsetter.populate(unicodes=unicodes)
    subsetter.subset(font)
    for tag in drop:
        if tag in font:
            del font[tag]
    rename(font, family)
    return font


def fallback(directory, output):
    unicodes = list(range(0x20, 0x7F)) + list(range(0xA0, 0x250)) + list(range(0x250, 0x2B0)) + \
        list(range(0x300, 0x370)) + list(range(0x591, 0x5F5)) + list(range(0x600, 0x700)) + \
        list(range(0xFB1D, 0xFB50)) + list(range(0xFB50, 0xFE00)) + list(range(0xFE70, 0xFEFF)) + \
        [0x2010, 0x2011, 0x2044, 0x25CC]
    font = derived(os.path.join(directory, 'dejavu-DejaVuSans.ttf'), unicodes, 'Smalt Fallback',
                   ['GSUB', 'GPOS', 'GDEF', 'kern'])
    for table in font['cmap'].tables:
        for code in list(range(0x2000, 0x200B)) + [0x202F, 0x205F]:
            table.cmap.pop(code, None)
    best = font.getBestCmap()
    variations = CmapSubtable.newSubtable(14)
    variations.platformID = 0
    variations.platEncID = 5
    variations.language = 0
    variations.cmap = {}
    variations.uvsDict = {0xFE00: [(0x41, None)], 0xFE01: [(0x42, best[0xDF])], 0xE0100: [(0x61, best[0x251])]}
    font['cmap'].tables.append(variations)
    finish(font, os.path.join(output, 'smalt-fallback.ttf'))

    unicodes = list(range(0x20, 0x7F)) + list(range(0xA0, 0x180)) + list(range(0x300, 0x370))
    font = derived(os.path.join(directory, 'adobe-SourceSans3-Regular.otf'), unicodes, 'Smalt Fallback Cff',
                   ['GSUB', 'GPOS', 'GDEF'])
    finish(font, os.path.join(output, 'smalt-fallback-cff.otf'))


# the Windows private-use forms of HarfBuzz's Thai fallback: (character, form, x shift, y shift)
THAI_FORMS = [(0x0E48, 0xF70A, 0, -200), (0x0E49, 0xF70B, 0, -200), (0x0E4A, 0xF70C, 0, -200),
              (0x0E4B, 0xF70D, 0, -200), (0x0E4C, 0xF70E, 0, -200), (0x0E38, 0xF718, 0, -150),
              (0x0E39, 0xF719, 0, -150), (0x0E3A, 0xF71A, 0, -150),
              (0x0E48, 0xF705, -150, -200), (0x0E49, 0xF706, -150, -200), (0x0E4A, 0xF707, -150, -200),
              (0x0E4B, 0xF708, -150, -200), (0x0E4C, 0xF709, -150, -200),
              (0x0E48, 0xF713, -150, 0), (0x0E49, 0xF714, -150, 0), (0x0E4A, 0xF715, -150, 0),
              (0x0E4B, 0xF716, -150, 0), (0x0E4C, 0xF717, -150, 0), (0x0E31, 0xF710, -150, 0),
              (0x0E34, 0xF701, -150, 0), (0x0E35, 0xF702, -150, 0), (0x0E36, 0xF703, -150, 0),
              (0x0E37, 0xF704, -150, 0), (0x0E47, 0xF712, -150, 0), (0x0E4D, 0xF899, -150, 0),
              (0x0E0D, 0xF70F, 0, 60), (0x0E10, 0xF700, 0, 60)]


def thai(directory, output):
    font = TTFont(os.path.join(directory, 'noto-NotoSansThai-Regular.ttf'))
    for tag in ('GSUB', 'GPOS', 'GDEF'):
        del font[tag]
    best = font.getBestCmap()
    glyph_set = font.getGlyphSet()
    order = list(font.getGlyphOrder())
    glyf = font['glyf']
    hmtx = font['hmtx']
    added = {}
    for char, form, dx, dy in THAI_FORMS:
        source = best[char]
        name = 'pua%04X' % form
        pen = TTGlyphPen(None)
        glyph_set[source].draw(TransformPen(pen, (1, 0, 0, 1, dx, dy)))
        glyph = pen.glyph()
        order.append(name)
        glyf.glyphs[name] = glyph
        glyph.recalcBounds(glyf)
        hmtx.metrics[name] = (hmtx[source][0], getattr(glyph, 'xMin', 0))
        added[form] = name
    font.setGlyphOrder(order)
    glyf.glyphOrder = order
    for table in font['cmap'].tables:
        if table.isUnicode():
            table.cmap.update(added)
    if 'post' in font:
        font['post'].formatType = 3.0
    rename(font, 'Smalt Fallback Thai')
    finish(font, os.path.join(output, 'smalt-fallback-thai.ttf'))


def rectangle(pen, x0, y0, x1, y1):
    pen.moveTo((x0, y0))
    pen.lineTo((x0, y1))
    pen.lineTo((x1, y1))
    pen.lineTo((x1, y0))
    pen.closePath()


def build(family, glyphs, cmap, features=None):
    """glyphs: list of (name, advance, (x0, y0, x1, y1) or None)."""
    builder = FontBuilder(1000, isTTF=True)
    builder.setupGlyphOrder([name for name, _, _ in glyphs])
    builder.setupCharacterMap(cmap)
    drawn = {}
    metrics = {}
    for name, advance, box in glyphs:
        pen = TTGlyphPen(None)
        if box:
            rectangle(pen, *box)
        drawn[name] = pen.glyph()
        metrics[name] = (advance, box[0] if box else 0)
    builder.setupGlyf(drawn)
    builder.setupHorizontalMetrics(metrics)
    builder.setupHorizontalHeader(ascent=800, descent=-200)
    builder.setupNameTable({'familyName': family, 'styleName': 'Regular'})
    builder.setupOS2(sTypoAscender=800, sTypoDescender=-200, usWinAscent=800, usWinDescent=200)
    builder.setupPost()
    builder.setupHead(unitsPerEm=1000, created=FIXED_TIME, modified=FIXED_TIME)
    if features:
        addOpenTypeFeaturesFromString(builder.font, features)
    return builder.font


def jamo(output):
    leading = list(range(0x1100, 0x1113)) + [0x1113, 0xA960]
    vowels = list(range(0x1161, 0x1176)) + [0x1176, 0xD7B0]
    trailing = list(range(0x11A8, 0x11C3)) + [0x11C3, 0xD7CB]
    syllables = [0xAC00, 0xAC01, 0xAC04, 0xD55C, 0xAE00, 0xB2E4, 0xAC1C]
    glyphs = [('.notdef', 500, (50, 0, 450, 700)), ('space', 300, None), ('A', 600, (50, 0, 550, 700)),
              ('B', 620, (60, 0, 560, 700)), ('A.calt', 640, (40, 0, 600, 650)), ('uni25CC', 700, (100, 0, 600, 500)),
              ('uni302E', 300, (50, 300, 250, 500)), ('uni302F', 0, (-250, 300, -50, 500))]
    cmap = {0x20: 'space', 0x41: 'A', 0x42: 'B', 0x25CC: 'uni25CC', 0x302E: 'uni302E', 0x302F: 'uni302F'}
    for index, code in enumerate(leading + vowels + trailing):
        name = 'uni%04X' % code
        width = 400 + (code * 37) % 300
        glyphs.append((name, width, (40, 0, width - 40, 600 + index % 7 * 20)))
        glyphs.append((name + '.jmo', width - 100, (40, 100, width - 140, 700)))
        cmap[code] = name
    for code in syllables:
        name = 'uni%04X' % code
        glyphs.append((name, 950, (50, -50, 900, 780)))
        cmap[code] = name
    lines = ['languagesystem DFLT dflt;', 'languagesystem hang dflt;', 'languagesystem latn dflt;']
    for tag, codes in (('ljmo', leading), ('vjmo', vowels), ('tjmo', trailing)):
        lines.append('feature %s {' % tag)
        for code in codes:
            lines.append('  sub uni%04X by uni%04X.jmo;' % (code, code))
        lines.append('} %s;' % tag)
    lines.append('feature calt {')
    lines.append("  sub A' B by A.calt;")
    lines.append("  sub uni1100 uni1161' by uni1161.jmo;")
    lines.append("  sub uni1100.jmo uni1161.jmo' by uni1161;")
    lines.append('} calt;')
    font = build('Smalt Jamo', glyphs, cmap, '\n'.join(lines) + '\n')
    finish(font, os.path.join(output, 'smalt-jamo.ttf'))


def win1256(output):
    glyphs = [('.notdef', 500, (50, 0, 450, 700))]
    cmap = {}
    for value in range(1, 256):
        name = 'g%03d' % value
        try:
            char = bytes([value]).decode('cp1256')
        except UnicodeDecodeError:
            char = None
        if value == 0x20:
            glyphs.append((name, 300, None))
        else:
            width = 300 + (value * 41) % 400
            glyphs.append((name, width, (30, (value % 5) * 40, width - 30, 500 + (value % 7) * 30)))
        if char is not None and value >= 0x20:
            cmap[ord(char)] = name
    font = build('Smalt Win1256', glyphs, cmap)
    finish(font, os.path.join(output, 'smalt-win1256.ttf'))


def main():
    directory, output = sys.argv[1], sys.argv[2]
    fallback(directory, output)
    thai(directory, output)
    jamo(output)
    win1256(output)


if __name__ == '__main__':
    main()
