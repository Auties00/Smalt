#!/usr/bin/env python3
"""Writes the HarfBuzz shapings of generated syllables that core's ShapingCasesTest compares Smalt's shaper with.

Each case is a run of characters drawn from one script's block (or from a list of letters and the combining marks
that attach to them, ligate with them or reorder, or syllables built from the consonants, viramas, joiners, matras
and signs of the script, with and without a reph), among those the font maps, with the joiners, the dotted circle
and the spaces a syllable can meet, shaped with HarfBuzz through uharfbuzz (Apache-2.0 binding of the
MIT-licensed HarfBuzz, 0.57.0) at the font's units per em, as font-references.py shapes its rows:

    <font>  <patch>  <direction>  <script>  <text as hexadecimal code points>  <glyphs>

where patch is "-" or "<old>><new>", optionally followed by ":<table>": the font is shaped after the script tag
<old> of its GSUB and GPOS script lists (or of the one table named) is renamed <new>, so that, for example, a font
with both the new (dev2) and the old (deva) Indic script tags, or one whose GSUB tag becomes the old one, is shaped
by the old specification, one with only the new tag falls back to its default script, one whose new tag becomes
dev3 goes to the Universal Shaping Engine, and a Myanmar font tagged mymr to the default shaper. The new name keeps
the script records sorted by tag, as HarfBuzz's binary search needs. The glyphs are written as
font-references.py writes them. The runs are drawn by a seeded generator, so the output is deterministic.

The script also writes smalt-lookups.ttf next to the output: a font whose GSUB and GPOS hold the lookups the hosted
fonts lack (see LOOKUP_FEATURES), whose runs are shaped like the others.

Usage: shaping-cases.py <directory of the hosted fonts> <output.tsv>
"""
import os
import random
import struct
import sys

import uharfbuzz as hb
from fontTools.feaLib.builder import addOpenTypeFeaturesFromString
from fontTools.fontBuilder import FontBuilder
from fontTools.pens.ttGlyphPen import TTGlyphPen

# the lookups of smalt-lookups.ttf, which the hosted fonts lack: a deletion and other multiple substitutions, the
# components of a ligature that marks attach to, marks on marks within and across ligatures, and a ligature that
# takes a mark in its middle
LOOKUP_FEATURES = """
languagesystem DFLT dflt;
languagesystem latn dflt;
markClass [acutecomb gravecomb] <anchor 0 600> @TOP;
markClass [dotbelowcomb] <anchor 0 -50> @BOTTOM;
feature ccmp {
    sub x by NULL;
    sub y by y y;
    sub z by a b c;
    sub w by w;
} ccmp;
feature liga {
    lookupflag IgnoreMarks;
    sub f f i by f_f_i;
    sub f i by f_i;
    sub a e by a_e;
} liga;
feature kern {
    pos f i -40;
    pos a e -30;
} kern;
feature mark {
    pos base [a b c e f i w y] <anchor 250 520> mark @TOP <anchor 250 -60> mark @BOTTOM;
    pos ligature f_i <anchor 150 520> mark @TOP <anchor 150 -60> mark @BOTTOM ligComponent
        <anchor 450 520> mark @TOP <anchor 450 -60> mark @BOTTOM;
    pos ligature f_f_i <anchor 100 520> mark @TOP ligComponent <anchor 300 520> mark @TOP ligComponent
        <anchor 500 520> mark @TOP <anchor 500 -60> mark @BOTTOM;
    pos ligature a_e <anchor 150 520> mark @TOP ligComponent <anchor NULL> mark @TOP;
} mark;
feature mkmk {
    pos mark [acutecomb gravecomb] <anchor 0 800> mark @TOP;
} mkmk;
"""


