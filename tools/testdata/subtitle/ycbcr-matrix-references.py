#!/usr/bin/env python3
"""Writes the Y'CbCr values that the ASS "YCbCr Matrix" burn-in test of smalt-core compares against.

For each value of the header (or its absence) and each video color, an ASS script whose one event fills a 64x64
frame with the color &H2080C0& (a \\p1 drawing) is drawn by FFmpeg's "ass" filter, which draws with libass (ISC
License) and converts the colors as the libass documentation (ass_types.h) says: to Y'CbCr with the header's matrix
and range, TV.601 when the header is missing or unknown, the color untouched for None. The frame is black 4:4:4
Y'CbCr of limited range, tagged BT.709, BT.470BG or left unspecified. The script writes one line per case:

    <header>  <video>  <Y>  <Cb>  <Cr>

the 8-bit values at the frame's center. The renderer that made the references is libass 0.17.4 through FFmpeg 8.0.1
(MSYS2 UCRT64 build).

Usage: ycbcr-matrix-references.py <ffmpeg> <output.tsv>
"""
import os
import subprocess
import sys
import tempfile

HEADERS = ['None', 'TV.601', 'PC.601', 'TV.709', 'PC.709', 'TV.240M', 'TV.FCC', 'garbage', None]
VIDEOS = ['bt709', 'bt470bg', 'unspecified']

SCRIPT = """[Script Info]
ScriptType: v4.00+
PlayResX: 64
PlayResY: 64
{header}
[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, \
StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
Style: Default,Smalt Render,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,0,0,7,0,0,0,1

[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
Dialogue: 0,0:00:00.00,0:00:10.00,Default,,0,0,0,,{{\\pos(0,0)\\p1\\c&H2080C0&}}m 0 0 l 64 0 64 64 0 64{{\\p0}}
"""


def main():
    ffmpeg, out = sys.argv[1], sys.argv[2]
    rows = ['# Y\'CbCr values of tools/testdata/subtitle/ycbcr-matrix-references.py: header, video, Y, Cb, Cr.']
    with tempfile.TemporaryDirectory() as work:
        for header in HEADERS:
            name = header or 'missing'
            with open(os.path.join(work, 'case.ass'), 'w', encoding='utf-8', newline='\n') as handle:
                handle.write(SCRIPT.format(header='YCbCr Matrix: %s\n' % header if header else ''))
            for video in VIDEOS:
                source = 'color=c=black:s=64x64:d=0.04,format=yuv444p'
                if video != 'unspecified':
                    source += ',setparams=colorspace=%s:range=tv' % video
                frame = subprocess.run([ffmpeg, '-hide_banner', '-loglevel', 'error', '-f', 'lavfi', '-i', source,
                                        '-vf', 'ass=case.ass', '-frames:v', '1', '-f', 'rawvideo', '-pix_fmt',
                                        'yuv444p', '-'], cwd=work, check=True, capture_output=True).stdout
                center = 32 * 64 + 32
                rows.append('%s\t%s\t%d\t%d\t%d' % (name, video, frame[center], frame[4096 + center],
                                                    frame[8192 + center]))
    with open(out, 'w', encoding='utf-8', newline='\n') as handle:
        handle.write('\n'.join(rows) + '\n')


if __name__ == '__main__':
    main()
