#!/usr/bin/env python3
"""Writes the reference outlines and shapings that the font tests of smalt-core compare against.

Outlines come from fontTools (MIT License, 4.69.1), whose charstring and glyf readers are independent of Smalt's:
each glyph is drawn into a pen that splits TrueType runs of off-curve points into single quadratic segments and
decomposes components and seac accents, and written as a path in design units:

    <font>  <glyph index>  <path>

where the path is a sequence of "M x y", "L x y", "Q x1 y1 x y", "C x1 y1 x2 y2 x y" and "Z", the numbers with at
most three decimals; a contour's last line is not written when it returns to the contour's start, since every
contour closes with that line. A TrueType glyph is drawn from the origin its left phantom point gives (xMin minus
the hmtx left side bearing, as the TrueType specification places it and FreeType draws it); fontTools applies that
shift to simple glyphs only, so the script applies it to composite glyphs itself. For a large font (more than 64 glyphs) the path is replaced by "sha256:" and the hexadecimal
SHA-256 of its UTF-8 text, so the file stays small; the test computes the same digest.

Shapings come from HarfBuzz through uharfbuzz (Apache-2.0 binding of the MIT-licensed HarfBuzz, 0.57.0), with
the font's scale set to its units per em, so positions are in design units:

    <font>  <direction>  <script>  <text as hexadecimal code points>  <glyphs>

where direction is ltr or rtl, script the ISO 15924 tag passed to HarfBuzz, and glyphs a space-separated list of
"glyph@cluster:x_advance,y_advance,x_offset,y_offset" in HarfBuzz's output order (visual order: reversed for
right-to-left text), clusters at HarfBuzz's default level (marks join the cluster of their base). The features are
HarfBuzz's defaults.

The optional fourth file gets, in the same form, the shapings of the fallback fonts (make-fallback-fonts.py):
fonts without the layout tables a script needs, which HarfBuzz shapes with its fallbacks (mark positioning by
combining class, Arabic presentation forms and the Windows-1256 lookups, Hebrew presentation forms, Thai
private-use glyphs, the spaces a font lacks, variation sequences), the Hangul jamo features, and automatic
fractions; the directory then also holds the fallback fonts.

Usage: font-references.py <directory of the hosted fonts> <outlines.tsv> <shapings.tsv> [<fallback-shapings.tsv>]
"""
import hashlib
import os
import sys

import uharfbuzz as hb
from fontTools.pens.basePen import BasePen
from fontTools.ttLib import TTFont

OUTLINE_FONTS = ['smalt-cff.otf', 'smalt-cff2.otf', 'smalt-render-regular.ttf', 'smalt-shaping.ttf',
                 'adobe-SourceSans3-Regular.otf', 'dejavu-DejaVuSans.ttf']

# glyph names fontTools cannot draw: the arithmetic operators of smalt-cff.otf's G (the test derives its
# outline from the Type 2 specification instead)
SKIPPED = {('smalt-cff.otf', 'G')}