def lookup_font(path):
    """Writes smalt-lookups.ttf: the letters a b c e f i w x y z, the ligatures f_i, f_f_i and a_e, and the marks
    acute, grave and dot below, with LOOKUP_FEATURES."""
    letters = list('abcefiwxyz')
    ligatures = ['f_i', 'f_f_i', 'a_e']
    marks = ['acutecomb', 'gravecomb', 'dotbelowcomb']
    order = ['.notdef', 'space'] + letters + ligatures + marks
    cmap = {0x20: 'space', 0x301: 'acutecomb', 0x300: 'gravecomb', 0x323: 'dotbelowcomb'}
    for letter in letters:
        cmap[ord(letter)] = letter
    fb = FontBuilder(1000, isTTF=True)
    fb.setupGlyphOrder(order)
    fb.setupCharacterMap(cmap)
    glyphs = {}
    metrics = {}
    for index, name in enumerate(order):
        pen = TTGlyphPen(None)
        if name == 'space':
            width = 300
        elif name in marks:
            base = -150 if 'below' in name else 620
            pen.moveTo((-60, base))
            pen.lineTo((60, base))
            pen.lineTo((0, base + 120))
            pen.closePath()
            width = 0
        else:
            width = 600 if '_' in name else 300 + (index * 47) % 400
            pen.moveTo((40, 0))
            pen.lineTo((40, 500))
            pen.lineTo((width - 40, 500))
            pen.lineTo((width - 40, 0))
            pen.closePath()
        glyphs[name] = pen.glyph()
        metrics[name] = (width, 40 if width else -60)
    fb.setupGlyf(glyphs)
    fb.setupHorizontalMetrics(metrics)
    fb.setupHorizontalHeader(ascent=900, descent=-300)
    fb.setupNameTable({'familyName': 'Smalt Lookups', 'styleName': 'Regular', 'psName': 'SmaltLookups-Regular'})
    fb.setupOS2(sTypoAscender=900, sTypoDescender=-300, usWinAscent=900, usWinDescent=300, achVendID='SMLT')
    fb.setupPost()
    gdef = 'table GDEF { GlyphClassDef [%s], [%s], [%s], ; } GDEF;\n' % (
        ' '.join(['space'] + letters), ' '.join(ligatures), ' '.join(marks))
    addOpenTypeFeaturesFromString(fb.font, gdef + LOOKUP_FEATURES)
    fb.font['head'].created = fb.font['head'].modified = 0
    fb.save(path)

JOINERS = [0x200C, 0x200D, 0x25CC, 0x20]

LATIN_MARKS = [ord(c) for c in 'affiflAVTWoe.'] + list(range(0x300, 0x316)) + [0x323, 0x327, 0x328, 0x331, 0x334,
                                                                0x338, 0x345, 0x360, 0x361]
ARABIC_MARKS = [0x627, 0x628, 0x644, 0x645, 0x647, 0x64A, 0x622, 0x623, 0x625, 0x640] + list(range(0x64B, 0x656)) + [
    0x670, 0x6D6, 0x6E1]
GREEK_CYRILLIC_MARKS = [0x391, 0x3B1, 0x3B5, 0x3C9, 0x410, 0x430, 0x438, 0x435] + [0x300, 0x301, 0x304, 0x306, 0x308,
                                                                                   0x313, 0x314, 0x342, 0x345]

IGNORABLES = [0x61, 0x62, 0x66, 0x69, 0x301, 0xAD, 0x34F, 0x61C, 0x115F, 0x17B4, 0x180B, 0x180E, 0x200B, 0x200C,
              0x200D, 0x200E, 0x202A, 0x202E, 0x2060, 0x2066, 0x3164, 0xFE00, 0xFEFF, 0xFFA0, 0xFFF0, 0x1BCA0,
              0x1D173, 0xE0001, 0xE0020, 0xE0100]
NORMALIZATION = [0x41, 0x61, 0x65, 0x75, 0x6F, 0xC5, 0xE9, 0xFC, 0x1D6, 0x1E0D, 0x1EC7, 0x1E9B, 0x212B, 0x2126, 0x301,
                 0x300, 0x308, 0x304, 0x323, 0x30A, 0x340, 0x341, 0x343, 0x344, 0x302, 0x307, 0x31B, 0x1EA0, 0x1F80,
                 0x3B1, 0x345, 0x313]
HEBREW_POINTS = [0x5D0, 0x5D1, 0x5D5, 0x5D9, 0x5E9, 0x5EA, 0x5DB, 0x5E4, 0x5BC, 0x5C1, 0x5C2, 0x5BF, 0x5B9, 0x5B8,
                 0x5B7, 0x5B4, 0x591, 0x5A2, 0x5C4]
