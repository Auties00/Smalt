#!/usr/bin/env python3
"""Writes the synthetic fonts of the subtitle rendering and text shaping tests of smalt-core.

Every font is drawn from scratch by this script, so none carries a third-party design. The glyphs of the Latin
fonts are geometric shapes derived from the character code: a frame (a rectangle with a hole), a triangle or an
ellipse, 400 to 699 units wide, 700 high for capitals and digits, 500 for small letters (750 for those with an
ascender, from -200 for those with a descender), 50 units of side bearing on each side.

  smalt-render-regular.ttf  TrueType, family "Smalt Render", weight 400; 1000 units per em, hhea 800/-200 and
                            typographic 800/-200 but Windows metrics 900/300 (so renderers that size text by the
                            Windows metrics, as VSFilter and libass do, are told apart from those that use the em);
                            underline -120/60, strikeout 300/50; a format 0 kern table (A V -120, T o -80, V A -120,
                            L T -100); maps space and U+00A0 to a 300-unit space and '#' to the em square
  smalt-render-bold.ttf     TrueType, family "Smalt Render", weight 700 and the bold flag, wider and thicker shapes
  smalt-cff.otf             CFF (Type 2 charstrings), family "Smalt Cff", 2048 units per em; its charstrings are
                            written operator by operator so that each Type 2 operator runs: the moves, lines and
                            curves of every form, the four flexes, stem hints with hintmask and cntrmask, a width
                            before the first operator, local and global subroutines nested three deep, the
                            arithmetic and storage operators, and the seac form of endchar (Agrave from A and grave)
  smalt-cff2.otf            CFF2, family "Smalt Cff Two", a variable font with a weight axis whose charstrings blend
                            every coordinate, use vsindex and a private dictionary blend, read at the default
  smalt-shaping.ttf         TrueType, family "Smalt Shaping", whose GSUB, GPOS and GDEF (compiled from an OpenType
                            feature file with fontTools' feaLib) hold every lookup type: Latin ligatures (liga),
                            a contextual alternate (calt), a chained substitution, a multiple substitution (ccmp),
                            pair kerning by glyph and by class, single adjustment, mark-to-base, mark-to-mark and
                            mark-to-ligature attachment, cursive attachment, a reverse chained substitution, and
                            Arabic joining forms (isol, init, medi, fina) with a lam-alef ligature (rlig) and
                            Hebrew points
  smalt-vertical.ttf        TrueType, family "Smalt Vertical": kana, an ideograph and Latin capitals, vertical
                            metrics (vhea, vmtx with advances other than the em and the horizontal ones) and
                            vertical alternates (vert) of the ideographic comma and the prolonged sound mark
  smalt-vertical-plain.ttf  the same glyphs as family "Smalt Vertical Plain", without vertical metrics, with
                            distinct hhea, typographic and Windows metrics, so that the vertical advance a
                            renderer synthesizes shows which metrics it used

The output is deterministic. Requires fontTools (MIT License), version 4.69.1.

Usage: make-render-fonts.py <output directory>
"""
import os
import sys

from fontTools.feaLib.builder import addOpenTypeFeaturesFromString
from fontTools.fontBuilder import FontBuilder
from fontTools.misc.psCharStrings import T2CharString
from fontTools.pens.t2CharStringPen import T2CharStringPen
from fontTools.pens.ttGlyphPen import TTGlyphPen
from fontTools.ttLib import newTable
from fontTools.ttLib.tables._k_e_r_n import KernTable_format_0

ASCENDERS = set('bdfhklt')
DESCENDERS = set('gjpqy')
PUNCTUATION = '.,!?-:;\'"()[]/'


def latin_chars():
    return [chr(c) for c in range(ord('A'), ord('Z') + 1)] + [chr(c) for c in range(ord('a'), ord('z') + 1)] + \
        [chr(c) for c in range(ord('0'), ord('9') + 1)] + list(PUNCTUATION)


def glyph_name(char):
    if char.isalnum():
        return char if char.isalpha() else 'digit' + char
    return 'uni%04X' % ord(char)