SHAPINGS = [
    ('smalt-shaping.ttf', 'ltr', 'Latn', 'office fluff fill'),
    ('smalt-shaping.ttf', 'ltr', 'Latn', 'AVAT To.'),
    ('smalt-shaping.ttf', 'ltr', 'Latn', 'oil kick coil'),
    ('smalt-shaping.ttf', 'ltr', 'Latn', 'axb x zx'),
    ('smalt-shaping.ttf', 'ltr', 'Latn', 'acze bdzfh azeg'),
    ('smalt-shaping.ttf', 'ltr', 'Latn', 'qqqq qq'),
    ('smalt-shaping.ttf', 'ltr', 'Latn', 'lín'),
    ('smalt-shaping.ttf', 'ltr', 'Latn', 'é̀ ọ'),
    ('smalt-shaping.ttf', 'ltr', 'Latn', 'f́ì'),
    ('smalt-shaping.ttf', 'rtl', 'Arab', 'ب'),
    ('smalt-shaping.ttf', 'rtl', 'Arab', 'بب'),
    ('smalt-shaping.ttf', 'rtl', 'Arab', 'ببب'),
    ('smalt-shaping.ttf', 'rtl', 'Arab', 'لا'),
    ('smalt-shaping.ttf', 'rtl', 'Arab', 'بلا لب'),
    ('smalt-shaping.ttf', 'rtl', 'Arab', 'بَبِب'),
    ('smalt-shaping.ttf', 'rtl', 'Arab', 'بـب'),
    ('smalt-shaping.ttf', 'rtl', 'Arab', '(ب)'),
    ('smalt-shaping.ttf', 'rtl', 'Hebr', 'שָ'),
    ('dejavu-DejaVuSans.ttf', 'ltr', 'Latn', 'Office AVATAR fluffy To Wa'),
    ('dejavu-DejaVuSans.ttf', 'ltr', 'Latn', 'é ñ ǟ i̇'),
    ('dejavu-DejaVuSans.ttf', 'ltr', 'Cyrl', 'Привет'),
    ('dejavu-DejaVuSans.ttf', 'ltr', 'Grek', 'Καλημέρα'),
    ('dejavu-DejaVuSans.ttf', 'rtl', 'Arab', 'مرحبا'),
    ('dejavu-DejaVuSans.ttf', 'rtl', 'Arab', 'السلام عليكم'),
    ('dejavu-DejaVuSans.ttf', 'rtl', 'Arab', 'بِسْمِ اللَّهِ'),
    ('dejavu-DejaVuSans.ttf', 'rtl', 'Arab', 'لا لأ لإ لآ'),
    ('dejavu-DejaVuSans.ttf', 'rtl', 'Arab', '(کتاب) [فی]'),
    ('dejavu-DejaVuSans.ttf', 'rtl', 'Hebr', 'שָׁלוֹם'),
    ('dejavu-DejaVuSans.ttf', 'rtl', 'Hebr', 'עברית'),
    ('adobe-SourceSans3-Regular.otf', 'ltr', 'Latn', 'office affluent AVATAR Type'),
    ('adobe-SourceSans3-Regular.otf', 'ltr', 'Latn', 'é ä ố ệ'),
] + [
    # the scripts with syllable reordering (HarfBuzz's Indic, Khmer, Myanmar and Universal Shaping Engine shapers)
    # and Thai and Lao, with Noto Sans: conjuncts, half and below-base forms, reph, pre-base matras, split matras,
    # nukta, joiners, vowel constraints, broken clusters (dotted circles) and SARA AM
    ('noto-NotoSans%s-Regular.ttf' % name, 'ltr', script, text) for name, script, texts in [
        ('Devanagari', 'Deva', ['नमस्ते दुनिया', 'क्षत्रिय', 'र्क र्कि र्क्ष', 'कि क्ति हिन्दी', 'प्रार्थना श्री त्र द्ध',
                                'क्\u200dष क्\u200cष क्\u200d', 'ि ्क', 'अॅ आॆ र्इ', 'क़ ज़्र ड़ि', 'स्त्री र्त्स्न्य',
                                'कं कँ कः क्', 'ॐ ॠ ऌ']),
        ('Bengali', 'Beng', ['বাংলা ভাষা', 'কৌ কো কৈ', 'র্ক ক্ষ জ্ঞান', 'র\u200d্য র্য ক্র', 'য় ড় ঢ়', 'অা ি']),
        ('Gurmukhi', 'Guru', ['ਪੰਜਾਬੀ', 'ਕ੍ਰਿ ਸ੍ਵ ਪ੍ਰੀਤ', 'ਖ਼ ਗ਼ ਕਿੰ']),
        ('Gujarati', 'Gujr', ['ગુજરાતી', 'ર્ક ક્ષ કિ', 'ક્ત્ર દ્ધ શ્રી']),
        ('Oriya', 'Orya', ['ଓଡ଼ିଆ', 'କ୍ଷ ର୍କ କୌ', 'କ୍ୟ କ୍ର କ୍ତ']),
        ('Tamil', 'Taml', ['தமிழ்', 'கொ கோ கௌ', 'க்ஷ ஸ்ரீ கை']),
        ('Telugu', 'Telu', ['తెలుగు', 'క్ష ర్క కై', 'క్త్ర శ్రీ ర్\u200dక']),
        ('Kannada', 'Knda', ['ಕನ್ನಡ', 'ರ್ಕ ಕೋ ಕೈ', 'ಕ್ಷ ರ್\u200dಕ ಸ್ತ್ರೀ']),
        ('Malayalam', 'Mlym', ['മലയാളം', 'ക്ഷ കൊ കൈ', 'ൎക ന്റ ര്\u200d', 'ക്ക്ക സ്ത്രീ']),
        ('Khmer', 'Khmr', ['ភាសាខ្មែរ', 'ក្រ កើ កៅ', 'ស្ត្រី ខ្ញុំ', 'ក្\u200cក ើ']),
        ('Myanmar', 'Mymr', ['မြန်မာ', 'ကြော် သို့', 'င်္ဂ ကျွန်', 'ေ ျ']),
        ('Sinhala', 'Sinh', ['සිංහල', 'ශ්\u200dරී ක්\u200dෂ', 'කෝ කෞ කේ', 'ෙ ්']),
        ('Balinese', 'Bali', ['ᬩᬲᬩᬮᬶ', 'ᬓ᭄ᬱ ᬓᭀ ᬓᬾ', 'ᬓ᭄ᬭ ᬓᬃ']),
        ('Javanese', 'Java', ['ꦲꦏ꧀ꦱꦫꦗꦮ', 'ꦏꦺꦴ ꦏ꧀ꦫ ꦏꦂ', 'ꦏꦾ ꦼ']),
        ('Thai', 'Thai', ['ภาษาไทย', 'น้ำ ทำ ก่ำ', 'กุ ฎฺ ปู่']),
        ('Lao', 'Laoo', ['ພາສາລາວ', 'ນ້ຳ ທຳ ກ່ຳ']),
    ] for text in texts
]