ARABIC_MODIFIERS = [0x628, 0x644, 0x627, 0x651, 0x654, 0x655, 0x656, 0x658, 0x650, 0x64E, 0x652, 0x6DC, 0x6E3, 0x6E7,
                    0x6E8, 0x8D3, 0x8F3, 0x670]
HANGUL = [0x1100, 0x1101, 0x1112, 0x1161, 0x1162, 0x1175, 0x11A8, 0x11C2, 0xAC00, 0xAC01, 0xB098, 0xD7A3, 0x302E,
          0x302F, 0xA960, 0xD7B0, 0xD7CB, 0x3131, 0x314F]
THAI_LAO = [0xE01, 0xE0D, 0xE10, 0xE1B, 0xE1D, 0xE1F, 0xE2C, 0xE31, 0xE33, 0xE34, 0xE37, 0xE38, 0xE39, 0xE3A, 0xE47,
            0xE48, 0xE49, 0xE4B, 0xE4C, 0xE4D, 0xE4E, 0xE81, 0xEB1, 0xEB3, 0xEB4, 0xEB8, 0xEC8, 0xECD]
COMBINING_CLASSES = [0x61, 0x5D0, 0x5B0, 0x5B1, 0x5B4, 0x5B5, 0x5B8, 0x5BB, 0x5BC, 0x5BD, 0x5C1, 0x5C2, 0x5C7, 0xFB1E,
                     0x64B, 0x64C, 0x64D, 0x650, 0x651, 0x652, 0x670, 0x711, 0xE38, 0xE48, 0xEB8, 0xEC8, 0xF71, 0xF72,
                     0xF74, 0xF80, 0x1DCE, 0x302A, 0x1D16D, 0x35C, 0x35D, 0x362, 0x316, 0x31B, 0x321, 0x327, 0x334]
GRAPHEMES = [0x61, 0x1F1E6, 0x1F1E8, 0x1F1FA, 0x1F600, 0x1F44B, 0x1F3FB, 0x1F3FF, 0x200D, 0x2764, 0xFE0F, 0x1F3F4,
             0xE0067, 0xE0062, 0xE007F, 0xFF76, 0xFF9E, 0xFF9F, 0x20E3, 0x23, 0x2122, 0x300, 0xA9, 0xB2, 0x3000]
MIRRORED = [0x5D0, 0x5D1, 0x5E9, 0x28, 0x29, 0x5B, 0x5D, 0x7B, 0x7D, 0x3C, 0x3E, 0xAB, 0xBB, 0x2039, 0x203A, 0x2264,
            0x2265, 0x220B, 0x2208, 0x31, 0x32, 0x20]
TIBETAN_AND_OTHERS = [0xF40, 0xF42, 0xF71, 0xF72, 0xF74, 0xF7A, 0xF80, 0xF39, 0xFC6, 0xF35, 0xF37, 0x1A20, 0x1A60,
                      0x1A55, 0xC15, 0xC55, 0xC56, 0x711, 0x730, 0x5C7, 0x593, 0x5AE, 0x1DFA, 0x302A, 0x302B]
SPACES = [0x61, 0x31, 0x2E, 0x2D, 0x20, 0xA0, 0x2000, 0x2001, 0x2002, 0x2003, 0x2004, 0x2005, 0x2006, 0x2007, 0x2008,
          0x2009, 0x200A, 0x2011, 0x202F, 0x205F, 0x3000, 0x1680]
MALAYALAM_REPH = [0xD4E, 0xD15, 0xD4D, 0xD30, 0xD3F, 0xD46, 0xD02, 0xD24, 0xD2F, 0xD7A, 0x200D, 0xD57]


def indic(base):
    """The syllable classes of an Indic block laid out as ISCII."""
    virama = base + 0x4D
    return {'C': list(range(base + 0x15, base + 0x3A)), 'N': [base + 0x3C], 'H': [virama], 'R': [base + 0x30],
            'M': [code for code in range(base + 0x3E, base + 0x4D)] + [base + 0x55, base + 0x56, base + 0x57],
            'S': [base + 0x01, base + 0x02, base + 0x03], 'V': list(range(base + 0x05, base + 0x15))}