def box(char, bold):
    """The extent of a glyph: (width, bottom, top)."""
    code = ord(char)
    width = 400 + (code * 53) % 300
    if bold:
        width += 100
    if char in PUNCTUATION:
        width = 250 + (code * 31) % 150
        return width, 0 if char not in '()[]' else -150, 300 if char in '.,-:;' else 700
    if char.isupper() or char.isdigit():
        return width, 0, 700
    bottom = -200 if char in DESCENDERS else 0
    top = 750 if char in ASCENDERS else 500
    return width, bottom, top


def draw(pen, char, bold, cubic):
    width, bottom, top = box(char, bold)
    x0, x1 = 50, width - 50
    kind = ord(char) % 3
    stroke = 140 if bold else 80
    if kind == 0:
        pen.moveTo((x0, bottom))
        pen.lineTo((x0, top))
        pen.lineTo((x1, top))
        pen.lineTo((x1, bottom))
        pen.closePath()
        if x1 - x0 > 2 * stroke and top - bottom > 2 * stroke:
            pen.moveTo((x0 + stroke, bottom + stroke))
            pen.lineTo((x1 - stroke, bottom + stroke))
            pen.lineTo((x1 - stroke, top - stroke))
            pen.lineTo((x0 + stroke, top - stroke))
            pen.closePath()
    elif kind == 1:
        pen.moveTo((x0, bottom))
        pen.lineTo(((x0 + x1) // 2, top))
        pen.lineTo((x1, bottom))
        pen.closePath()
    else:
        cx, cy = (x0 + x1) // 2, (bottom + top) // 2
        rx, ry = (x1 - x0) // 2, (top - bottom) // 2
        if cubic:
            k = 0.5523
            pen.moveTo((cx + rx, cy))
            pen.curveTo((cx + rx, round(cy - k * ry)), (round(cx + k * rx), cy - ry), (cx, cy - ry))
            pen.curveTo((round(cx - k * rx), cy - ry), (cx - rx, round(cy - k * ry)), (cx - rx, cy))
            pen.curveTo((cx - rx, round(cy + k * ry)), (round(cx - k * rx), cy + ry), (cx, cy + ry))
            pen.curveTo((round(cx + k * rx), cy + ry), (cx + rx, round(cy + k * ry)), (cx + rx, cy))
            pen.closePath()
        else:
            pen.qCurveTo((cx + rx, cy - ry), (cx - rx, cy - ry), (cx - rx, cy + ry), (cx + rx, cy + ry), None)
            pen.closePath()
    return width


def square(pen):
    pen.moveTo((0, 0))
    pen.lineTo((0, 1000))
    pen.lineTo((1000, 1000))
    pen.lineTo((1000, 0))
    pen.closePath()


def notdef(pen):
    pen.moveTo((50, 0))
    pen.lineTo((50, 700))
    pen.lineTo((450, 700))
    pen.lineTo((450, 0))
    pen.closePath()
    pen.moveTo((100, 50))
    pen.lineTo((400, 50))
    pen.lineTo((400, 650))
    pen.lineTo((100, 650))
    pen.closePath()


def render_font(bold):
    chars = latin_chars()
    order = ['.notdef', 'space', 'square'] + [glyph_name(c) for c in chars]
    fb = FontBuilder(1000, isTTF=True)
    fb.setupGlyphOrder(order)
    cmap = {0x20: 'space', 0xA0: 'space', ord('#'): 'square'}
    glyphs = {}
    metrics = {}
    pen = TTGlyphPen(None)
    notdef(pen)
    glyphs['.notdef'] = pen.glyph()
    metrics['.notdef'] = (500, 50)
    glyphs['space'] = TTGlyphPen(None).glyph()
    metrics['space'] = (300, 0)
    pen = TTGlyphPen(None)
    square(pen)
    glyphs['square'] = pen.glyph()
    metrics['square'] = (1000, 0)
    for char in chars:
        pen = TTGlyphPen(None)
        width = draw(pen, char, bold, False)
        name = glyph_name(char)
        glyphs[name] = pen.glyph()
        metrics[name] = (width, 50)
        cmap[ord(char)] = name
    fb.setupCharacterMap(cmap)
    fb.setupGlyf(glyphs)
    fb.setupHorizontalMetrics(metrics)
    fb.setupHorizontalHeader(ascent=800, descent=-200, lineGap=0)
    style = 'Bold' if bold else 'Regular'
    fb.setupNameTable({'familyName': 'Smalt Render', 'styleName': style,
                       'fullName': 'Smalt Render ' + style, 'psName': 'SmaltRender-' + style,
                       'version': 'Version 1.0', 'uniqueFontIdentifier': 'SmaltRender-' + style})
    fb.setupOS2(usWeightClass=700 if bold else 400, fsSelection=0x20 if bold else 0x40,
                sTypoAscender=800, sTypoDescender=-200, sTypoLineGap=0, usWinAscent=900, usWinDescent=300,
                yStrikeoutSize=50, yStrikeoutPosition=300, achVendID='SMLT')
    fb.setupPost(underlinePosition=-120, underlineThickness=60)
    fb.font['head'].macStyle = 1 if bold else 0
    if not bold:
        kern = newTable('kern')
        kern.version = 0
        table = KernTable_format_0()
        table.version = 0
        table.coverage = 1
        table.kernTable = {('A', 'V'): -120, ('T', 'o'): -80, ('V', 'A'): -120, ('L', 'T'): -100}
        kern.kernTables = [table]
        fb.font['kern'] = kern
    fix_dates(fb)
    return fb.font


def fix_dates(fb):
    fb.font['head'].created = 3600 * 24 * 365 * 100
    fb.font['head'].modified = 3600 * 24 * 365 * 100


def cff_font():
    """A CFF font whose charstrings exercise the Type 2 operators, in 2048 units per em."""
    order = ['.notdef', 'space', 'A', 'B', 'C', 'D', 'E', 'F', 'G', 'H', 'grave', 'Agrave']
    # programs in charstring units; the first number of the first stack-clearing operator of some glyphs is
    # the width minus nominalWidthX, which readers must skip
    programs = {
        '.notdef': [500 - 600, 'endchar'],
        'space': [600 - 600, 'endchar'],
        # rmoveto with a width, hlineto and vlineto alternating, rlineto with several pairs
        'A': [1200 - 600, 100, 0, 'rmoveto', 400, 600, -400, 'hlineto', 300, 200, 'vlineto',
              200, 300, 100, -50, -100, -950, 'rlineto', 'endchar'],
        # rrcurveto (two curves), hhcurveto (even and odd), vvcurveto (odd), hvcurveto and vhcurveto with the
        # last-curve extra argument
        'B': [100, 100, 'rmoveto', 0, 200, 100, 200, 200, 0, 200, 0, 100, -200, 0, -200, 'rrcurveto',
              20, 100, 50, 100, 0, 'hhcurveto', 100, 0, 50, 50, 'hhcurveto',
              30, -100, 20, -50, -100, 'vvcurveto',
              -100, -50, -50, -100, 'hvcurveto', -100, -50, 50, -100, 40, 'vhcurveto', 'endchar'],
        # rcurveline and rlinecurve; vmoveto and hmoveto start the contours
        'C': [1000 - 600, 150, 'vmoveto', 0, 300, 200, 200, 300, 0, 200, -200, 'rcurveline',
              -100, -100, -100, -100, 0, -50, -50, -50, -100, 0, 'rlinecurve',
              600, 'hmoveto', 100, 100, -100, 'hlineto', 'endchar'],
        # flex, hflex, hflex1 and flex1
        'D': [100, 300, 'rmoveto', 100, 100, 100, 0, 100, 0, 100, 0, 100, 0, 100, -100, 50, 'flex',
              200, 100, 50, 100, 100, 100, 200, 'hflex',
              -100, 100, -100, 50, -100, -100, -100, -50, -100, 'hflex1',
              -50, -50, -50, -100, -50, -50, -50, -50, -50, -100, 30, 'flex1', 'endchar'],
        # stem hints with a width, hintmask and cntrmask with their mask bytes, vstemhm, hstemhm
        'E': [900 - 600, 0, 50, 300, 50, 'hstemhm', 100, 50, 200, 50, 'vstemhm', 'hintmask', bytes([0xF0]),
              100, 0, 'rmoveto', 600, 700, -600, 'hlineto', 'cntrmask', bytes([0xC0]), 200, 200, 'rmoveto',
              200, 300, -200, 'hlineto', 'endchar'],
        # local and global subroutines, nested: F calls local 0 which calls global 0 which calls local 1
        'F': [100, 100, 'rmoveto', 0 - 107, 'callsubr', 'endchar'],
        # arithmetic: the coordinates are computed with add, sub, mul, div, neg, abs, dup, exch, index, roll,
        # put, get, ifelse, sqrt, eq, and, or, not and drop; by the Type 2 specification the outline is the
        # contour (300,100) (600,200) (1300,200) (1500,400) (1600,0)
        'G': [100, 200, 'add', 50, 2, 'mul', 'rmoveto',
              400, 2, 'div', 100, 'sub', 300, 'neg', 'abs', 'exch', 'rlineto',
              10, 20, 'dup', 'drop', 'exch', 0, 'index', 'drop', 'drop', 'drop',
              7, 0, 'put', 0, 'get', 100, 'mul', 1, 2, 3, 3, 1, 'roll', 'drop', 'drop', 'drop', 0, 'rlineto',
              1, 1, 'eq', 1, 0, 'and', 'or', 0, 'not', 'add', 100, 'mul', 200, 300, 100, 200, 'ifelse', 'rlineto',
              10000, 'sqrt', -400, 'rlineto', 'endchar'],
        # the seac form of endchar is used by Agrave; H is a plain glyph of hints only, then an outline
        'H': [0, 100, 'hstem', 50, 100, 'vstem', 50, 0, 'rmoveto', 100, 800, -100, 'hlineto', 'endchar'],
        'grave': [200, 800, 'rmoveto', 150, -100, 50, 0, -100, 100, 'rlineto', 'endchar'],
        'Agrave': [1200 - 600, 0, 0, 65, 193, 'endchar'],
    }
    fb = FontBuilder(2048, isTTF=False)
    fb.setupGlyphOrder(order)
    fb.setupCharacterMap({0x20: 'space', ord('A'): 'A', ord('B'): 'B', ord('C'): 'C', ord('D'): 'D', ord('E'): 'E',
                          ord('F'): 'F', ord('G'): 'G', ord('H'): 'H', 0x60: 'grave', 0xC0: 'Agrave'})
    charstrings = {name: T2CharString(program=list(program)) for name, program in programs.items()}
    fb.setupCFF('SmaltCff-Regular', {'FullName': 'Smalt Cff Regular', 'FamilyName': 'Smalt Cff'}, charstrings,
                {'defaultWidthX': 0, 'nominalWidthX': 600})
    top = fb.font['CFF '].cff.topDictIndex[0]
    private = top.Private
    from fontTools.cffLib import SubrsIndex, GlobalSubrsIndex
    local = SubrsIndex(private=private, globalSubrs=fb.font['CFF '].cff.GlobalSubrs)
    # local 0: a line, then the global subroutine 0, then a line; local 1: a triangle-closing line and return
    local.append(T2CharString(program=[300, 0, 'rlineto', 0 - 107, 'callgsubr', 0, 300, 'rlineto', 'return']))
    local.append(T2CharString(program=[-300, -150, 'rlineto', 'return']))
    private.Subrs = local
    gsubrs = fb.font['CFF '].cff.GlobalSubrs
    gsubrs.append(T2CharString(program=[0, 300, 'rlineto', 1 - 107, 'callsubr', 'return']))
    for name in order:
        cs = top.CharStrings[name]
        cs.private = private
        cs.globalSubrs = gsubrs
    advances = {'.notdef': 500, 'space': 600, 'A': 1200, 'B': 1000, 'C': 1000, 'D': 1100, 'E': 900, 'F': 800,
                'G': 900, 'H': 600, 'grave': 600, 'Agrave': 1200}
    fb.setupHorizontalMetrics({name: (advances[name], 0) for name in order})
    fb.setupHorizontalHeader(ascent=1600, descent=-448)
    fb.setupNameTable({'familyName': 'Smalt Cff', 'styleName': 'Regular', 'psName': 'SmaltCff-Regular'})
    fb.setupOS2(sTypoAscender=1600, sTypoDescender=-448, usWinAscent=1600, usWinDescent=448, achVendID='SMLT')
    fb.setupPost()
    fix_dates(fb)
    # fontTools does not run the arithmetic operators of G, so the bounds are not recomputed from the outlines
    fb.font.recalcBBoxes = False
    fb.font['head'].xMin, fb.font['head'].yMin, fb.font['head'].xMax, fb.font['head'].yMax = 0, -200, 1800, 1000
    return fb.font


def cff2_font():
    """A CFF2 variable font whose charstrings blend their coordinates."""
    from fontTools.ttLib.tables.otTables import VarStore
    order = ['.notdef', 'space', 'A', 'B']
    fb = FontBuilder(1000, isTTF=False)
    fb.setupGlyphOrder(order)
    fb.setupCharacterMap({0x20: 'space', ord('A'): 'A', ord('B'): 'B'})
    fb.setupNameTable({'familyName': 'Smalt Cff Two', 'styleName': 'Regular', 'psName': 'SmaltCffTwo-Regular'})
    fb.setupFvar([('wght', 100, 400, 900, 'Weight')], [])
    # one region (the weight maximum); blend takes n default values then n deltas, then n
    programs = {
        '.notdef': [],
        'space': [],
        'A': [100, 10, 0, 0, 2, 'blend', 'rmoveto', 400, 50, 1, 'blend', 'hlineto',
              0, 700, 0, 30, 2, 'blend', 'rlineto', -200, -400, 0, 0, 2, 'blend', 'rlineto'],
        'B': [1, 'vsindex', 50, 0, 2, 0, 0, 0, 2, 'blend', 'rmoveto',
              0, 200, 100, 300, 200, 0, 30, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -30, 6, 'blend', 'rrcurveto',
              -300, 0, 0, 1, 'blend', 'vlineto'],
    }
    charstrings = {name: T2CharString(program=list(program)) for name, program in programs.items()}
    fb.setupCFF2(charstrings, regions=[{'wght': (0, 1.0, 1.0)}])
    cff2 = fb.font['CFF2'].cff
    store = cff2.topDictIndex[0].VarStore.otVarStore
    # a second item variation data with two regions, which vsindex 1 selects: reuse the region twice
    from fontTools.ttLib.tables import otTables
    data = otTables.VarData()
    data.ItemCount = 0
    data.Item = []
    data.VarRegionCount = 2
    data.VarRegionIndex = [0, 0]
    data.NumShorts = 0
    store.VarData.append(data)
    store.VarDataCount = len(store.VarData)
    for name in order:
        cs = cff2.topDictIndex[0].CharStrings[name]
        cs.private = cff2.topDictIndex[0].FDArray[0].Private
    fb.setupHorizontalMetrics({'.notdef': (500, 0), 'space': (300, 0), 'A': (600, 0), 'B': (600, 0)})
    fb.setupHorizontalHeader(ascent=800, descent=-200)
    fb.setupOS2(sTypoAscender=800, sTypoDescender=-200, usWinAscent=800, usWinDescent=200, achVendID='SMLT')
    fb.setupPost()
    fix_dates(fb)
    return fb.font


SHAPING_FEATURES = r"""
languagesystem DFLT dflt;
languagesystem latn dflt;
languagesystem arab dflt;
languagesystem hebr dflt;

@LOWER = [a b c d e f g h i j k l m n o p q r s t u v w x y z];
@ROUND = [o c e];
@STRAIGHT = [l i k];

lookup MARKCLASSES { } MARKCLASSES;

feature ccmp {
    # a multiple substitution: the precomposed i-acute decomposes into i and the acute mark
    sub iacute by i acutecomb;
} ccmp;

feature liga {
    sub f f i by f_f_i;
    sub f i by f_i;
    sub f l by f_l;
} liga;

feature calt {
    # a contextual alternate: an x between two small letters takes its alternate
    sub @LOWER x' @LOWER by x.alt;
    # a chained rule with backtrack and lookahead of several glyphs
    sub [a b] [c d] z' [e f] [g h] by z.alt;
} calt;

lookup REVERSE {
    # a reverse chained substitution: a q before a q.alt becomes a q.alt, right to left
    rsub q' [q.alt] by q.alt;
} REVERSE;

feature rclt {
    sub q' q by q.alt;
    lookup REVERSE;
} rclt;

feature kern {
    # glyph pairs, then a class pair, then a single adjustment of every period
    pos A V -120;
    pos V A -100;
    pos T o -80;
    pos @ROUND @STRAIGHT -30;
    pos @STRAIGHT @ROUND -20;
    pos period <10 0 40 0>;
} kern;

markClass [acutecomb gravecomb] <anchor 0 600> @TOP;
markClass [dotbelowcomb] <anchor 0 -50> @BOTTOM;

feature mark {
    pos base [a e o i u n] <anchor 250 520> mark @TOP <anchor 250 -60> mark @BOTTOM;
    pos ligature f_i <anchor 150 760> mark @TOP <anchor 150 -60> mark @BOTTOM
        ligComponent <anchor 420 760> mark @TOP <anchor 420 -60> mark @BOTTOM;
    pos base [alef beh beh.init beh.medi beh.fina lam lam.init lam.medi lam.fina] <anchor 200 700> mark @TOP
        <anchor 200 -100> mark @BOTTOM;
    pos ligature lam_alef <anchor 150 800> mark @TOP <anchor 150 -100> mark @BOTTOM
        ligComponent <anchor 450 800> mark @TOP <anchor 450 -100> mark @BOTTOM;
    pos base [shin] <anchor 300 650> mark @TOP <anchor 300 -80> mark @BOTTOM;
} mark;

feature mkmk {
    pos mark [acutecomb gravecomb] <anchor 0 800> mark @TOP;
} mkmk;

feature isol { sub beh by beh; } isol;
feature init { sub beh by beh.init; sub lam by lam.init; } init;
feature medi { sub beh by beh.medi; sub lam by lam.medi; } medi;
feature fina { sub beh by beh.fina; sub lam by lam.fina; } fina;

feature rlig {
    sub lam.init alef by lam_alef;
    sub lam.medi alef by lam_alef;
} rlig;

feature curs {
    pos cursive beh.init <anchor NULL> <anchor 0 100>;
    pos cursive beh.medi <anchor 500 100> <anchor 0 150>;
    pos cursive beh.fina <anchor 500 120> <anchor NULL>;
} curs;
"""

SHAPING_MARKS = ['acutecomb', 'gravecomb', 'dotbelowcomb', 'fatha', 'kasra', 'qamats']


def shaping_font():
    letters = [chr(c) for c in range(ord('a'), ord('z') + 1)] + ['A', 'V', 'T', 'L', 'period']
    extra = ['f_i', 'f_l', 'f_f_i', 'x.alt', 'z.alt', 'q.alt', 'iacute', 'alef', 'beh', 'beh.init', 'beh.medi',
             'beh.fina', 'lam', 'lam.init', 'lam.medi', 'lam.fina', 'lam_alef', 'shin', 'parenleft', 'parenright',
             'tatweel']
    order = ['.notdef', 'space'] + [n for n in letters] + extra + SHAPING_MARKS
    cmap = {0x20: 'space', ord('.'): 'period', 0xED: 'iacute', 0x627: 'alef', 0x628: 'beh', 0x644: 'lam',
            0x5E9: 'shin', 0x28: 'parenleft', 0x29: 'parenright', 0x640: 'tatweel', 0x301: 'acutecomb',
            0x300: 'gravecomb', 0x323: 'dotbelowcomb', 0x64E: 'fatha', 0x650: 'kasra', 0x5B8: 'qamats'}
    for c in letters:
        if len(c) == 1:
            cmap[ord(c)] = c
    fb = FontBuilder(1000, isTTF=True)
    fb.setupGlyphOrder(order)
    fb.setupCharacterMap(cmap)
    glyphs = {}
    metrics = {}
    for index, name in enumerate(order):
        pen = TTGlyphPen(None)
        if name == 'space':
            width = 300
        elif name in SHAPING_MARKS:
            base = -150 if 'below' in name or name == 'kasra' else 620
            pen.moveTo((-60, base))
            pen.lineTo((60, base))
            pen.lineTo((0, base + 120))
            pen.closePath()
            width = 0
        else:
            width = 300 + (index * 47) % 400
            if '_' in name:
                width = 600
            top = 500 + (index * 29) % 300
            pen.moveTo((40, 0))
            pen.lineTo((40, top))
            pen.lineTo((width - 40, top))
            pen.lineTo((width - 40, 0))
            pen.closePath()
        glyphs[name] = pen.glyph()
        metrics[name] = (width, 40 if width else -60)
    fb.setupGlyf(glyphs)
    fb.setupHorizontalMetrics(metrics)
    fb.setupHorizontalHeader(ascent=900, descent=-300)
    fb.setupNameTable({'familyName': 'Smalt Shaping', 'styleName': 'Regular', 'psName': 'SmaltShaping-Regular'})
    fb.setupOS2(sTypoAscender=900, sTypoDescender=-300, usWinAscent=900, usWinDescent=300, achVendID='SMLT')
    fb.setupPost()
    marks = ' '.join(SHAPING_MARKS)
    ligatures = 'f_i f_l f_f_i lam_alef'
    bases = ' '.join(n for n in order if n not in SHAPING_MARKS and n not in ligatures.split() and n != '.notdef')
    gdef = 'table GDEF { GlyphClassDef [%s], [%s], [%s], ; } GDEF;\n' % (bases, ligatures, marks)
    features = SHAPING_FEATURES.replace('markClass [acutecomb gravecomb]',
                                        'markClass [fatha qamats] <anchor 0 600> @TOP;\nmarkClass [kasra] <anchor 0 -50> '
                                        '@BOTTOM;\nmarkClass [acutecomb gravecomb]')
    addOpenTypeFeaturesFromString(fb.font, gdef + features)
    fix_dates(fb)
    return fb.font


VERTICAL_CHARS = ['あ', 'い', 'う', '一', '、', 'ー']


def vertical_shape(pen, code, width):
    """An asymmetric shape of a CJK glyph, so that a quarter turn shows: a step with a notch."""
    step = 150 + (code * 37) % 200
    pen.moveTo((60, -120))
    pen.lineTo((60, 760))
    pen.lineTo((60 + step, 760))
    pen.lineTo((60 + step, 300))
    pen.lineTo((width - 60, 300))
    pen.lineTo((width - 60, -120))
    pen.closePath()
    pen.moveTo((width - 200, 400))
    pen.lineTo((width - 120, 640))
    pen.lineTo((width - 280, 640))
    pen.closePath()


def vertical_font(metrics):
    """A font with kana, an ideograph, Latin capitals and vertical alternates (vert) for the ideographic comma and
    the prolonged sound mark; with vertical metrics (vhea, vmtx) or without them."""
    latin = ['A', 'B']
    names = {c: 'uni%04X' % ord(c) for c in VERTICAL_CHARS}
    order = ['.notdef', 'space'] + latin + [names[c] for c in VERTICAL_CHARS] + ['uni3001.vert', 'uni30FC.vert']
    fb = FontBuilder(1000, isTTF=True)
    fb.setupGlyphOrder(order)
    cmap = {0x20: 'space'}
    glyphs = {}
    advances = {}
    pen = TTGlyphPen(None)
    notdef(pen)
    glyphs['.notdef'] = pen.glyph()
    advances['.notdef'] = (500, 50)
    glyphs['space'] = TTGlyphPen(None).glyph()
    advances['space'] = (300, 0)
    for char in latin:
        pen = TTGlyphPen(None)
        advances[char] = (draw(pen, char, False, False), 50)
        glyphs[char] = pen.glyph()
        cmap[ord(char)] = char
    for char in VERTICAL_CHARS:
        code = ord(char)
        width = (1000 if metrics else 1040) if code not in (0x3001, 0x30FC) else 700
        pen = TTGlyphPen(None)
        vertical_shape(pen, code, width)
        glyphs[names[char]] = pen.glyph()
        advances[names[char]] = (width, 60)
        cmap[code] = names[char]
    for name, code in (('uni3001.vert', 0x3005), ('uni30FC.vert', 0x30FD)):
        pen = TTGlyphPen(None)
        vertical_shape(pen, code, 900)
        glyphs[name] = pen.glyph()
        advances[name] = (900, 60)
    fb.setupCharacterMap(cmap)
    fb.setupGlyf(glyphs)
    fb.setupHorizontalMetrics(advances)
    family = 'Smalt Vertical' if metrics else 'Smalt Vertical Plain'
    ps = family.replace(' ', '')
    if metrics:
        fb.setupHorizontalHeader(ascent=800, descent=-200, lineGap=0)
        fb.setupOS2(usWeightClass=400, fsSelection=0x40, sTypoAscender=800, sTypoDescender=-200, sTypoLineGap=0,
                    usWinAscent=900, usWinDescent=300, yStrikeoutSize=50, yStrikeoutPosition=300, achVendID='SMLT')
        heights = {name: (1100, 100) for name in order}
        heights[names['い']] = (950, 80)
        heights[names['一']] = (1200, 150)
        heights['uni3001.vert'] = (800, 50)
        fb.setupVerticalHeader(ascent=500, descent=-500, lineGap=0)
        fb.setupVerticalMetrics(heights)
    else:
        # distinct horizontal, typographic and Windows metrics, so that the vertical advance a renderer
        # synthesizes shows which it used
        fb.setupHorizontalHeader(ascent=850, descent=-250, lineGap=0)
        fb.setupOS2(usWeightClass=400, fsSelection=0x40, sTypoAscender=760, sTypoDescender=-190, sTypoLineGap=0,
                    usWinAscent=920, usWinDescent=280, yStrikeoutSize=50, yStrikeoutPosition=300, achVendID='SMLT')
    fb.setupNameTable({'familyName': family, 'styleName': 'Regular', 'fullName': family + ' Regular',
                       'psName': ps + '-Regular', 'version': 'Version 1.0',
                       'uniqueFontIdentifier': ps + '-Regular'})
    fb.setupPost(underlinePosition=-120, underlineThickness=60)
    addOpenTypeFeaturesFromString(fb.font, """
languagesystem DFLT dflt;
languagesystem kana dflt;
languagesystem hani dflt;
feature vert {
    sub uni3001 by uni3001.vert;
    sub uni30FC by uni30FC.vert;
} vert;
""")
    fix_dates(fb)
    return fb.font


def main():
    out = sys.argv[1]
    os.makedirs(out, exist_ok=True)
    fonts = {
        'smalt-render-regular.ttf': render_font(False),
        'smalt-render-bold.ttf': render_font(True),
        'smalt-cff.otf': cff_font(),
        'smalt-cff2.otf': cff2_font(),
        'smalt-shaping.ttf': shaping_font(),
        'smalt-vertical.ttf': vertical_font(True),
        'smalt-vertical-plain.ttf': vertical_font(False),
    }
    for name, font in fonts.items():
        font.save(os.path.join(out, name), reorderTables=True)


if __name__ == '__main__':
    main()