# random strings of each complex script's block, with joiners and spaces: they reach the broken syllables, odd
# orders of marks and unusual conjuncts no hand-written string does
RANDOM_BLOCKS = [('Devanagari', 'Deva', 0x0900, 0x097F), ('Bengali', 'Beng', 0x0980, 0x09FF),
                 ('Gurmukhi', 'Guru', 0x0A00, 0x0A7F), ('Gujarati', 'Gujr', 0x0A80, 0x0AFF),
                 ('Oriya', 'Orya', 0x0B00, 0x0B7F), ('Tamil', 'Taml', 0x0B80, 0x0BFF),
                 ('Telugu', 'Telu', 0x0C00, 0x0C7F), ('Kannada', 'Knda', 0x0C80, 0x0CFF),
                 ('Malayalam', 'Mlym', 0x0D00, 0x0D7F), ('Sinhala', 'Sinh', 0x0D80, 0x0DFF),
                 ('Myanmar', 'Mymr', 0x1000, 0x109F), ('Khmer', 'Khmr', 0x1780, 0x17FF),
                 ('Balinese', 'Bali', 0x1B00, 0x1B7F), ('Javanese', 'Java', 0xA980, 0xA9DF),
                 ('Thai', 'Thai', 0x0E00, 0x0E7F), ('Lao', 'Laoo', 0x0E80, 0x0EFF)]


def random_shapings():
    import random
    import unicodedata
    rows = []
    for name, script, first, last in RANDOM_BLOCKS:
        generator = random.Random(name)
        letters = [chr(c) for c in range(first, last + 1) if unicodedata.category(chr(c)) != 'Cn']
        pool = letters + ['‌', '‍', ' ']
        for _ in range(12):
            text = ''.join(generator.choice(pool) for _ in range(generator.randint(2, 9)))
            rows.append(('noto-NotoSans%s-Regular.ttf' % name, 'ltr', script, text))
    return rows


SHAPINGS += random_shapings()