SYLLABLES = {
    'Deva': indic(0x900), 'Beng': indic(0x980), 'Guru': indic(0xA00), 'Gujr': indic(0xA80), 'Orya': indic(0xB00),
    'Taml': indic(0xB80), 'Telu': indic(0xC00), 'Knda': indic(0xC80), 'Mlym': indic(0xD00),
    'Sinh': {'C': list(range(0xD9A, 0xDC7)), 'N': [], 'H': [0xDCA], 'R': [0xDBB], 'M': list(range(0xDCF, 0xDE0)),
             'S': [0xD82, 0xD83], 'V': list(range(0xD85, 0xD97))},
    'Khmr': {'C': list(range(0x1780, 0x17A3)), 'N': [0x17C9, 0x17CA], 'H': [0x17D2], 'R': [0x179A],
             'M': list(range(0x17B6, 0x17C6)), 'S': [0x17C6, 0x17C7, 0x17C8, 0x17CB, 0x17CD, 0x17D0],
             'V': list(range(0x17A3, 0x17B4))},
    'Mymr': {'C': list(range(0x1000, 0x1022)), 'N': [0x1037], 'H': [0x1039], 'R': [0x1004, 0x103A],
             'M': list(range(0x102B, 0x1036)) + list(range(0x103B, 0x103F)) + [0x1031, 0x1031],
             'S': [0x1036, 0x1037, 0x1038, 0x103A], 'V': list(range(0x1023, 0x102B))},
    'Bali': {'C': list(range(0x1B13, 0x1B34)), 'N': [0x1B34], 'H': [0x1B44], 'R': [0x1B2D],
             'M': list(range(0x1B35, 0x1B44)), 'S': [0x1B00, 0x1B01, 0x1B02, 0x1B03, 0x1B04],
             'V': list(range(0x1B05, 0x1B13))},
    'Java': {'C': list(range(0xA98F, 0xA9B3)), 'N': [0xA9B3], 'H': [0xA9C0], 'R': [0xA9AB],
             'M': list(range(0xA9B4, 0xA9C0)), 'S': [0xA980, 0xA981, 0xA982, 0xA983],
             'V': list(range(0xA984, 0xA98F))},
}


def syllable(generator, classes):
    """Draws one syllable: an optional reph, a consonant cluster with joiners, and its matras and signs."""
    if generator.random() < 0.1 and classes['V']:
        return [generator.choice(classes['V'])] + ([generator.choice(classes['S'])] if classes['S']
                                                   and generator.random() < 0.4 else [])
    text = []
    if generator.random() < 0.25:
        text += classes['R'] + ([classes['H'][0]] if len(classes['R']) == 1 else [0x1039])
        if generator.random() < 0.1:
            text.append(0x200D)
    text.append(generator.choice(classes['C']))
    if classes['N'] and generator.random() < 0.15:
        text.append(classes['N'][0])
    for _ in range(generator.choice([0, 0, 1, 1, 2])):
        if generator.random() < 0.1:
            text.append(generator.choice([0x200C, 0x200D]))
        text.append(classes['H'][0])
        if generator.random() < 0.1:
            text.append(generator.choice([0x200C, 0x200D]))
        text.append(generator.choice(classes['C']))
        if classes['N'] and generator.random() < 0.1:
            text.append(classes['N'][0])
    ending = generator.random()
    if ending < 0.15:
        text.append(classes['H'][0])
        if generator.random() < 0.3:
            text.append(generator.choice([0x200C, 0x200D]))
    elif ending < 0.8:
        text.append(generator.choice(classes['M']))
        if generator.random() < 0.25:
            text.append(generator.choice(classes['M']))
    if classes['S'] and generator.random() < 0.3:
        text.append(generator.choice(classes['S']))
    return text


