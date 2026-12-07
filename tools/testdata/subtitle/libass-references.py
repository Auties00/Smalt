#!/usr/bin/env python3
"""Writes the ASS scripts and the libass renderings that the subtitle rendering tests of smalt-core compare against.

Each case is an ASS script written by this script (so it carries no third-party content) whose styles use the
synthetic "Smalt Render" and "Smalt Vertical" fonts of make-render-fonts.py, rendered at given times by FFmpeg's "ass" filter, which
draws with libass (ISC License), onto a gray (0x303030) frame of the case's size: FFmpeg sets the storage size to the frame
size, uses no hinting and libass's HarfBuzz shaping. The scripts declare "YCbCr Matrix: None", so FFmpeg draws their
colors as written rather than mapped to the limited range it uses for scripts that declare no matrix. Every glyph the scripts use is in the fonts, so libass never
falls back to a system font. For each case the script writes

    smalt-ass-<case>.ass                 the script
    smalt-ass-<case>-<ms>.rgb.gz         the frame at <ms> milliseconds: width x height RGB24 pixels, gzip
                                         (deterministic: no name, no time)

and prints one line per case for the test: case, width, height and the times. The renderer that made the references
is libass 0.17.4 with FreeType, FriBidi and HarfBuzz, through FFmpeg 8.0.1 (MSYS2 UCRT64 build).

Usage: libass-references.py <ffmpeg> <directory of the hosted fonts> <output directory>
"""
import gzip
import os
import shutil
import subprocess
import sys
import tempfile

HEADER = """[Script Info]
ScriptType: v4.00+
PlayResX: {x}
PlayResY: {y}
WrapStyle: {wrap}
ScaledBorderAndShadow: {sbas}
YCbCr Matrix: None
{extra}
[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
Style: Default,Smalt Render,{size},&H00FFFFFF,&H000000FF,&H00C04000,&H8000A000,0,0,0,0,100,100,0,0,1,{outline},{shadow},2,20,20,20,1
Style: Boxed,Smalt Render,28,&H0000FFFF,&H000000FF,&H00802020,&H40000000,0,0,0,0,100,100,0,0,3,4,2,8,20,20,30,1
Style: Wide,Smalt Render,24,&H00FFC080,&H00FF00FF,&H00102040,&H00000000,1,0,0,0,130,80,3,0,1,1.5,0,5,10,10,10,1
{styles}
[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
"""


def script(events, x=384, y=288, wrap=0, sbas='yes', size=32, outline=2, shadow=2, extra='', styles=''):
    text = HEADER.format(x=x, y=y, wrap=wrap, sbas=sbas, size=size, outline=outline, shadow=shadow, extra=extra,
                         styles=styles)
    for layer, start, end, style, effect, body in events:
        text += 'Dialogue: %d,%s,%s,%s,,0,0,0,%s,%s\n' % (layer, start, end, style, effect, body)
    return text


S, E = '0:00:00.00', '0:00:10.00'