FALLBACK_SHAPINGS = [
    # marks by combining class (above, below, stacked, double, attached), no GPOS
    ('smalt-fallback.ttf', 'ltr', 'Latn', 'e\u0301 o\u0323 e\u0300\u0301 o\u0323\u0331 x\u0327\u0303'),
    ('smalt-fallback.ttf', 'ltr', 'Latn', 'a\u035Cb a\u0361b i\u0308 l\u0315 g\u0328 \u0131\u0302'),
    ('smalt-fallback.ttf', 'ltr', 'Latn', 'A\u0306\u0301 \u01E2\u0323 q\u031B\u0301 .\u0301 \u0301'),
    # spaces the font lacks
    ('smalt-fallback.ttf', 'ltr', 'Latn', 'a\u2000b\u2001c\u2002d\u2003e\u2004f\u2005g\u2006h'),
    ('smalt-fallback.ttf', 'ltr', 'Latn', 'i\u2007j\u2008k\u2009l\u200Am\u202Fn\u205Fo\u00A0p q'),
    # variation sequences
    ('smalt-fallback.ttf', 'ltr', 'Latn', 'A\uFE00 B\uFE01 a\U000E0100 B\uFE01\uFE02 C\uFE00 A\uFE01'),
    ('smalt-fallback.ttf', 'ltr', 'Latn', 'B\u0301\uFE01 a\uFE00\u0301 \u00E9\uFE00 e\u0301\uFE00'),
    # Arabic presentation forms, ligatures and marks
    ('smalt-fallback.ttf', 'rtl', 'Arab', 'بسم الله الرحمن الرحيم'),
    ('smalt-fallback.ttf', 'rtl', 'Arab', 'لا لأ لإ لآ ملا'),
    ('smalt-fallback.ttf', 'rtl', 'Arab', 'بم تم لم لمح نم يم بر'),
    ('smalt-fallback.ttf', 'rtl', 'Arab', 'بِسْمِ بَّ بُّ بٌّ لَا كِتَابٌ'),
    ('smalt-fallback.ttf', 'rtl', 'Arab', 'فی که گل پچ ـبـ'),
    # Hebrew presentation forms and marks
    ('smalt-fallback.ttf', 'rtl', 'Hebr', 'שָׁלוֹם בְּרֵאשִׁית'),
    ('smalt-fallback.ttf', 'rtl', 'Hebr', 'בּ כּ פּ שּׁ שּׂ יִ אַ אָ וֹ ײַ בֿ'),
    ('smalt-fallback.ttf', 'rtl', 'Hebr', 'אַ\u05B0\u05BD בָ\u05B4\u0591 חֲ'),
    # PostScript ink extents
    ('smalt-fallback-cff.otf', 'ltr', 'Latn', 'e\u0301 o\u0323 A\u030A\u0301 g\u0328\u0327 i\u0308'),
    # Thai private-use glyphs
    ('smalt-fallback-thai.ttf', 'ltr', 'Thai', 'ปู่ ป่ ปิ่ ปั้ ปำ ฝื่น ฟิ้'),
    ('smalt-fallback-thai.ttf', 'ltr', 'Thai', 'ญุ ฐู ฎุ ฏู ญ่ กิ่ น้ำ กุ่ ฤ่'),
    ('smalt-fallback-thai.ttf', 'ltr', 'Thai', '่ ปํ่ ปิ ป็ ปฺ'),
    # Hangul
    ('smalt-jamo.ttf', 'ltr', 'Hang', '가 각 한 글 다'),
    ('smalt-jamo.ttf', 'ltr', 'Hang', '\u1100\u1161 \u1100\u1161\u11A8 \u1112\u1161\u11AB \u1102\u1161'),
    ('smalt-jamo.ttf', 'ltr', 'Hang', '\u1113\u1161 \u1100\u1176 \u1100\u1161\u11C3 \uA960\uD7B0\uD7CB'),
    ('smalt-jamo.ttf', 'ltr', 'Hang', '\uAC00\u11A8 \uAC00\u11AB \uAC00\u11C3 \uB098 \uB098\u11A8 \uAC1C'),
    ('smalt-jamo.ttf', 'ltr', 'Hang', '가\u302E 각\u302F \u302E \u302F \u1100\u1161\u302E \u1100\u302E'),
    ('smalt-jamo.ttf', 'ltr', 'Hang', 'AB \u1100\u1161 A\u1100\u1161B'),
    # the Windows-1256 lookups
    ('smalt-win1256.ttf', 'rtl', 'Arab', 'بسم لا لأ لآ لإ ي ى'),
    ('smalt-win1256.ttf', 'rtl', 'Arab', 'بّ بَّ بُّ بِّ عرب فلسطين'),
    # automatic fractions
    ('adobe-SourceSans3-Regular.otf', 'ltr', 'Latn', '1\u20442 12\u2044345 \u20445 3\u2044 1/2'),
    ('adobe-SourceSans3-Regular.otf', 'rtl', 'Hebr', '12\u204434'),
]