# font, patch, direction, ISO 15924 script, block start (or the characters to draw from, or 'syllables'), block
# end (-1 to draw from the characters whether the font maps them or not), cases, longest run (of characters, or of
# syllables)
SETS = [
    ('noto-NotoSansDevanagari-Regular.ttf', 'dev2>dev1', 'ltr', 'Deva', 0x900, 0x97F, 160, 7),
    ('noto-NotoSansDevanagari-Regular.ttf', '-', 'ltr', 'Deva', 0x900, 0x97F, 60, 7),
    ('noto-NotoSansKannada-Regular.ttf', 'knd2>knd1', 'ltr', 'Knda', 0xC80, 0xCFF, 100, 7),
    ('noto-NotoSansKannada-Regular.ttf', '-', 'ltr', 'Knda', 0xC80, 0xCFF, 40, 7),
    ('noto-NotoSansMalayalam-Regular.ttf', 'mlm2>mlm1', 'ltr', 'Mlym', 0xD00, 0xD7F, 100, 7),
    ('noto-NotoSansMalayalam-Regular.ttf', '-', 'ltr', 'Mlym', 0xD00, 0xD7F, 40, 7),
    ('noto-NotoSansBengali-Regular.ttf', '-', 'ltr', 'Beng', 0x980, 0x9FF, 60, 7),
    ('noto-NotoSansTelugu-Regular.ttf', 'tel2>tel1', 'ltr', 'Telu', 0xC00, 0xC7F, 60, 7),
    ('noto-NotoSansTamil-Regular.ttf', 'tml2>tml1', 'ltr', 'Taml', 0xB80, 0xBFF, 40, 7),
    ('noto-NotoSansGurmukhi-Regular.ttf', '-', 'ltr', 'Guru', 0xA00, 0xA7F, 40, 7),
    ('noto-NotoSansGujarati-Regular.ttf', '-', 'ltr', 'Gujr', 0xA80, 0xAFF, 40, 7),
    ('noto-NotoSansOriya-Regular.ttf', '-', 'ltr', 'Orya', 0xB00, 0xB7F, 40, 7),
    ('noto-NotoSansSinhala-Regular.ttf', '-', 'ltr', 'Sinh', 0xD80, 0xDFF, 40, 7),
    ('noto-NotoSansMyanmar-Regular.ttf', '-', 'ltr', 'Mymr', 0x1000, 0x109F, 100, 7),
    ('noto-NotoSansKhmer-Regular.ttf', '-', 'ltr', 'Khmr', 0x1780, 0x17FF, 60, 7),
    ('noto-NotoSansBalinese-Regular.ttf', '-', 'ltr', 'Bali', 0x1B00, 0x1B7F, 60, 7),
    ('noto-NotoSansJavanese-Regular.ttf', '-', 'ltr', 'Java', 0xA980, 0xA9DF, 60, 7),
    ('noto-NotoSansThai-Regular.ttf', '-', 'ltr', 'Thai', 0xE00, 0xE7F, 40, 6),
    ('noto-NotoSansLao-Regular.ttf', '-', 'ltr', 'Laoo', 0xE80, 0xEFF, 40, 6),
    ('dejavu-DejaVuSans.ttf', '-', 'rtl', 'Arab', 0x600, 0x6FF, 60, 6),
    ('dejavu-DejaVuSans.ttf', '-', 'rtl', 'Hebr', 0x591, 0x5F4, 40, 6),
    ('smalt-fallback.ttf', '-', 'rtl', 'Hebr', 0x591, 0x5F4, 40, 5),
    ('smalt-fallback.ttf', '-', 'rtl', 'Arab', 0x600, 0x6FF, 40, 5),
    ('smalt-fallback.ttf', '-', 'ltr', 'Latn', 0x300, 0x36F, 40, 5),
    ('dejavu-DejaVuSans.ttf', '-', 'ltr', 'Latn', LATIN_MARKS, 0, 80, 6),
    ('adobe-SourceSans3-Regular.otf', '-', 'ltr', 'Latn', LATIN_MARKS, 0, 80, 6),
    ('dejavu-DejaVuSans.ttf', '-', 'rtl', 'Arab', ARABIC_MARKS, 0, 80, 6),
    ('dejavu-DejaVuSans.ttf', '-', 'ltr', 'Grek', GREEK_CYRILLIC_MARKS, 0, 30, 5),
    ('dejavu-DejaVuSans.ttf', '-', 'ltr', 'Cyrl', GREEK_CYRILLIC_MARKS, 0, 30, 5),
    ('smalt-shaping.ttf', '-', 'ltr', 'Latn', LATIN_MARKS + [ord(c) for c in 'qxzbcdgh'], 0, 60, 6),
    ('smalt-shaping.ttf', '-', 'rtl', 'Arab', ARABIC_MARKS, 0, 40, 5),
    ('dejavu-DejaVuSans.ttf', '-', 'ltr', 'Latn', IGNORABLES, -1, 40, 6),
    ('dejavu-DejaVuSans.ttf', '-', 'ltr', 'Latn', NORMALIZATION, -1, 60, 5),
    ('smalt-render-regular.ttf', '-', 'ltr', 'Latn', NORMALIZATION + [ord(c) for c in 'AVTLoA'], -1, 60, 5),
    ('smalt-fallback.ttf', '-', 'ltr', 'Latn', NORMALIZATION + COMBINING_CLASSES, -1, 60, 5),
    ('smalt-fallback.ttf', '-', 'rtl', 'Hebr', HEBREW_POINTS + COMBINING_CLASSES[:14], -1, 60, 4),
    ('dejavu-DejaVuSans.ttf', '-', 'rtl', 'Hebr', HEBREW_POINTS, -1, 40, 4),
    ('dejavu-DejaVuSans.ttf', '-', 'rtl', 'Arab', ARABIC_MODIFIERS, -1, 50, 5),
    ('smalt-fallback.ttf', '-', 'rtl', 'Arab', ARABIC_MODIFIERS + COMBINING_CLASSES[14:21], -1, 50, 5),
    ('smalt-jamo.ttf', '-', 'ltr', 'Hang', HANGUL, -1, 50, 5),
    ('smalt-fallback-thai.ttf', '-', 'ltr', 'Thai', THAI_LAO[:21], -1, 40, 5),
    ('noto-NotoSansLao-Regular.ttf', '-', 'ltr', 'Laoo', THAI_LAO[21:] + [0xE99, 0xEC9, 0xEB2], -1, 30, 5),
    ('dejavu-DejaVuSans.ttf', '-', 'ltr', 'Latn', GRAPHEMES, -1, 60, 6),
    ('dejavu-DejaVuSans.ttf', '-', 'rtl', 'Hebr', MIRRORED, -1, 50, 6),
    ('dejavu-DejaVuSans.ttf', '-', 'rtl', 'Arab', [0x628, 0x644, 0x627] + MIRRORED[3:], -1, 40, 6),
    ('smalt-fallback.ttf', '-', 'ltr', 'Tibt', TIBETAN_AND_OTHERS, -1, 50, 5),
    ('smalt-fallback.ttf', '-', 'ltr', 'Latn', TIBETAN_AND_OTHERS + [0x61, 0x65], -1, 50, 5),
    ('noto-NotoSansDevanagari-Regular.ttf', 'dev2>dev1', 'ltr', 'Deva', 'syllables', 0, 120, 3),
    ('noto-NotoSansDevanagari-Regular.ttf', '-', 'ltr', 'Deva', 'syllables', 0, 80, 3),
    ('noto-NotoSansMalayalam-Regular.ttf', 'mlm2>mlm1', 'ltr', 'Mlym', 'syllables', 0, 100, 3),
    ('noto-NotoSansMalayalam-Regular.ttf', '-', 'ltr', 'Mlym', 'syllables', 0, 80, 3),
    ('noto-NotoSansBengali-Regular.ttf', '-', 'ltr', 'Beng', 'syllables', 0, 60, 3),
    ('noto-NotoSansKannada-Regular.ttf', '-', 'ltr', 'Knda', 'syllables', 0, 60, 3),
    ('noto-NotoSansTelugu-Regular.ttf', '-', 'ltr', 'Telu', 'syllables', 0, 60, 3),
    ('noto-NotoSansTamil-Regular.ttf', '-', 'ltr', 'Taml', 'syllables', 0, 40, 3),
    ('noto-NotoSansGurmukhi-Regular.ttf', '-', 'ltr', 'Guru', 'syllables', 0, 40, 3),
    ('noto-NotoSansGujarati-Regular.ttf', '-', 'ltr', 'Gujr', 'syllables', 0, 40, 3),
    ('noto-NotoSansOriya-Regular.ttf', '-', 'ltr', 'Orya', 'syllables', 0, 60, 3),
    ('noto-NotoSansSinhala-Regular.ttf', '-', 'ltr', 'Sinh', 'syllables', 0, 60, 3),
    ('noto-NotoSansKhmer-Regular.ttf', '-', 'ltr', 'Khmr', 'syllables', 0, 80, 3),
    ('noto-NotoSansMyanmar-Regular.ttf', '-', 'ltr', 'Mymr', 'syllables', 0, 100, 3),
    ('noto-NotoSansBalinese-Regular.ttf', '-', 'ltr', 'Bali', 'syllables', 0, 60, 3),
    ('noto-NotoSansJavanese-Regular.ttf', '-', 'ltr', 'Java', 'syllables', 0, 60, 3),
    ('noto-NotoSansDevanagari-Regular.ttf', 'dev2>dev3', 'ltr', 'Deva', 'syllables', 0, 100, 3),
    ('noto-NotoSansMyanmar-Regular.ttf', 'mym2>mymr', 'ltr', 'Mymr', 'syllables', 0, 40, 3),
    ('noto-NotoSansKannada-Regular.ttf', 'knd2>knda:GSUB', 'ltr', 'Knda', 'syllables', 0, 100, 3),
    ('noto-NotoSansBengali-Regular.ttf', 'bng2>beng:GSUB', 'ltr', 'Beng', 'syllables', 0, 60, 3),
    ('noto-NotoSansTelugu-Regular.ttf', 'tel2>telu:GSUB', 'ltr', 'Telu', 'syllables', 0, 60, 3),
    ('noto-NotoSansTamil-Regular.ttf', 'tml2>taml:GSUB', 'ltr', 'Taml', 'syllables', 0, 40, 3),
    ('dejavu-DejaVuSans.ttf', '-', 'rtl', 'Syrc', [0x710, 0x712, 0x715, 0x716, 0x72A, 0x72F, 0x730, 0x711, 0x308,
                                                   0x200D], -1, 30, 5),
    ('smalt-fallback.ttf', '-', 'ltr', 'Latn', SPACES, -1, 40, 5),
    ('smalt-render-regular.ttf', '-', 'ltr', 'Latn', SPACES, -1, 30, 5),
    ('dejavu-DejaVuSans.ttf', '-', 'ltr', 'Latn', SPACES, -1, 30, 5),
    ('smalt-jamo.ttf', '-', 'ltr', 'Latn', HANGUL, -1, 40, 5),
    ('noto-NotoSansMalayalam-Regular.ttf', 'mlm2>mlm3', 'ltr', 'Mlym', MALAYALAM_REPH, -1, 60, 5),
    ('noto-NotoSansMalayalam-Regular.ttf', '-', 'ltr', 'Mlym', MALAYALAM_REPH, -1, 40, 5),
    ('smalt-lookups.ttf', '-', 'ltr', 'Latn', [ord(c) for c in 'abcefiwxyz '] + [0x301, 0x300, 0x323], -1, 150, 7),
    ('smalt-shaping.ttf', '-', 'ltr', 'Latn', 0x20, 0x36F, 200, 8),
    ('smalt-shaping.ttf', '-', 'rtl', 'Arab', 0x600, 0x6FF, 150, 7),
    ('smalt-shaping.ttf', '-', 'rtl', 'Hebr', 0x591, 0x5F4, 60, 6),
]

