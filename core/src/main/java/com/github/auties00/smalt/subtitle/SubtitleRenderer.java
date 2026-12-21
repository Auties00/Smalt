package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.internal.font.OpenTypeLayout;
import com.github.auties00.smalt.internal.font.Rasterizer;
import com.github.auties00.smalt.internal.font.Shaper;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.subtitle.AssEvents;
import com.github.auties00.smalt.internal.subtitle.Markup;
import com.github.auties00.smalt.internal.subtitle.StyledText;
import com.github.auties00.smalt.internal.subtitle.TextFiles;
import com.github.auties00.smalt.internal.subtitle.WebVttRegion;
import com.github.auties00.smalt.internal.subtitle.WebVttText;
import com.github.auties00.smalt.internal.subtitle.render.AssEvent;
import com.github.auties00.smalt.internal.subtitle.render.AssRenderer;
import com.github.auties00.smalt.internal.subtitle.render.FontFace;
import com.github.auties00.smalt.internal.subtitle.render.FontSet;

import java.text.Bidi;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Draws subtitle cues as pictures to place over video.
 *
 * <h2>ASS and SSA</h2>
 * ASS cues are drawn as libass draws them, with the styles and the resolution of the track's script
 * header: every override tag ({@code \pos}, {@code \move}, {@code \org}, {@code \fad}, {@code \fade},
 * {@code \t}, {@code \clip} and {@code \iclip} with rectangles and drawings, {@code \p} drawings, the
 * rotations, scales, shears and spacing, borders and shadows of every size, {@code \be} and
 * {@code \blur}, the colors and alphas, the four karaoke tags, {@code \r}, {@code \q}, {@code \fn},
 * {@code \fs}, {@code \b} with weights, {@code \i}, underline and strikeout), the border styles 1, 3 and
 * 4, the wrap styles, the {@code Banner} and {@code Scroll} effects, and, when a track is drawn with
 * {@link #render(List, long, int, int)}, layers and the stacking of colliding cues. The fonts a script
 * names are found among the track's attached fonts, the style's font and its fallback fonts by family,
 * full or PostScript name, the closest weight and slant winning; a font is emboldened or slanted when
 * no face of the weight or slant exists, and characters no named font has come from the other fonts.
 * The colors are drawn as written, as libass draws them; {@link #colorMatrix()} gives the script's
 * {@code YCbCr Matrix}, which a renderer placing the pictures on Y'CbCr video applies.
 * An ASS cue drawn alone ({@link #render(SubtitleCue, SubtitleMarkup, SubtitleStyle, int, int)}) uses a
 * {@code Default} style made from the {@link SubtitleStyle} (its font, the size of its em, its colors,
 * outline, margins and alignment, the picture as the script resolution) and is drawn as at its start.
 *
 * <h2>SubRip and WebVTT</h2>
 * Other cues are drawn with the {@link SubtitleStyle}. Their markup gives bold (a bold face when the
 * fonts have one, else the glyphs thickened by 3% of the em size), italic (an italic face, else the
 * glyphs slanted by 0.2), underline, strikeout, the text color and background, the font family and the
 * font size (the {@code <font>} tag of SubRip; the classes, the voice and the {@code ::cue} style sheets
 * of WebVTT, whose {@code opacity} also scales the alpha of the colors and whose {@code visibility} hides
 * text in its place). Lines break at line feeds and wrap at spaces, or within a word that alone is too long, to
 * fit the width available; each paragraph is laid out by the Unicode Bidirectional Algorithm, its
 * direction from its first strong character. The lines are aligned to the left, the center or the
 * right of the text block as the placement column says, and every line is surrounded by the outline.
 * The block is placed as {@link SubtitleStyle#alignment()} says, unless the cue places itself: a SubRip
 * or ASS {@code {\anN}} override sets the keypad position; a WebVTT cue's settings are applied as the
 * WebVTT rendering rules say: {@code align} sets the text alignment (and the column), {@code position}
 * and its alignment set where the cue box starts, {@code size} its width, and {@code line} its row: a
 * percentage puts the box's start, center or end (as the line alignment says) at that fraction of the
 * height, a line number {@code n} puts the first line at {@code n} line heights from the top, a negative
 * one counts from the bottom. A cue in a region of the header is placed in that region: the cues shown
 * in a region form a column at the region's bottom, in the order they start, and the lines that rise
 * above the region are hidden (a scroll region is drawn as its scrolling ends, without the transition).
 * The {@code ::cue} rules with {@code :past} and {@code :future} style the text before and after the time
 * the cues are drawn at, by the cue's timestamp tags. A cue whose {@code vertical} setting is {@code rl} or {@code lr}
 * is laid out in columns, from the right edge or the left, each horizontal glyph form (no vertical alternates) upright
 * in a cell as tall as it is wide and without underline or strikeout; {@code line} places its first column across the
 * width and {@code position}, {@code size} and {@code align} its columns along the height, and it is neither placed in
 * a region nor stacked. Cues drawn together are stacked away from the edge their row is aligned to, in the order they
 * start.
 *
 * <h2>Text</h2>
 * Text is shaped as HarfBuzz shapes it, with the OpenType layout tables of each font (ligatures,
 * contextual forms, the Arabic joining forms, kerning by {@code GPOS} or {@code kern}, mark and cursive
 * positioning), after normalization for what the font maps; the Indic scripts, Khmer, Myanmar, Thai, Lao
 * and the scripts of the Universal Shaping Engine (Sinhala, Tibetan, Balinese, Javanese, Mongolian and
 * many more) are split into syllables and reordered as their shaping specifications say, with dotted
 * circles completing broken syllables.
 *
 * <p>The static methods depend only on their arguments and are thread-safe. An instance created by
 * {@link #create(SubtitleStyle, SubtitleMarkup, byte[], List)} keeps where it placed the ASS cues it drew,
 * so that a cue stays where it was first placed while others come and go, and is not thread-safe.
 */
public final class SubtitleRenderer {
    /**
     * The slant of synthesized italic text.
     */
    private static final double ITALIC_SHEAR = 0.2;

    /**
     * The thickening of synthesized bold text, relative to the em size.
     */
    private static final double BOLD_RADIUS = 0.03;

    /**
     * The thickness of an underline relative to the em size, when the font gives none.
     */
    private static final double UNDERLINE_THICKNESS = 0.05;

    /**
     * The largest distance between a curve and the lines that approximate it, in pixels.
     */
    private static final double TOLERANCE = 0.1;

    /**
     * The weight from which a face counts as bold.
     */
    private static final int BOLD_WEIGHT = 600;

    private final SubtitleStyle style;
    private final SubtitleMarkup markup;
    private final AssRenderer ass;
    private final WebVttText.Layout webVtt;
    private final MediaLimits limits;
    private final IdentityHashMap<SubtitleCue, Long> order = new IdentityHashMap<>();

    private SubtitleRenderer(SubtitleStyle style, SubtitleMarkup markup, AssRenderer ass, WebVttText.Layout webVtt,
                             MediaLimits limits) {
        this.style = style;
        this.markup = markup;
        this.ass = ass;
        this.webVtt = webVtt;
        this.limits = limits;
    }

    /**
     * Returns a renderer of the cues of a track without a header.
     *
     * @param style the font, size, colors and placement
     * @param markup the markup of the cue text
     * @return the renderer
     */
    public static SubtitleRenderer create(SubtitleStyle style, SubtitleMarkup markup) {
        return create(style, markup, new byte[0], List.of());
    }

    /**
     * Returns a renderer of the cues of a track.
     *
     * @param style the font, size, colors and placement of cues the track does not style itself; for an
     * ASS track, the fonts a script does not find among the attached fonts
     * @param markup the markup of the cue text
     * @param header the track header (its codec configuration): the script header of an ASS track, with
     * its styles and resolution, or the header of a WebVTT track, with its style sheets and regions; empty
     * for none
     * @param attachedFonts the fonts the track's file attaches, which ASS scripts name
     * @return the renderer, which draws under the {@linkplain MediaLimits#defaults() default limits}
     */
    public static SubtitleRenderer create(SubtitleStyle style, SubtitleMarkup markup, byte[] header,
                                          List<SubtitleFont> attachedFonts) {
        return create(style, markup, header, attachedFonts, MediaLimits.DEFAULT);
    }

    /**
     * Returns a renderer of the cues of a track that draws under limits.
     *
     * <p>{@link MediaLimits#maxPixels()} bounds each mask drawn, which may exceed the picture by what its blur, its
     * shadow and the placement of the cue can bring into it, and {@link MediaLimits#maxEntries()} the points of an ASS
     * drawing and the line segments of an outline. The fonts keep the limits they were read with.
     *
     * @param style the font, size, colors and placement of cues the track does not style itself; for an
     * ASS track, the fonts a script does not find among the attached fonts
     * @param markup the markup of the cue text
     * @param header the track header, as {@link #create(SubtitleStyle, SubtitleMarkup, byte[], List)} takes it
     * @param attachedFonts the fonts the track's file attaches, which ASS scripts name
     * @param limits the bounds of what is drawn
     * @return the renderer
     */
    public static SubtitleRenderer create(SubtitleStyle style, SubtitleMarkup markup, byte[] header,
                                          List<SubtitleFont> attachedFonts, MediaLimits limits) {
        Objects.requireNonNull(style, "style");
        Objects.requireNonNull(markup, "markup");
        Objects.requireNonNull(header, "header");
        Objects.requireNonNull(limits, "limits");
        var fonts = List.copyOf(attachedFonts);
        var text = header.length == 0 ? "" : TextFiles.decode(header);
        if (markup == SubtitleMarkup.ASS) {
            var faces = new ArrayList<FontFace>();
            for (var font : fonts) {
                faces.add(font.face());
            }
            faces.addAll(fontSet(style).faces());
            return new SubtitleRenderer(style, markup, new AssRenderer(text.isBlank() ? defaultScript(style, 0, 0)
                    : text, new FontSet(faces, style.font().familyName()), limits), WebVttText.Layout.EMPTY, limits);
        }
        var layout = markup == SubtitleMarkup.WEBVTT && !text.isEmpty() ? WebVttText.layout(text)
                : WebVttText.Layout.EMPTY;
        return new SubtitleRenderer(style, markup, null, layout, limits);
    }

    /**
     * Returns the Y'CbCr matrix and range the colors of an ASS track are meant to reach Y'CbCr video
     * with: its script's {@code YCbCr Matrix} ({@code TV.601} when the header is missing or unknown, as
     * VSFilter converts), or empty when they are to be used as written ({@code None}) or the track is not
     * ASS. The drawn pictures hold the colors as written; a renderer placing them on Y'CbCr video converts
     * each color to Y'CbCr with this matrix and range and keeps those values, as the libass documentation
     * describes, which {@link com.github.auties00.smalt.transcode.SubtitleBurnIn} does. The primaries and
     * transfer of the returned color are unspecified.
     *
     * @return the matrix and range, or empty
     */
    public Optional<ColorInfo> colorMatrix() {
        return ass == null ? Optional.empty() : Optional.ofNullable(ass.colorMatrix());
    }

    /**
     * Returns whether a cue can draw differently at different times while it is shown: an ASS cue that
     * moves, fades, transforms, scrolls or has karaoke.
     *
     * @param cue the cue to inspect
     * @return whether its drawing depends on the time
     */
    public boolean isAnimated(SubtitleCue cue) {
        return ass != null && AssRenderer.isAnimated(assEvent(cue, 0));
    }

    /**
     * Draws the cues of the track shown at a time.
     *
     * @param cues the cues of the track, shown or not, in track order
     * @param timeMicros the time in microseconds
     * @param width the width of the picture the cues are placed on, in pixels, positive
     * @param height the height of the picture the cues are placed on, in pixels, positive
     * @return the drawn cues in drawing order, with their positions on the picture
     * @throws IllegalArgumentException if the width or the height is not positive
     * @throws MediaException.Malformed if a font is damaged
     * @throws MediaException.LimitExceeded if a mask, a drawing or an outline
     * exceeds the limits of the renderer, or a glyph those of its font
     * @throws MediaException if the content cannot be handled for another reason
     */
    public List<SubtitleBitmap> render(List<SubtitleCue> cues, long timeMicros, int width, int height)
            throws MediaException {
        Objects.requireNonNull(cues, "cues");
        checkSize(width, height);
        if (ass != null) {
            var events = new ArrayList<AssEvent>();
            var keys = new HashSet<Object>();
            for (var index = 0; index < cues.size(); index++) {
                var cue = cues.get(index);
                var event = assEvent(cue, readOrder(cue));
                events.add(event);
                keys.add(event.key());
            }
            ass.retain(keys);
            return ass.render(events, Math.floorDiv(timeMicros, 1000), width, height);
        }
        var shown = new ArrayList<SubtitleCue>();
        for (var cue : cues) {
            if (cue.startMicros() <= timeMicros && timeMicros < cue.endMicros()) {
                shown.add(cue);
            }
        }
        shown.sort(Comparator.comparingLong(SubtitleCue::startMicros));
        var stacked = new int[3];
        var result = new ArrayList<SubtitleBitmap>();
        var regions = new LinkedHashMap<WebVttRegion, List<Drawn>>();
        for (var cue : shown) {
            var drawn = drawStyled(cue, markup, style, width, height, webVtt, timeMicros, limits);
            if (drawn == null) {
                continue;
            }
            if (drawn.region != null) {
                regions.computeIfAbsent(drawn.region, ignored -> new ArrayList<>()).add(drawn);
                continue;
            }
            var bitmap = drawn.bitmap;
            var offset = stacked[drawn.row];
            var y = switch (drawn.row) {
                case 0 -> bitmap.y() - offset;
                case 2 -> bitmap.y() + offset;
                default -> bitmap.y();
            };
            if (drawn.row != 1) {
                stacked[drawn.row] += drawn.extent;
            }
            result.add(new SubtitleBitmap(bitmap.picture(), bitmap.x(), y));
        }
        for (var entry : regions.entrySet()) {
            stackRegion(entry.getKey(), entry.getValue(), height, result);
        }
        return result;
    }

    /**
     * Stacks the cues shown in a region as the region's box lays them out (W3C WebVTT, 7.3): a column of
     * the cues in the order they start, the last at the bottom of the region, the lines that rise above the
     * region's top hidden.
     *
     * @param region the region whose box holds the cues
     * @param drawn the drawn cues of the region, each anchored at the region's bottom, in start order
     * @param height the height of the picture
     * @param result receives the placed cues
     */
    private static void stackRegion(WebVttRegion region, List<Drawn> drawn, int height, List<SubtitleBitmap> result)
            throws MediaException.CapacityExceeded {
        var top = (int) Math.round(region.top() * height);
        var offset = 0.0;
        var placed = new ArrayList<SubtitleBitmap>();
        for (var index = drawn.size() - 1; index >= 0; index--) {
            var cue = drawn.get(index);
            var bitmap = cue.bitmap;
            var y = (int) Math.round(bitmap.y() - offset);
            offset += cue.textHeight;
            var picture = bitmap.picture();
            var hidden = top - y;
            if (hidden >= picture.height()) {
                break;
            }
            if (hidden > 0) {
                picture = (RgbaPicture) ImageOps.crop(picture, 0, hidden,
                        picture.width(), picture.height() - hidden);
                y = top;
            }
            placed.addFirst(new SubtitleBitmap(picture, bitmap.x(), y));
        }
        result.addAll(placed);
    }

    /**
     * Draws a cue for a picture of a size.
     *
     * @param cue the cue; an ASS cue is drawn as at its start, others ignore its timing
     * @param markup the markup of the cue text
     * @param style the font, size, colors and placement
     * @param width the width of the picture the cue is placed on, in pixels, positive
     * @param height the height of the picture the cue is placed on, in pixels, positive
     * @return the drawn cue, or empty when its text shows nothing (no characters, or only spaces)
     * @throws IllegalArgumentException if the width or the height is not positive
     * @throws MediaException.Malformed if a glyph of the font is damaged
     * @throws MediaException.LimitExceeded if what is drawn exceeds the
     * {@linkplain MediaLimits#defaults() default limits}, or a glyph the limits of its font
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static Optional<SubtitleBitmap> render(SubtitleCue cue, SubtitleMarkup markup, SubtitleStyle style,
                                                  int width, int height) throws MediaException {
        Objects.requireNonNull(cue, "cue");
        Objects.requireNonNull(markup, "markup");
        Objects.requireNonNull(style, "style");
        checkSize(width, height);
        if (markup == SubtitleMarkup.ASS) {
            var renderer = new AssRenderer(defaultScript(style, width, height), fontSet(style),
                    MediaLimits.DEFAULT);
            var event = assEvent(cue, 0);
            var drawn = renderer.render(List.of(new AssEvent(event.key(), 0, Long.MAX_VALUE / 2, event.layer(),
                    0, event.style(), event.marginL(), event.marginR(), event.marginV(), event.effect(),
                    event.text())), 0, width, height);
            return drawn.isEmpty() ? Optional.<SubtitleBitmap>empty() : Optional.of(merge(drawn));
        }
        var drawn = drawStyled(cue, markup, style, width, height, WebVttText.Layout.EMPTY, -1, MediaLimits.DEFAULT);
        return drawn == null ? Optional.<SubtitleBitmap>empty() : Optional.of(drawn.bitmap);
    }

    private static void checkSize(int width, int height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("picture size " + width + "x" + height + " is not positive");
        }
    }

    private long readOrder(SubtitleCue cue) {
        var known = order.get(cue);
        if (known == null) {
            known = (long) order.size();
            order.put(cue, known);
        }
        return known;
    }

    /**
     * Returns the ASS event of a cue.
     *
     * @param cue the cue, whose settings hold the event fields
     * @param readOrder the position of the cue in its track
     * @return the event
     */
    private static AssEvent assEvent(SubtitleCue cue, long readOrder) {
        var event = AssEvents.withFields(readOrder, cue.settings(), cue.text());
        var start = Math.floorDiv(cue.startMicros(), 1000);
        var end = Math.floorDiv(cue.endMicros(), 1000);
        return new AssEvent(cue, start, Math.max(0, end - start), number(event.layer()), readOrder, event.style(),
                number(event.marginL()), number(event.marginR()), number(event.marginV()), event.effect(),
                event.text());
    }

    private static int number(String text) {
        try {
            return Integer.parseInt(text.strip());
        } catch (NumberFormatException exception) {
            return 0;
        }
    }

    /**
     * Returns the fonts of a style: its font, then its fallback fonts.
     *
     * @param style the style whose fonts are listed
     * @return the fonts
     */
    private static FontSet fontSet(SubtitleStyle style) {
        var faces = new ArrayList<FontFace>();
        faces.add(style.font().face());
        for (var font : style.fallbackFonts()) {
            faces.add(font.face());
        }
        return new FontSet(faces, style.font().familyName());
    }

    /**
     * Returns an ASS script whose {@code Default} style is a {@link SubtitleStyle}.
     *
     * @param style the style the {@code Default} style copies
     * @param width the picture width, which is the script width, or 0 for 384
     * @param height the picture height, which is the script height, or 0 for 288
     * @return the script header
     */
    private static String defaultScript(SubtitleStyle style, int width, int height) {
        var x = width > 0 ? width : 384;
        var y = height > 0 ? height : 288;
        var font = style.font().font();
        var metrics = font.windowsMetrics();
        // ASS sizes text by its Windows ascender and descender, the style by its em
        var fontSize = style.size() * y * (metrics[0] - metrics[1]) / font.unitsPerEm();
        var outline = style.outline() * style.size() * y;
        return "[Script Info]\nScriptType: v4.00+\nPlayResX: " + x + "\nPlayResY: " + y
                + "\nScaledBorderAndShadow: yes\nWrapStyle: 0\n\n[V4+ Styles]\nFormat: Name, Fontname, Fontsize, "
                + "PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, "
                + "ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, "
                + "MarginV, Encoding\nStyle: Default," + style.font().familyName().replace(',', ' ') + ","
                + String.format(Locale.ROOT, "%.4f", fontSize) + "," + assColor(style.color()) + ",&H000000FF,"
                + assColor(style.outlineColor()) + ",&H00000000,0,0,0,0,100,100,0,0,1,"
                + String.format(Locale.ROOT, "%.4f", outline) + ",0," + style.alignment() + ","
                + Math.round(style.marginX() * x) + "," + Math.round(style.marginX() * x) + ","
                + Math.round(style.marginY() * y) + ",1\n";
    }

    /**
     * {@return an ARGB color in the ASS {@code &HAABBGGRR} form, whose alpha is the transparency}
     *
     * @param argb the color
     */
    private static String assColor(int argb) {
        var alpha = 255 - (argb >>> 24);
        var value = alpha << 24 | (argb & 0xFF) << 16 | (argb >>> 8 & 0xFF) << 8 | argb >>> 16 & 0xFF;
        return String.format(Locale.ROOT, "&H%08X", value);
    }

    /**
     * Paints pictures over each other into one.
     *
     * @param bitmaps the pictures, in drawing order
     * @return the merged picture
     */
    private static SubtitleBitmap merge(List<SubtitleBitmap> bitmaps) {
        if (bitmaps.size() == 1) {
            return bitmaps.getFirst();
        }
        int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE;
        for (var bitmap : bitmaps) {
            x0 = Math.min(x0, bitmap.x());
            y0 = Math.min(y0, bitmap.y());
            x1 = Math.max(x1, bitmap.x() + bitmap.picture().width());
            y1 = Math.max(y1, bitmap.y() + bitmap.picture().height());
        }
        var picture = RgbaPicture.allocate(x1 - x0, y1 - y0, true);
        var target = picture.pixels();
        for (var bitmap : bitmaps) {
            var source = bitmap.picture();
            for (var y = 0; y < source.height(); y++) {
                for (var x = 0; x < source.width(); x++) {
                    var from = y * source.stride() + 4 * x;
                    var alpha = (source.pixels()[from + 3] & 0xFF) / 255.0;
                    if (alpha == 0) {
                        continue;
                    }
                    var to = (y + bitmap.y() - y0) * picture.stride() + 4 * (x + bitmap.x() - x0);
                    var under = (target[to + 3] & 0xFF) / 255.0 * (1 - alpha);
                    var total = alpha + under;
                    for (var channel = 0; channel < 3; channel++) {
                        var value = ((source.pixels()[from + channel] & 0xFF) * alpha
                                + (target[to + channel] & 0xFF) * under) / total;
                        target[to + channel] = (byte) Math.round(value);
                    }
                    target[to + 3] = (byte) Math.round(total * 255);
                }
            }
        }
        return new SubtitleBitmap(picture, x0, y0);
    }

    // ---- SubRip and WebVTT ----

    /**
     * A drawn cue and the keypad row it is stacked in.
     *
     * @param bitmap the picture
     * @param row 0 bottom, 1 middle, 2 top
     * @param extent the height it takes in its row when cues are stacked
     * @param region the WebVTT region it is laid out in, or {@code null}
     * @param textHeight the height of its lines
     */
    private record Drawn(SubtitleBitmap bitmap, int row, int extent, WebVttRegion region, double textHeight) {
    }

    /**
     * A shaped glyph of the styled path.
     */
    private static final class Glyph {
        FontFace face;
        int glyph;
        int style;
        int color;
        long background;
        double scale;
        double bold;
        double shear;
        double advance;
        double offsetX;
        double offsetY;
        double position;
        boolean space;
        boolean breakAfter;
        int level;
        int cluster;
    }

    /**
     * The glyphs of one line.
     */
    private static final class Line {
        final List<Glyph> glyphs = new ArrayList<>();
        double width;
    }

    private static Drawn drawStyled(SubtitleCue cue, SubtitleMarkup markup, SubtitleStyle style, int width,
                                    int height, WebVttText.Layout webVtt, long now, MediaLimits limits)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        var fonts = fontSet(style);
        var primary = style.font().font();
        var em = style.size() * height;
        var placement = new Placement(style.alignment());
        WebVttRegion region = null;
        var context = Markup.Context.of(cue).withWebVtt(webVtt).withNow(now);
        if (markup == SubtitleMarkup.WEBVTT) {
            placement.webVtt(cue.settings());
            // a vertical cue is in no region (W3C WebVTT, "parse the WebVTT cue settings")
            if (!webVtt.regions().isEmpty() && placement.vertical == 0) {
                region = WebVttRegion.of(webVtt.regions(), cue.settings());
            }
        } else {
            var alignment = Markup.subRipAlignment(cue.text());
            if (alignment != 0) {
                placement.column = (alignment - 1) % 3;
                placement.row = (alignment - 1) / 3;
                placement.textColumn = placement.column;
            }
        }
        var styled = Markup.parse(cue.text(), markup, context);
        if (region != null) {
            var placed = region.place(styled, cue.settings());
            if (placed.hasPosition()) {
                var alignment = placed.alignment() == 0 ? 2 : placed.alignment();
                placement.column = (alignment - 1) % 3;
                placement.textColumn = placement.column;
                placement.row = (alignment - 1) / 3;
                placement.anchorX = placed.x();
                placement.anchorY = placed.y();
            }
        }
        // a vertical cue lays its lines out as columns, whose length the picture's height bounds
        var vertical = placement.vertical != 0;
        var maxWidth = vertical ? placement.columnLength(height, style.marginY())
                : placement.boxWidth(width, style.marginX());
        var lines = layout(styled.runs(), fonts, style, em, height, maxWidth);
        var visible = false;
        var widest = 0.0;
        for (var line : lines) {
            widest = Math.max(widest, line.width);
            for (var glyph : line.glyphs) {
                visible |= glyph.glyph > 0 && !glyph.face.font().path(glyph.glyph).isEmpty()
                        || (glyph.style & (StyledText.UNDERLINE | StyledText.STRIKEOUT)) != 0
                        || glyph.background != StyledText.NO_COLOR && !glyph.space;
            }
        }
        if (!visible) {
            return null;
        }
        var scale = em / primary.unitsPerEm();
        var outline = style.outline() * em;
        var ascent = primary.ascender() * scale;
        var descent = -primary.descender() * scale;
        var natural = (primary.ascender() - primary.descender() + primary.lineGap()) * scale;
        var lineHeight = (natural > 0 ? natural : 1.2 * em) * style.lineSpacing();
        var bold = Math.max(0.5, BOLD_RADIUS * em);
        var padY = (int) Math.ceil(outline + bold + 1);
        var padTop = padY + (int) Math.ceil(Math.clamp((primary.yMax() - primary.ascender()) * scale, 0, 2 * em));
        var padBottom = padY + (int) Math.ceil(Math.clamp((primary.descender() - primary.yMin()) * scale, 0, 2 * em));
        var reach = Math.min(3 * em, Math.max(Math.max(ascent, descent), Math.max(primary.yMax(), -primary.yMin())
                * scale));
        var padX = (int) Math.ceil(outline + bold + 1 + ITALIC_SHEAR * reach);
        var linesHeight = lines.size() * lineHeight;
        // text past four picture sizes is clipped by the target anyway, so the block is bounded
        var blockWidth = (int) Math.ceil(Math.min(vertical ? linesHeight : widest, 4.0 * width)) + 2 * padX;
        var blockHeight = (int) Math.ceil(Math.min(vertical ? widest : linesHeight, 4.0 * height)) + padTop
                + padBottom;
        LimitChecks.checkArea(limits, blockWidth, blockHeight, "a subtitle block");
        var groups = new LinkedHashMap<Integer, Rasterizer[]>();
        var backgrounds = new LinkedHashMap<Long, Rasterizer>();
        var anyBold = false;
        for (var row = 0; row < lines.size(); row++) {
            var line = lines.get(row);
            var top = padTop + row * lineHeight;
            var baseline = top + (lineHeight - (ascent + descent)) / 2 + ascent;
            var lead = switch (placement.textColumn) {
                case 0 -> 0.0;
                case 2 -> widest - line.width;
                default -> (widest - line.width) / 2;
            };
            var left = padX + lead;
            // a column of a vertical cue: the first one at the right of an rl cue, at the left of an lr one
            var columnLeft = padX + (placement.vertical == 1 ? lines.size() - 1 - row : row) * lineHeight;
            for (var glyph : line.glyphs) {
                var x = left + glyph.position;
                if (vertical) {
                    // the glyph stands upright in its cell of the column, as tall as it is wide
                    var cellTop = padTop + lead + glyph.position;
                    x = columnLeft + (lineHeight - glyph.advance) / 2;
                    baseline = cellTop + (glyph.advance - (ascent + descent)) / 2 + ascent;
                    if (glyph.background != StyledText.NO_COLOR) {
                        var target = backgrounds.computeIfAbsent(glyph.background,
                                key -> new Rasterizer(blockWidth, blockHeight));
                        rectangle(target, columnLeft, cellTop, lineHeight, glyph.advance);
                    }
                } else if (glyph.background != StyledText.NO_COLOR) {
                    var target = backgrounds.computeIfAbsent(glyph.background,
                            key -> new Rasterizer(blockWidth, blockHeight));
                    rectangle(target, x, top, glyph.advance, lineHeight);
                }
                var group = groups.computeIfAbsent(glyph.color, key -> new Rasterizer[]{
                        new Rasterizer(blockWidth, blockHeight), new Rasterizer(blockWidth, blockHeight)});
                var target = glyph.bold > 0 ? group[1] : group[0];
                anyBold |= glyph.bold > 0;
                if (glyph.glyph > 0) {
                    var path = glyph.face.path(glyph.glyph);
                    var s = glyph.scale;
                    path.flatten(new double[]{s, glyph.shear * s, x + glyph.offsetX, 0, -s, baseline - glyph.offsetY,
                            0, 0, 1}, TOLERANCE, target);
                }
                var font = glyph.face.font();
                var emScale = glyph.scale * font.unitsPerEm() / em;
                if (vertical) {
                    // the decorations of horizontal text do not apply to a column
                    continue;
                }
                if ((glyph.style & StyledText.UNDERLINE) != 0) {
                    var thickness = Math.max(1, font.underlineThickness() > 0 ? font.underlineThickness() * glyph.scale
                            : UNDERLINE_THICKNESS * em * emScale);
                    var offset = font.underlinePosition() != 0 ? -font.underlinePosition() * glyph.scale
                            : 0.1 * em * emScale;
                    rectangle(target, x, baseline + offset, glyph.advance, thickness);
                }
                if ((glyph.style & StyledText.STRIKEOUT) != 0) {
                    var strike = font.strikeout();
                    var thickness = Math.max(1, strike != null ? strike[1] * glyph.scale
                            : UNDERLINE_THICKNESS * em * emScale);
                    var position = strike != null ? strike[0] * glyph.scale : 0.25 * em * emScale;
                    rectangle(target, x, baseline - position - thickness / 2, glyph.advance, thickness);
                }
            }
        }
        var masks = new ArrayList<byte[]>();
        var colors = new ArrayList<Integer>();
        var union = new byte[blockWidth * blockHeight];
        for (var entry : groups.entrySet()) {
            var mask = entry.getValue()[0].fill();
            if (anyBold) {
                var thickened = dilate(entry.getValue()[1].fill(), blockWidth, blockHeight, bold);
                for (var index = 0; index < mask.length; index++) {
                    mask[index] = (byte) Math.max(mask[index] & 0xFF, thickened[index] & 0xFF);
                }
            }
            for (var index = 0; index < mask.length; index++) {
                union[index] = (byte) Math.max(union[index] & 0xFF, mask[index] & 0xFF);
            }
            masks.add(mask);
            colors.add(entry.getKey());
        }
        var border = outline > 0 ? dilate(union, blockWidth, blockHeight, outline) : null;
        var picture = RgbaPicture.allocate(blockWidth, blockHeight, true);
        for (var entry : backgrounds.entrySet()) {
            paint(picture, entry.getValue().fill(), (int) (long) entry.getKey());
        }
        if (border != null) {
            paint(picture, border, style.outlineColor());
        }
        for (var index = 0; index < masks.size(); index++) {
            paint(picture, masks.get(index), colors.get(index));
        }
        var marginX = style.marginX() * width;
        var marginY = style.marginY() * height;
        if (vertical) {
            var columns = linesHeight;
            var x = placement.columnsX(width, marginX, columns, lineHeight) - padX;
            var y = placement.columnY(height, marginY, widest) - padTop;
            var bitmap = new SubtitleBitmap(picture, (int) Math.round(x), (int) Math.round(y));
            var margin = (int) Math.ceil(outline) + 1;
            // vertical cues are not stacked
            return new Drawn(bitmap, 1, Math.max(0, blockHeight - 2 * margin), null, widest);
        }
        var x = placement.blockX(width, marginX, widest, blockWidth, padX);
        double y;
        if (!Double.isNaN(placement.anchorY)) {
            var anchor = placement.anchorY * height;
            y = switch (placement.row) {
                case 0 -> anchor - linesHeight - padTop;
                case 1 -> anchor - linesHeight / 2 - padTop;
                default -> anchor - padTop;
            };
        } else if (placement.linePercent >= 0) {
            var anchor = placement.linePercent / 100 * height;
            y = switch (placement.lineAlign) {
                case 1 -> anchor - linesHeight / 2 - padTop;
                case 2 -> anchor - linesHeight - padTop;
                default -> anchor - padTop;
            };
        } else if (placement.lineNumber != Integer.MIN_VALUE) {
            y = placement.lineNumber >= 0 ? placement.lineNumber * lineHeight - padTop
                    : height + (placement.lineNumber + 1) * lineHeight - linesHeight - padTop;
        } else {
            y = switch (placement.row) {
                case 0 -> height - marginY - linesHeight - padTop;
                case 2 -> marginY - padTop;
                default -> (height - linesHeight) / 2.0 - padTop;
            };
        }
        var bitmap = new SubtitleBitmap(picture, (int) Math.round(x), (int) Math.round(y));
        var stackRow = placement.stackRow(y + padTop + linesHeight / 2, height);
        var margin = (int) Math.ceil(outline) + 1;
        return new Drawn(bitmap, stackRow, Math.max(0, blockHeight - 2 * margin), region, linesHeight);
    }

    /**
     * Shapes styled runs and breaks them into lines.
     *
     * @param runs the styled runs
     * @param fonts the fonts the glyphs are taken from, in fallback order
     * @param style the style of the cue
     * @param em the em size in pixels
     * @param height the picture height
     * @param maxWidth the widest a line may be, in pixels
     * @return the lines, at least one, their glyphs in visual order with pen positions
     */
    private static List<Line> layout(List<StyledText.Run> runs, FontSet fonts, SubtitleStyle style, double em,
                                     int height, double maxWidth) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        // the characters with the run of each, split into paragraphs at line feeds
        var text = new StringBuilder();
        var runOf = new ArrayList<Integer>();
        for (var index = 0; index < runs.size(); index++) {
            var run = runs.get(index);
            for (var offset = 0; offset < run.text().length(); ) {
                var codePoint = run.text().codePointAt(offset);
                offset += Character.charCount(codePoint);
                if (codePoint == '\r' || codePoint == '\t') {
                    codePoint = ' ';
                }
                if (codePoint != '\n' && Character.getType(codePoint) == Character.CONTROL) {
                    continue;
                }
                text.appendCodePoint(codePoint);
                runOf.add(index);
            }
        }
        var codePoints = text.codePoints().toArray();
        var lines = new ArrayList<Line>();
        var start = 0;
        for (var index = 0; index <= codePoints.length; index++) {
            if (index == codePoints.length || codePoints[index] == '\n') {
                paragraph(codePoints, start, index, runOf, runs, fonts, style, em, height, maxWidth, lines);
                start = index + 1;
            }
        }
        return lines;
    }

    private static void paragraph(int[] codePoints, int start, int end, List<Integer> runOf, List<StyledText.Run> runs,
                                  FontSet fonts, SubtitleStyle style, double em, int height, double maxWidth,
                                  List<Line> lines) throws MediaException.Malformed, MediaException.LimitExceeded {
        var count = end - start;
        if (count == 0) {
            lines.add(new Line());
            return;
        }
        var paragraph = new String(codePoints, start, count);
        var bidi = new Bidi(paragraph, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT);
        var levels = new int[count];
        var charIndex = 0;
        for (var index = 0; index < count; index++) {
            levels[index] = bidi.getLevelAt(charIndex);
            charIndex += Character.charCount(codePoints[start + index]);
        }
        var baseLevel = bidi.getBaseLevel();
        // the face, script and format of each character
        var faces = new FontFace[count];
        var scripts = new Character.UnicodeScript[count];
        Character.UnicodeScript last = null;
        for (var index = 0; index < count; index++) {
            var codePoint = codePoints[start + index];
            var run = runs.get(runOf.get(start + index));
            var bold = (run.style() & StyledText.BOLD) != 0;
            var italic = (run.style() & StyledText.ITALIC) != 0;
            faces[index] = fonts.select(run.font(), bold ? 700 : 400, italic, codePoint < 0x20 ? 0 : codePoint);
            var script = Character.UnicodeScript.of(codePoint);
            if (script == Character.UnicodeScript.COMMON || script == Character.UnicodeScript.INHERITED) {
                script = last == null ? Character.UnicodeScript.LATIN : last;
            } else {
                last = script;
            }
            scripts[index] = script;
        }
        var glyphs = new ArrayList<Glyph>();
        for (var index = 0; index < count; ) {
            var runIndex = runOf.get(start + index);
            var next = index + 1;
            while (next < count && runOf.get(start + next).equals(runIndex) && faces[next] == faces[index]
                    && scripts[next] == scripts[index] && levels[next] == levels[index]) {
                next++;
            }
            shapeRun(codePoints, start, index, next, runs.get(runIndex), faces[index], scripts[index],
                    (levels[index] & 1) != 0, levels[index], style, em, height, glyphs);
            index = next;
        }
        // break opportunities after spaces; a word alone too long breaks where it overflows
        var line = new Line();
        var lineStart = 0;
        var width = 0.0;
        for (var index = 0; index < glyphs.size(); index++) {
            var glyph = glyphs.get(index);
            if (glyph.space && line.glyphs.isEmpty()) {
                continue;
            }
            if (!glyph.space && width + glyph.advance > maxWidth && !line.glyphs.isEmpty()) {
                var lastBreak = -1;
                for (var candidate = line.glyphs.size() - 1; candidate >= 0; candidate--) {
                    if (line.glyphs.get(candidate).space) {
                        lastBreak = candidate;
                        break;
                    }
                }
                var rest = new ArrayList<Glyph>();
                if (lastBreak >= 0) {
                    rest.addAll(line.glyphs.subList(lastBreak + 1, line.glyphs.size()));
                    line.glyphs.subList(lastBreak, line.glyphs.size()).clear();
                }
                lines.add(finish(line, baseLevel));
                line = new Line();
                width = 0;
                for (var moved : rest) {
                    line.glyphs.add(moved);
                    width += moved.advance;
                }
            }
            line.glyphs.add(glyph);
            width += glyph.advance;
        }
        lines.add(finish(line, baseLevel));
    }

    /**
     * Drops the trailing spaces of a line, puts its glyphs in visual order (Unicode Bidirectional
     * Algorithm, rules L1 and L2) and sets their pen positions.
     *
     * @param line the line, in logical order
     * @param baseLevel the paragraph level
     * @return the line
     */
    private static Line finish(Line line, int baseLevel) {
        var glyphs = line.glyphs;
        while (!glyphs.isEmpty() && glyphs.getLast().space) {
            glyphs.removeLast();
        }
        var count = glyphs.size();
        var levels = new int[count];
        for (var index = 0; index < count; index++) {
            levels[index] = glyphs.get(index).level;
        }
        var highest = 0;
        var lowestOdd = Integer.MAX_VALUE;
        for (var level : levels) {
            highest = Math.max(highest, level);
            if ((level & 1) != 0) {
                lowestOdd = Math.min(lowestOdd, level);
            }
        }
        var order = new ArrayList<>(glyphs);
        for (var level = highest; level >= lowestOdd && level > 0; level--) {
            for (var index = 0; index < count; ) {
                if (levels[index] < level) {
                    index++;
                    continue;
                }
                var runEnd = index;
                while (runEnd < count && levels[runEnd] >= level) {
                    runEnd++;
                }
                for (var low = index; low < runEnd - 1 - (low - index); low++) {
                    var high = runEnd - 1 - (low - index);
                    var t = order.get(low);
                    order.set(low, order.get(high));
                    order.set(high, t);
                    var l = levels[low];
                    levels[low] = levels[high];
                    levels[high] = l;
                }
                index = runEnd;
            }
        }
        var result = new Line();
        var pen = 0.0;
        for (var glyph : order) {
            glyph.position = pen;
            pen += glyph.advance;
            result.glyphs.add(glyph);
        }
        result.width = pen;
        return result;
    }

    private static void shapeRun(int[] codePoints, int paragraphStart, int start, int end, StyledText.Run run,
                                 FontFace face, Character.UnicodeScript script, boolean rightToLeft, int level,
                                 SubtitleStyle style, double em, int height, List<Glyph> out)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        var font = face.font();
        var runEm = Double.isNaN(run.size()) || !(run.size() > 0) ? em
                : Math.min(4.0 * em, run.size() / StyledText.REFERENCE_HEIGHT * height);
        var scale = runEm / font.unitsPerEm();
        var bold = (run.style() & StyledText.BOLD) != 0 && font.weight() < BOLD_WEIGHT
                ? Math.max(0.5, BOLD_RADIUS * runEm) : 0;
        var shear = (run.style() & StyledText.ITALIC) != 0 && !font.isItalic() ? ITALIC_SHEAR : 0;
        var color = run.color() == StyledText.NO_COLOR ? style.color() : (int) run.color();
        var characters = Arrays.copyOfRange(codePoints, paragraphStart + start, paragraphStart + end);
        for (var index = 0; index < characters.length; index++) {
            if (characters[index] == 0xA0 && font.glyph(0xA0) == 0) {
                characters[index] = ' ';
            }
        }
        var buffer = Shaper.shape(font, face.layout(), characters, start, script, rightToLeft, true, true,
                font::advance);
        var glyphs = new ArrayList<Glyph>(buffer.length());
        for (var index = 0; index < buffer.length(); index++) {
            var glyph = new Glyph();
            glyph.face = face;
            glyph.glyph = buffer.glyph(index);
            glyph.style = run.style();
            glyph.color = color;
            glyph.background = run.background();
            var opacity = StyledText.opacity(run.style());
            if (opacity < 1) {
                glyph.color = scaleAlpha(color, opacity);
                if (glyph.background != StyledText.NO_COLOR) {
                    glyph.background = scaleAlpha((int) glyph.background, opacity) & 0xFFFFFFFFL;
                }
            }
            if ((run.style() & StyledText.HIDDEN) != 0) {
                // hidden text keeps its advance but draws nothing
                glyph.glyph = 0;
                glyph.style &= ~(StyledText.UNDERLINE | StyledText.STRIKEOUT);
                glyph.background = StyledText.NO_COLOR;
            }
            glyph.scale = scale;
            glyph.bold = bold;
            glyph.shear = shear;
            glyph.advance = buffer.xAdvance(index) * scale + (bold > 0 && buffer.xAdvance(index) > 0 ? 2 * bold : 0);
            glyph.offsetX = buffer.xOffset(index) * scale;
            glyph.offsetY = buffer.yOffset(index) * scale;
            glyph.cluster = buffer.cluster(index);
            var character = codePoints[paragraphStart + glyph.cluster];
            glyph.space = character == ' ' || character == 0x3000 || character == 0x1680
                    || character >= 0x2000 && character <= 0x200A && character != 0x2007;
            glyph.level = level;
            if (OpenTypeLayout.isDefaultIgnorable(character)) {
                glyph.glyph = 0;
                glyph.advance = 0;
            }
            glyphs.add(glyph);
        }
        out.addAll(glyphs);
    }

    /**
     * {@return a color with its alpha scaled}
     *
     * @param argb the color as {@code 0xAARRGGBB}
     * @param factor the scale, from 0 to 1
     */
    private static int scaleAlpha(int argb, double factor) {
        var alpha = (int) Math.round((argb >>> 24) * factor);
        return alpha << 24 | argb & 0xFFFFFF;
    }

    /**
     * Paints a color through a coverage mask over a picture.
     *
     * @param picture the picture, with straight alpha
     * @param mask the coverage, the picture's size
     * @param argb the color
     */
    private static void paint(RgbaPicture picture, byte[] mask, int argb) {
        var pixels = picture.pixels();
        var stride = picture.stride();
        var width = picture.width();
        var colorAlpha = (argb >>> 24) / 255.0;
        for (var y = 0; y < picture.height(); y++) {
            for (var x = 0; x < width; x++) {
                var coverage = mask[y * width + x] & 0xFF;
                if (coverage == 0) {
                    continue;
                }
                var alpha = coverage / 255.0 * colorAlpha;
                if (alpha <= 0) {
                    continue;
                }
                var index = y * stride + 4 * x;
                var under = (pixels[index + 3] & 0xFF) / 255.0 * (1 - alpha);
                var total = alpha + under;
                for (var channel = 0; channel < 3; channel++) {
                    var shift = 16 - 8 * channel;
                    var value = (((argb >>> shift) & 0xFF) * alpha + (pixels[index + channel] & 0xFF) * under) / total;
                    pixels[index + channel] = (byte) Math.round(value);
                }
                pixels[index + 3] = (byte) Math.round(total * 255);
            }
        }
    }

    /**
     * Adds a rectangle to a rasterizer.
     *
     * @param target the rasterizer
     * @param x the left edge
     * @param y the top edge
     * @param width the width in pixels
     * @param height the height in pixels
     */
    private static void rectangle(Rasterizer target, double x, double y, double width, double height) {
        target.line(x, y, x + width, y);
        target.line(x + width, y, x + width, y + height);
        target.line(x + width, y + height, x, y + height);
        target.line(x, y + height, x, y);
    }

    /**
     * Grows a coverage mask by a radius: a pixel {@code d} pixels from the nearest pixel at least half
     * covered (center to center) takes the coverage {@code radius + 1 - d}, clamped to 0 to 1, or its own
     * when that is more; the cost does not depend on the radius.
     *
     * @param mask the coverage
     * @param width the mask width
     * @param height the mask height
     * @param radius the radius in pixels, positive
     * @return the grown coverage
     */
    private static byte[] dilate(byte[] mask, int width, int height, double radius) {
        var infinite = (double) width * width + (double) height * height + 1;
        var distances = new double[mask.length];
        for (var index = 0; index < mask.length; index++) {
            distances[index] = (mask[index] & 0xFF) >= 128 ? 0 : infinite;
        }
        var size = Math.max(width, height);
        var line = new double[size];
        var result = new double[size];
        var vertices = new int[size];
        var bounds = new double[size + 1];
        for (var x = 0; x < width; x++) {
            for (var y = 0; y < height; y++) {
                line[y] = distances[y * width + x];
            }
            transform(line, height, result, vertices, bounds, infinite);
            for (var y = 0; y < height; y++) {
                distances[y * width + x] = result[y];
            }
        }
        for (var y = 0; y < height; y++) {
            System.arraycopy(distances, y * width, line, 0, width);
            transform(line, width, result, vertices, bounds, infinite);
            System.arraycopy(result, 0, distances, y * width, width);
        }
        var out = new byte[mask.length];
        for (var index = 0; index < mask.length; index++) {
            var weight = Math.clamp(radius + 1 - Math.sqrt(distances[index]), 0, 1);
            out[index] = (byte) Math.max(mask[index] & 0xFF, (int) Math.round(weight * 255));
        }
        return out;
    }

    /**
     * Computes the one-dimensional squared Euclidean distance transform of a sampled function, the lower
     * envelope of the parabolas rooted at its samples (Felzenszwalb and Huttenlocher, "Distance
     * Transforms of Sampled Functions", 2012).
     *
     * @param f the squared distances along the line
     * @param n the number of samples
     * @param out receives the transformed squared distances
     * @param vertices scratch for the parabola roots, at least {@code n} long
     * @param bounds scratch for the envelope boundaries, at least {@code n + 1} long
     * @param infinite the value of an unreached sample
     */
    private static void transform(double[] f, int n, double[] out, int[] vertices, double[] bounds, double infinite) {
        var k = -1;
        for (var q = 0; q < n; q++) {
            if (f[q] >= infinite) {
                continue;
            }
            if (k < 0) {
                k = 0;
                vertices[0] = q;
                bounds[0] = Double.NEGATIVE_INFINITY;
                bounds[1] = Double.POSITIVE_INFINITY;
                continue;
            }
            var s = ((f[q] + (double) q * q) - (f[vertices[k]] + (double) vertices[k] * vertices[k]))
                    / (2.0 * q - 2.0 * vertices[k]);
            while (s <= bounds[k]) {
                k--;
                s = ((f[q] + (double) q * q) - (f[vertices[k]] + (double) vertices[k] * vertices[k]))
                        / (2.0 * q - 2.0 * vertices[k]);
            }
            k++;
            vertices[k] = q;
            bounds[k] = s;
            bounds[k + 1] = Double.POSITIVE_INFINITY;
        }
        if (k < 0) {
            for (var q = 0; q < n; q++) {
                out[q] = infinite;
            }
            return;
        }
        var j = 0;
        for (var q = 0; q < n; q++) {
            while (bounds[j + 1] < q) {
                j++;
            }
            var d = q - vertices[j];
            out[q] = (double) d * d + f[vertices[j]];
        }
    }

    /**
     * Holds where a cue goes.
     */
    private static final class Placement {
        /**
         * The column of the block: 0 left, 1 center, 2 right.
         */
        private int column;

        /**
         * The alignment of the lines within the block: 0 left, 1 center, 2 right.
         */
        private int textColumn;

        /**
         * The row: 0 bottom, 1 middle, 2 top.
         */
        private int row;

        /**
         * The WebVTT line as a percentage, or {@code -1}.
         */
        private double linePercent = -1;

        /**
         * The WebVTT line alignment of a percentage line: 0 start, 1 center, 2 end.
         */
        private int lineAlign;

        /**
         * The WebVTT line number, or {@link Integer#MIN_VALUE}.
         */
        private int lineNumber = Integer.MIN_VALUE;

        /**
         * The WebVTT position as a percentage, or {@code NaN} for auto.
         */
        private double position = Double.NaN;

        /**
         * The WebVTT position alignment: 0 line-left, 1 center, 2 line-right, or -1 for auto.
         */
        private int positionAlign = -1;

        /**
         * The WebVTT size as a percentage, 100 by default.
         */
        private double size = 100;

        /**
         * The WebVTT writing direction: 0 horizontal, 1 vertical growing to the left ({@code rl}), 2 vertical growing
         * to the right ({@code lr}).
         */
        private int vertical;

        /**
         * The anchor of a region placement, as fractions of the picture, or {@code NaN}.
         */
        private double anchorX = Double.NaN;
        private double anchorY = Double.NaN;

        /**
         * Whether the cue has WebVTT settings that place its box horizontally.
         */
        private boolean webVtt;

        Placement(int alignment) {
            this.column = (alignment - 1) % 3;
            this.textColumn = column;
            this.row = (alignment - 1) / 3;
        }

        /**
         * Applies the settings of a WebVTT cue (W3C WebVTT, "parse the WebVTT cue settings" and "apply
         * WebVTT cue settings").
         *
         * @param settings the cue settings list
         */
        void webVtt(String settings) {
            for (var setting : settings.strip().split("[ \t\n\f\r]+")) {
                var colon = setting.indexOf(':');
                if (colon <= 0 || colon == setting.length() - 1) {
                    continue;
                }
                var name = setting.substring(0, colon);
                var value = setting.substring(colon + 1);
                var comma = value.indexOf(',');
                var number = comma >= 0 ? value.substring(0, comma) : value;
                var alignValue = comma >= 0 ? value.substring(comma + 1) : "";
                switch (name) {
                    case "align" -> {
                        var parsed = switch (value) {
                            case "start", "left" -> 0;
                            case "center", "middle" -> 1;
                            case "end", "right" -> 2;
                            default -> -1;
                        };
                        if (parsed >= 0) {
                            column = parsed;
                            textColumn = parsed;
                            webVtt = true;
                        }
                    }
                    case "line" -> {
                        try {
                            if (number.endsWith("%")) {
                                var percent = Double.parseDouble(number.substring(0, number.length() - 1));
                                if (percent >= 0 && percent <= 100) {
                                    linePercent = percent;
                                    lineNumber = Integer.MIN_VALUE;
                                }
                            } else if (number.matches("-?[0-9]+(\\.[0-9]+)?")) {
                                lineNumber = (int) Double.parseDouble(number);
                                linePercent = -1;
                            }
                        } catch (NumberFormatException ignored) {
                            // a malformed setting is ignored, as WebVTT parsers ignore it
                        }
                        lineAlign = switch (alignValue) {
                            case "center" -> 1;
                            case "end" -> 2;
                            default -> 0;
                        };
                    }
                    case "position" -> {
                        if (number.endsWith("%")) {
                            try {
                                var percent = Double.parseDouble(number.substring(0, number.length() - 1));
                                if (percent >= 0 && percent <= 100) {
                                    position = percent;
                                    webVtt = true;
                                }
                            } catch (NumberFormatException ignored) {
                                // ignored as above
                            }
                        }
                        positionAlign = switch (alignValue) {
                            case "line-left" -> 0;
                            case "center" -> 1;
                            case "line-right" -> 2;
                            default -> positionAlign;
                        };
                    }
                    case "vertical" -> vertical = switch (value) {
                        case "rl" -> 1;
                        case "lr" -> 2;
                        default -> vertical;
                    };
                    case "size" -> {
                        if (number.endsWith("%")) {
                            try {
                                var percent = Double.parseDouble(number.substring(0, number.length() - 1));
                                if (percent >= 0 && percent <= 100) {
                                    size = percent;
                                    webVtt = true;
                                }
                            } catch (NumberFormatException ignored) {
                                // ignored as above
                            }
                        }
                    }
                    default -> {
                    }
                }
            }
        }

        /**
         * {@return the computed WebVTT position, in percent}
         */
        private double computedPosition() {
            if (!Double.isNaN(position)) {
                return position;
            }
            return switch (textColumn) {
                case 0 -> 0;
                case 2 -> 100;
                default -> 50;
            };
        }

        /**
         * {@return the computed WebVTT position alignment: 0 line-left, 1 center, 2 line-right}
         */
        private int computedPositionAlign() {
            return positionAlign >= 0 ? positionAlign : textColumn;
        }

        /**
         * {@return the width of the cue box, in pixels}
         *
         * @param width the picture width
         * @param marginX the style's margin, as a fraction of the width
         */
        double boxWidth(int width, double marginX) {
            var available = width * (1 - 2 * marginX);
            if (!webVtt) {
                return available;
            }
            var maximum = switch (computedPositionAlign()) {
                case 0 -> 100 - computedPosition();
                case 2 -> computedPosition();
                default -> computedPosition() <= 50 ? computedPosition() * 2 : (100 - computedPosition()) * 2;
            };
            return Math.min(available, Math.min(size, maximum) / 100 * width);
        }

        /**
         * {@return the left edge of the drawn block}
         */
        double blockX(int width, double marginX, double widest, int blockWidth, int padX) {
            if (!Double.isNaN(anchorX)) {
                var anchor = anchorX * width;
                return switch (column) {
                    case 0 -> anchor - padX;
                    case 2 -> anchor - widest - padX;
                    default -> anchor - widest / 2 - padX;
                };
            }
            if (webVtt) {
                var box = boxWidth(width, 0);
                var position = computedPosition() / 100 * width;
                var boxLeft = switch (computedPositionAlign()) {
                    case 0 -> position;
                    case 2 -> position - box;
                    default -> position - box / 2;
                };
                // the lines are aligned within the box as the text alignment says
                var inBox = switch (textColumn) {
                    case 0 -> 0.0;
                    case 2 -> box - widest;
                    default -> (box - widest) / 2;
                };
                var left = Math.clamp(boxLeft + inBox, marginX, Math.max(marginX, width - marginX - widest));
                return left - padX;
            }
            return switch (column) {
                case 0 -> marginX - padX;
                case 2 -> width - marginX - blockWidth + padX;
                default -> (width - blockWidth) / 2.0;
            };
        }

        /**
         * {@return the longest a column of a vertical cue may be: the height between the margins, or the size of the
         * cue's box when it sets one}
         *
         * @param height the picture height
         * @param marginY the vertical margin, as a fraction of the height
         */
        double columnLength(int height, double marginY) {
            var available = height * (1 - 2 * marginY);
            var maximum = switch (computedPositionAlign()) {
                case 0 -> 100 - computedPosition();
                case 2 -> computedPosition();
                default -> computedPosition() <= 50 ? computedPosition() * 2 : (100 - computedPosition()) * 2;
            };
            return Math.min(available, Math.min(size, maximum) / 100 * height);
        }

        /**
         * {@return the left edge of the columns of a vertical cue: at the right edge of the picture for {@code rl}
         * and at its left for {@code lr}, or where the {@code line} setting places the first column}
         *
         * @param width the picture width
         * @param marginX the horizontal margin, in pixels
         * @param columns the width of the columns
         * @param columnWidth the width of one column
         */
        double columnsX(int width, double marginX, double columns, double columnWidth) {
            double left;
            if (linePercent >= 0) {
                var anchor = linePercent / 100 * width;
                left = switch (lineAlign) {
                    case 1 -> anchor - columns / 2;
                    case 2 -> vertical == 1 ? anchor : anchor - columns;
                    default -> vertical == 1 ? anchor - columns : anchor;
                };
            } else if (lineNumber != Integer.MIN_VALUE) {
                var offset = (lineNumber >= 0 ? lineNumber : -lineNumber - 1) * columnWidth;
                var fromRight = (vertical == 1) == (lineNumber >= 0);
                left = fromRight ? width - offset - columns : offset;
            } else {
                left = vertical == 1 ? width - marginX - columns : marginX;
            }
            return Math.clamp(left, 0, Math.max(0, width - columns));
        }

        /**
         * {@return the top edge of the columns of a vertical cue: the box the {@code position}, its alignment and the
         * size place along the height, the columns aligned in it as the text alignment says}
         *
         * @param height the picture height
         * @param marginY the vertical margin, in pixels
         * @param longest the length of the longest column
         */
        double columnY(int height, double marginY, double longest) {
            var box = columnLength(height, 0);
            var position = computedPosition() / 100 * height;
            var boxTop = switch (computedPositionAlign()) {
                case 0 -> position;
                case 2 -> position - box;
                default -> position - box / 2;
            };
            var inBox = switch (textColumn) {
                case 0 -> 0.0;
                case 2 -> box - longest;
                default -> (box - longest) / 2;
            };
            return Math.clamp(boxTop + inBox, marginY, Math.max(marginY, height - marginY - longest));
        }

        /**
         * {@return the row a drawn cue is stacked in}
         *
         * @param center the vertical center of its text
         * @param height the picture height
         */
        int stackRow(double center, int height) {
            if (linePercent >= 0 || lineNumber != Integer.MIN_VALUE || !Double.isNaN(anchorY)) {
                return center < height / 3.0 ? 2 : center > 2 * height / 3.0 ? 0 : 1;
            }
            return row;
        }
    }
}