# case: (events, script options, frame width, frame height, times in milliseconds)
CASES = {
    'basic': ([(0, S, E, 'Default', '', 'Hello World')], {}, 384, 288, [500]),
    'alignments': ([(0, S, E, 'Default', '', '{\\an%d}Tag%d' % (n, n)) for n in range(1, 10)], {'size': 24}, 384, 288,
                   [500]),
    'wrap-smart': ([(0, S, E, 'Default', '', 'the quick brown fox jumps over the lazy dog again and again')],
                   {'size': 28}, 384, 288, [500]),
    'wrap-styles': ([(0, S, E, 'Default', '', '{\\q1\\an8}end of line wrapping keeps the first lines full here'),
                     (0, S, E, 'Default', '', '{\\q2\\an5}no wrapping at all\\nbut soft breaks\\Nand hard ones'),
                     (0, S, E, 'Default', '', '{\\q3}smart wrapping with the lower line wider than the top')],
                    {'size': 22}, 384, 288, [500]),
    'colors': ([(0, S, E, 'Default', '', '{\\an7\\c&H0000FF&\\3c&HFF0000&}Red {\\c&H00FF00&}Green '
                                          '{\\1a&H80&}Half {\\alpha&HC0&\\3a&H00&}Faint'),
                (0, S, E, 'Default', '', '{\\an1\\4c&H00FFFF&\\4a&H00&\\shad5}Yellow shadow'),
                (0, S, E, 'Default', '', '{\\an3\\fad(1000,1000)}Fading')],
               {'size': 26}, 384, 288, [500, 5000]),
    'styles': ([(0, S, E, 'Default', '', '{\\an7}Plain {\\b1}Bold{\\b0} {\\i1}Slant{\\i0}'),
                (0, S, E, 'Default', '', '{\\an4}{\\u1}Under{\\u0} {\\s1}Strike{\\s0} {\\b900}Black'),
                (0, S, E, 'Wide', '', 'Wide spaced'),
                (0, S, E, 'Default', '', '{\\an3\\fs16}small {\\fs+10}larger {\\fs-5}less {\\fsp6}spaced')],
               {'size': 26}, 384, 288, [500]),
    'transforms': ([(0, S, E, 'Default', '', '{\\pos(100,80)\\frz30}Turned'),
                    (0, S, E, 'Default', '', '{\\pos(280,80)\\frx50\\fry25}Tilted'),
                    (0, S, E, 'Default', '', '{\\pos(100,200)\\fscx150\\fscy60}Stretch'),
                    (0, S, E, 'Default', '', '{\\pos(280,200)\\fax0.4\\fay0.1}Sheared'),
                    (0, S, E, 'Default', '', '{\\pos(192,260)\\org(0,0)\\frz-8}Origin')],
                   {'size': 26}, 384, 288, [500]),
    'borders': ([(0, S, E, 'Default', '', '{\\an7\\bord5\\shad0}Thick'),
                 (0, S, E, 'Default', '', '{\\an9\\xbord6\\ybord1\\xshad-4\\yshad3}Oval'),
                 (0, S, E, 'Boxed', '', 'Opaque box'),
                 (0, S, E, 'Default', '', '{\\an1\\be2}Soft'),
                 (0, S, E, 'Default', '', '{\\an3\\blur3\\bord3}Blurred'),
                 (0, S, E, 'Default', '', '{\\an5\\bord0\\shad0\\1a&H60&}Ghost')],
                {'size': 30}, 384, 288, [500]),
    'positions': ([(0, S, E, 'Default', '', '{\\pos(60,60)\\an7}Placed'),
                   (0, S, E, 'Default', '', '{\\move(40,150,340,150,0,4000)}Moving'),
                   (0, S, E, 'Default', '', '{\\pos(192,240)\\clip(100,200,250,250)}Clipped text'),
                   (0, S, E, 'Default', '', '{\\pos(192,110)\\iclip(170,80,214,130)}Inverse clip'),
                   (0, S, E, 'Default', '', '{\\pos(300,40)\\clip(m 260 20 l 340 20 300 70)}Shape')],
                  {'size': 28}, 384, 288, [1000, 3000]),
    'drawings': ([(0, S, E, 'Default', '', '{\\an7\\pos(20,20)\\p1}m 0 0 l 100 0 100 60 0 60{\\p0}'),
                  (0, S, E, 'Default', '', '{\\an7\\pos(160,20)\\p2\\c&H00FFFF&}m 0 0 b 200 0 200 160 0 160 l 0 0'),
                  (0, S, E, 'Default', '', '{\\an7\\pos(40,150)\\p1\\3c&H0000FF&\\bord3}m 0 0 s 80 0 80 80 0 80 c'),
                  (0, S, E, 'Default', '', '{\\pos(270,250)\\pbo20}Base{\\p1}m 0 0 l 30 0 30 30 0 30{\\p0}line')],
                 {'size': 26}, 384, 288, [500]),
    'karaoke': ([(0, S, E, 'Default', '', '{\\an7\\k100}one {\\k100}two {\\k100}three'),
                 (0, S, E, 'Default', '', '{\\an4\\kf200}sweeping {\\kf200}fill'),
                 (0, S, E, 'Default', '', '{\\an1\\ko100}out{\\ko100}line {\\K150}up')],
                {'size': 30}, 384, 288, [1500, 2700]),
    'collisions': ([(0, S, E, 'Default', '', 'first line at the bottom'),
                    (0, S, E, 'Default', '', 'second stacks above'),
                    (0, S, E, 'Default', '', 'third goes higher'),
                    (1, S, E, 'Default', '', '{\\an8}top layer one'),
                    (1, S, E, 'Default', '', '{\\an8}top layer two')],
                   {'size': 24}, 384, 288, [500]),
    'animation': ([(0, S, E, 'Default', '', '{\\an5\\t(0,4000,\\fs60\\frz90\\c&H0000FF&)}Grow'),
                   (0, S, E, 'Default', '', '{\\an8\\t(1000,3000,2,\\bord8\\3c&H00FF00&\\fscx200)}Bold'),
                   (0, S, E, 'Default', '', '{\\an2\\t(\\alpha&HFF&)}Vanish')],
                  {'size': 30}, 384, 288, [0, 2000, 4000]),
    'scaled': ([(0, S, E, 'Default', '', 'Scaled script'),
                (0, S, E, 'Default', '', '{\\an8\\bord4\\shad3}Scaled border')],
               {'size': 30, 'sbas': 'no'}, 640, 480, [500]),
    'scaled-sbas': ([(0, S, E, 'Default', '', 'Scaled script'),
                     (0, S, E, 'Default', '', '{\\an8\\bord4\\shad3}Scaled border')],
                    {'size': 30, 'sbas': 'yes'}, 640, 480, [500]),
    'effects': ([(0, S, E, 'Default', 'Banner;10', 'Banner text moves'),
                 (0, S, E, 'Default', 'Scroll up;50;250;20', 'Scrolling up')],
                {'size': 26}, 384, 288, [1000, 3000]),
    'reset': ([(0, S, E, 'Default', '', '{\\an7\\c&H00FF00&\\bord5}green{\\r}plain{\\rWide}wide{\\r}back'),
               (0, S, E, 'Default', '', '{\\an1\\fnSmalt Render\\b1}Bold face {\\fn0}reset')],
              {'size': 26}, 384, 288, [500]),
    'kerning': ([(0, S, E, 'Default', '', '{\\an8}AVATAR LT To'),
                 (0, S, E, 'Default', '', '{\\an2\\fsp4}AVATAR spaced')],
                {'size': 40, 'extra': 'Kerning: yes'}, 384, 288, [500]),
    # vertical (@) fonts: the glyphs from U+02F1 on turn a quarter and advance by their vertical metrics (vmtx,
    # or the ones FreeType synthesizes without them), the vertical alternates (vert) apply, Latin stays upright
    'vertical': ([(0, S, E, 'Default', '', '{\\fn@Smalt Vertical\\an7\\pos(10,10)}あい、ーう'
                                          '一AB'),
                  (0, S, E, 'Default', '', '{\\fn@Smalt Vertical\\frz-90\\an7\\pos(330,20)}あい、ー'
                                          '一'),
                  (0, S, E, 'Default', '', '{\\fn@Smalt Vertical Plain\\an1}あいう一'),
                  (0, S, E, 'Default', '', '{\\fn@Smalt Vertical Plain\\frz-90\\u1\\s1\\an7\\pos(230,60)}'
                                          'あい一'),
                  (0, S, E, 'Default', '', '{\\fnSmalt Vertical\\an3}あ、ー')],
                 {'size': 30}, 384, 288, [500]),
}