def number(value):
    text = ('%.3f' % value).rstrip('0').rstrip('.')
    return '0' if text in ('-0', '') else text


class PathPen(BasePen):
    def __init__(self, glyph_set):
        super().__init__(glyph_set)
        self.parts = []

    def _moveTo(self, pt):
        self.start = 'L %s %s' % (number(pt[0]), number(pt[1]))
        self.parts.append('M %s %s' % (number(pt[0]), number(pt[1])))

    def _lineTo(self, pt):
        self.parts.append('L %s %s' % (number(pt[0]), number(pt[1])))

    def _qCurveToOne(self, pt1, pt2):
        self.parts.append('Q ' + ' '.join(number(v) for p in (pt1, pt2) for v in p))

    def _curveToOne(self, pt1, pt2, pt3):
        self.parts.append('C ' + ' '.join(number(v) for p in (pt1, pt2, pt3) for v in p))

    def _closePath(self):
        # a line back to the start is the closing line every contour has, so it is not written
        if self.parts and self.parts[-1] == self.start:
            self.parts.pop()
        self.parts.append('Z')

    def _endPath(self):
        self._closePath()


def composite_shift(font, glyph):
    if 'glyf' not in font:
        return 0
    data = font['glyf'][glyph]
    if not data.isComposite():
        return 0
    return font['hmtx'][glyph][1] - data.xMin


def outlines(directory, out):
    for name in OUTLINE_FONTS:
        font = TTFont(os.path.join(directory, name))
        glyph_set = font.getGlyphSet()
        order = font.getGlyphOrder()
        large = len(order) > 64
        for index, glyph in enumerate(order):
            if (name, glyph) in SKIPPED:
                continue
            pen = PathPen(glyph_set)
            shift = composite_shift(font, glyph)
            if shift:
                from fontTools.pens.transformPen import TransformPen
                glyph_set[glyph].draw(TransformPen(pen, (1, 0, 0, 1, shift, 0)))
            else:
                glyph_set[glyph].draw(pen)
            path = ' '.join(pen.parts)
            if large:
                path = 'sha256:' + hashlib.sha256(path.encode('utf-8')).hexdigest()
            out.write('%s\t%d\t%s\n' % (name, index, path))


def shapings(directory, out, rows=None):
    faces = {}
    for name, direction, script, text in rows if rows is not None else SHAPINGS:
        if name not in faces:
            with open(os.path.join(directory, name), 'rb') as handle:
                face = hb.Face(handle.read())
            font = hb.Font(face)
            font.scale = (face.upem, face.upem)
            faces[name] = font
        font = faces[name]
        buffer = hb.Buffer()
        buffer.add_str(text)
        buffer.direction = direction
        buffer.script = script
        hb.shape(font, buffer, {})
        glyphs = ' '.join('%d@%d:%d,%d,%d,%d' % (info.codepoint, info.cluster, pos.x_advance, pos.y_advance,
                                                  pos.x_offset, pos.y_offset)
                          for info, pos in zip(buffer.glyph_infos, buffer.glyph_positions))
        codes = ' '.join('%X' % ord(c) for c in text)
        out.write('%s\t%s\t%s\t%s\t%s\n' % (name, direction, script, codes, glyphs))


def main():
    directory = sys.argv[1]
    with open(sys.argv[2], 'w', encoding='utf-8', newline='\n') as out:
        out.write('# Reference outlines written by tools/testdata/fonts/font-references.py; see its documentation.\n')
        outlines(directory, out)
    with open(sys.argv[3], 'w', encoding='utf-8', newline='\n') as out:
        out.write('# Reference shapings written by tools/testdata/fonts/font-references.py; see its documentation.\n')
        shapings(directory, out)
    if len(sys.argv) > 4:
        with open(sys.argv[4], 'w', encoding='utf-8', newline='\n') as out:
            out.write('# Reference fallback shapings written by tools/testdata/fonts/font-references.py; see its'
                      ' documentation.\n')
            shapings(directory, out, FALLBACK_SHAPINGS)


if __name__ == '__main__':
    main()