# runs left out where Smalt and HarfBuzz differ:
# - HarfBuzz leaves a mark on a final beh where the mark anchors put it before the beh's cursive attachment moved
#   the beh up or down, while Smalt moves the mark with its base, as the anchors ask;
# - HarfBuzz splits a kern table's pair value between the two glyphs (half on the first advance, half on the second
#   advance and offset), while Smalt puts it on the first advance; the glyphs land at the same places;
# - HarfBuzz attaches the Lao niggahita after a tone mark and the vowel sign i to the base, Smalt to the vowel sign;
# - Smalt hides the shorthand format controls U+1BCA0 to U+1BCA3, which Unicode makes default ignorable and
#   HarfBuzz does not.
DIVERGENCES = {('smalt-render-regular.ttf', (0x56, 0x31B, 0x41)),
               ('noto-NotoSansLao-Regular.ttf', (0xEC8, 0xEB4, 0xECD, 0x200C, 0xEB8))}


def cursive_mark(text):
    """Whether a run of the synthetic shaping font has two joined behs followed by a mark, which the final beh may
    take after its cursive attachment moved it (the first divergence above)."""
    for index in range(len(text) - 2):
        if text[index] == 0x628 and text[index + 1] == 0x628:
            return any(0x64B <= code <= 0x652 for code in text[index + 2:])
    return False


