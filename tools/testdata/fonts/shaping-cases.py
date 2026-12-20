#!/usr/bin/env python3
"""Writes the HarfBuzz shapings of generated syllables that core's ShapingCasesTest compares Smalt's shaper with.

Each case is a run of characters drawn from one script's block (or from a list of letters and the combining marks
that attach to them, ligate with them or reorder), among those the font maps, with the joiners, the dotted circle
and the spaces a syllable can meet, shaped with HarfBuzz through uharfbuzz (Apache-2.0 binding of the
MIT-licensed HarfBuzz, 0.57.0) at the font's units per em, as font-references.py shapes its rows:

    <font>  <patch>  <direction>  <script>  <text as hexadecimal code points>  <glyphs>

where patch is "-" or "<old>><new>": the font is shaped after the script tag <old> of its GSUB and GPOS script lists
is renamed <new>, so that, for example, a font with both the new (dev2) and the old (deva) Indic script tags is shaped
by the old specification, or one with only the new tag falls back to its default script. The new name keeps the
script records sorted by tag, as HarfBuzz's binary search needs. The glyphs are written as
font-references.py writes them. The runs are drawn by a seeded generator, so the output is deterministic.

Usage: shaping-cases.py <directory of the hosted fonts> <output.tsv>
"""
import os
import random
import struct
import sys

import uharfbuzz as hb

JOINERS = [0x200C, 0x200D, 0x25CC, 0x20]

LATIN_MARKS = [ord(c) for c in 'affiflAVTWoe.'] + list(range(0x300, 0x316)) + [0x323, 0x327, 0x328, 0x331, 0x334,
                                                                0x338, 0x345, 0x360, 0x361]
ARABIC_MARKS = [0x627, 0x628, 0x644, 0x645, 0x647, 0x64A, 0x622, 0x623, 0x625, 0x640] + list(range(0x64B, 0x656)) + [
    0x670, 0x6D6, 0x6E1]
GREEK_CYRILLIC_MARKS = [0x391, 0x3B1, 0x3B5, 0x3C9, 0x410, 0x430, 0x438, 0x435] + [0x300, 0x301, 0x304, 0x306, 0x308,
                                                                                   0x313, 0x314, 0x342, 0x345]

# font, patch, direction, ISO 15924 script, block start (or the characters to draw from), block end, cases,
# longest run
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
]

# runs left out: HarfBuzz leaves the kasra on a final beh where the mark anchors put it before the beh's cursive
# attachment lowered the beh, while Smalt moves the mark with its base, as the anchors ask
DIVERGENCES = {('smalt-shaping.ttf', (0x627, 0x650, 0x628, 0x628, 0x650))}


def patched(data, patch):
    if patch == '-':
        return data
    old, new = patch.split('>')
    data = bytearray(data)
    for index in range(struct.unpack('>H', data[4:6])[0]):
        record = 12 + 16 * index
        if bytes(data[record:record + 4]) in (b'GSUB', b'GPOS'):
            table = struct.unpack('>I', data[record + 8:record + 12])[0]
            scripts = table + struct.unpack('>H', data[table + 4:table + 6])[0]
            for entry in range(struct.unpack('>H', data[scripts:scripts + 2])[0]):
                at = scripts + 2 + 6 * entry
                if bytes(data[at:at + 4]) == old.encode('ascii'):
                    data[at:at + 4] = new.encode('ascii')
    return bytes(data)


def main():
    directory, output = sys.argv[1], sys.argv[2]
    generator = random.Random(20261220)
    with open(output, 'w', encoding='utf-8', newline='\n') as out:
        out.write('# Reference shapings written by tools/testdata/fonts/shaping-cases.py; see its documentation.\n')
        for name, patch, direction, script, first, last, cases, longest in SETS:
            with open(os.path.join(directory, name), 'rb') as handle:
                data = patched(handle.read(), patch)
            face = hb.Face(data)
            font = hb.Font(face)
            font.scale = (face.upem, face.upem)
            if isinstance(first, list):
                mapped = [code for code in first if code in face.unicodes]
            else:
                mapped = sorted(code for code in face.unicodes if first <= code <= last)
            for _ in range(cases):
                length = generator.randint(2, longest)
                text = []
                for _ in range(length):
                    if generator.random() < 0.12:
                        text.append(generator.choice(JOINERS))
                    else:
                        text.append(generator.choice(mapped))
                if (name, tuple(text)) in DIVERGENCES:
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