def write_gzip(path, data):
    with open(path, 'wb') as raw:
        with gzip.GzipFile(filename='', mode='wb', fileobj=raw, mtime=0, compresslevel=9) as out:
            out.write(data)


def main():
    ffmpeg, fonts, out = sys.argv[1], sys.argv[2], sys.argv[3]
    os.makedirs(out, exist_ok=True)
    with tempfile.TemporaryDirectory() as work:
        font_dir = os.path.join(work, 'fonts')
        os.makedirs(font_dir)
        for name in ('smalt-render-regular.ttf', 'smalt-render-bold.ttf', 'smalt-vertical.ttf',
                     'smalt-vertical-plain.ttf'):
            shutil.copy(os.path.join(fonts, name), font_dir)
        for case, (events, options, width, height, times) in CASES.items():
            text = script(events, **options)
            name = 'smalt-ass-%s.ass' % case
            with open(os.path.join(out, name), 'w', encoding='utf-8', newline='\n') as handle:
                handle.write(text)
            local = os.path.join(work, 'case.ass')
            shutil.copy(os.path.join(out, name), local)
            for ms in times:
                # one frame at the time: a 1000 fps gray source whose frame at <ms> is the one kept, drawn in
                # RGB so that no chroma subsampling blurs the colors
                command = [ffmpeg, '-hide_banner', '-loglevel', 'error', '-f', 'lavfi', '-i',
                           'color=c=0x303030:s=%dx%d:r=1000:d=%f,format=rgb24' % (width, height,
                                                                                  ms / 1000 + 0.002),
                           '-vf', "format=rgb24,ass=case.ass:fontsdir=fonts,select='eq(n\\,%d)'" % ms,
                           '-frames:v', '1',
                           '-f', 'rawvideo', '-pix_fmt', 'rgb24', '-']
                frame = subprocess.run(command, cwd=work, check=True, capture_output=True).stdout
                if len(frame) != width * height * 3:
                    raise SystemExit('%s at %d ms: %d bytes' % (case, ms, len(frame)))
                write_gzip(os.path.join(out, 'smalt-ass-%s-%d.rgb.gz' % (case, ms)), frame)
            print('%s\t%d\t%d\t%s' % (case, width, height, ','.join(str(t) for t in times)))


if __name__ == '__main__':
    main()