def patched(data, patch):
    if patch == '-':
        return data
    patch, _, only = patch.partition(':')
    old, new = patch.split('>')
    tables = (only.encode('ascii'),) if only else (b'GSUB', b'GPOS')
    data = bytearray(data)
    for index in range(struct.unpack('>H', data[4:6])[0]):
        record = 12 + 16 * index
        if bytes(data[record:record + 4]) in tables:
            table = struct.unpack('>I', data[record + 8:record + 12])[0]
            scripts = table + struct.unpack('>H', data[table + 4:table + 6])[0]
            for entry in range(struct.unpack('>H', data[scripts:scripts + 2])[0]):
                at = scripts + 2 + 6 * entry
                if bytes(data[at:at + 4]) == old.encode('ascii'):
                    data[at:at + 4] = new.encode('ascii')
    return bytes(data)


def main():
    directory, output = sys.argv[1], sys.argv[2]
    lookups = os.path.join(os.path.dirname(output), 'smalt-lookups.ttf')
    lookup_font(lookups)
    generator = random.Random(20261220)
    with open(output, 'w', encoding='utf-8', newline='\n') as out:
        out.write('# Reference shapings written by tools/testdata/fonts/shaping-cases.py; see its documentation.\n')
        for name, patch, direction, script, first, last, cases, longest in SETS:
            with open(lookups if name == 'smalt-lookups.ttf' else os.path.join(directory, name), 'rb') as handle:
                data = patched(handle.read(), patch)
            face = hb.Face(data)
            font = hb.Font(face)
            font.scale = (face.upem, face.upem)
            classes = None
            if first == 'syllables':
                classes = {key: [code for code in values if code in face.unicodes]
                           for key, values in SYLLABLES[script].items()}
                mapped = None
            elif isinstance(first, list):
                mapped = first if last == -1 else [code for code in first if code in face.unicodes]
            else:
                mapped = sorted(code for code in face.unicodes if first <= code <= last)
            for _ in range(cases):
                text = []
                if classes is not None:
                    for index in range(generator.randint(1, longest)):
                        if index > 0 and generator.random() < 0.3:
                            text.append(0x20)
                        text += syllable(generator, classes)
                else:
                    for _ in range(generator.randint(2, longest)):
                        if generator.random() < 0.12:
                            text.append(generator.choice(JOINERS))
                        else:
                            text.append(generator.choice(mapped))
                if (name, tuple(text)) in DIVERGENCES or any(0x1BCA0 <= code <= 0x1BCA3 for code in text) \
                        or name == 'smalt-shaping.ttf' and script == 'Arab' and cursive_mark(text):
                    continue
                buffer = hb.Buffer()
                buffer.add_codepoints(text)
                buffer.direction = direction
                buffer.script = script
                hb.shape(font, buffer, {})
                glyphs = ' '.join('%d@%d:%d,%d,%d,%d' % (info.codepoint, info.cluster, pos.x_advance,
                                                          pos.y_advance, pos.x_offset, pos.y_offset)
                                  for info, pos in zip(buffer.glyph_infos, buffer.glyph_positions))
                out.write('%s\t%s\t%s\t%s\t%s\t%s\n' % (name, patch, direction, script,
                                                        ' '.join('%X' % code for code in text), glyphs))


if __name__ == '__main__':
    main()
