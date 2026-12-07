#!/usr/bin/env python3
"""Writes an ASS script that embeds fonts in its [Fonts] section, for the embedded font tests of smalt-core.

The fonts are the synthetic font of make-test-font.py (2004 bytes, a multiple of three) and two truncations of
it, so the file holds every final group the encoding has: three bytes (smalt-test_0.ttf, the whole font), one byte
(tail1_0.ttf, the font without its last two bytes) and two bytes (tail2_0.ttf, without its last byte). A fourth
entry, broken_0.ttf, holds a lowercase letter, which the encoding cannot produce, so a reader must skip it.

The encoding is the one of the SubStation Alpha v4.00+ specification (Appendix B, "Embedded font/picture
encoding"): every three bytes are split into four six-bit groups, most significant first, and each group plus 33
is written as a character; one remaining byte is written as two characters and two remaining bytes as three, the
missing bits zero; lines hold 80 characters, the last line of a file fewer. This script is written from that text
alone and shares no code with the Java decoder it tests.

Usage: make-ass-fonts.py <smalt-test.ttf> <output.ass>
"""
import sys


def encode(data):
    out = []
    for start in range(0, len(data), 3):
        chunk = data[start:start + 3]
        value = int.from_bytes(chunk + bytes(3 - len(chunk)), 'big')
        groups = [(value >> shift) & 0x3F for shift in (18, 12, 6, 0)]
        out.append(''.join(chr(group + 33) for group in groups[:len(chunk) + 1]))
    text = ''.join(out)
    return [text[index:index + 80] for index in range(0, len(text), 80)]


def main():
    font = open(sys.argv[1], 'rb').read()
    lines = [
        '[Script Info]',
        'Title: Embedded fonts',
        'ScriptType: v4.00+',
        'PlayResX: 384',
        'PlayResY: 288',
        '',
        '[V4+ Styles]',
        'Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, '
        'Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, '
        'MarginR, MarginV, Encoding',
        'Style: Default,Smalt Test,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,2,0,2,10,10,'
        '10,1',
        '',
        '[Fonts]',
    ]
    for name, data in (('smalt-test_0.ttf', font), ('tail1_0.ttf', font[:-2]), ('tail2_0.ttf', font[:-1])):
        lines.append('fontname: ' + name)
        lines.extend(encode(data))
    lines.append('fontname: broken_0.ttf')
    lines.append(encode(font[:30])[0][:-1] + 'a')
    lines += [
        '',
        '[Events]',
        'Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text',
        'Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,#T#',
        '',
    ]
    with open(sys.argv[2], 'w', encoding='utf-8', newline='\r\n') as output:
        output.write('\n'.join(lines))


if __name__ == '__main__':
    main()
