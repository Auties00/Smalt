package com.github.auties00.smalt.internal.subtitle.render;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.internal.font.GlyphPath;
import com.github.auties00.smalt.internal.font.OpenTypeLayout;
import com.github.auties00.smalt.internal.font.Shaper;
import com.github.auties00.smalt.subtitle.SubtitleBitmap;

import java.text.Bidi;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/*
 * Ports the event rendering of libass 0.17.4 (ISC License, Copyright (C) 2006-2016 libass contributors):
 * ass_render.c (parse_events, split_style_runs, retrieve_glyphs, preliminary_layout, wrap_lines_naive,
 * wrap_lines_rebalance, trim_whitespace, measure_text, wrap_lines_measure, reorder_text, align_lines,
 * compute_string_bbox, apply_baseline_shear, get_base_point, calc_transform_matrix,
 * calculate_rotation_params, get_bitmap_glyph, render_and_combine_glyphs, ass_composite_construct,
 * render_text, render_glyph, blend_vector_clip, ass_render_event, fix_collisions, ass_render_frame),
 * ass_parse.c (ass_parse_tags, ass_apply_transition_effects, ass_process_karaoke_effects,
 * ass_get_next_char, ass_event_has_hard_overrides), ass_shaper.c (run finding, bidi paragraphs and
 * reordering) and ass_font.c (glyph decorations, synthetic bold and italic). Text shaping, glyph outlines,
 * rasterization, strokes and blurs are Smalt's own (internal.font, Coverage, Stroker).
 */

/**
 * Renders ASS and SSA events into pictures, as libass renders them for a frame whose storage size is
 * the frame size (as FFmpeg's {@code subtitles} and {@code ass} filters set it).
 *
 * <p>Every override tag is applied: {@code \b} (with weights), {@code \i}, <code>&#92;u</code>, {@code \s},
 * {@code \bord}, {@code \xbord}, {@code \ybord}, {@code \shad}, {@code \xshad}, {@code \yshad},
 * {@code \be}, {@code \blur}, {@code \fn}, {@code \fs} (absolute and relative), {@code \fscx},
 * {@code \fscy}, {@code \fsc}, {@code \fsp}, {@code \frx}, {@code \fry}, {@code \frz}, {@code \fr},
 * {@code \fax}, {@code \fay}, {@code \fe}, {@code \c} and {@code \1c} to {@code \4c}, {@code \alpha} and
 * {@code \1a} to {@code \4a}, {@code \an}, {@code \a}, {@code \k}, {@code \K}, {@code \kf}, {@code \ko},
 * {@code \kt}, {@code \q}, {@code \r}, {@code \pos}, {@code \move}, {@code \org}, {@code \fad},
 * {@code \fade}, {@code \t} (with times and acceleration), {@code \clip} and {@code \iclip} (rectangles
 * and drawings), {@code \p} and {@code \pbo}; the event effects {@code Banner}, {@code Scroll up} and
 * {@code Scroll down}; the border styles 1 (outline and shadow), 3 (opaque boxes) and 4 (a background
 * box); wrap styles 0 to 3; collision avoidance of unpositioned events within a layer, events keeping
 * where they were first placed; and layers.
 *
 * <p>A vertical font ({@code \fn@Name}) is shaped with the vertical alternates ({@code vert} and
 * {@code vkna}); the glyphs of the characters from U+02F1 on are turned a quarter counter-clockwise about
 * the vertical origin libass uses (the vertical advance and the typographic descender) and advance by
 * their vertical metrics ({@code vmtx}, or, without them, the typographic ascender and descender span
 * FreeType synthesizes), the other glyphs staying upright with their horizontal advances.
 *
 * <p>An instance keeps the placement of the events it has drawn, so it is not thread-safe.
 */
public final class AssRenderer {
    private static final int EVENT_POSITIONED = 1;
    private static final int EVENT_HSCROLL = 2;
    private static final int EVENT_VSCROLL = 4;

    private static final int EF_NONE = 0;
    private static final int EF_KARAOKE = 1;
    private static final int EF_KARAOKE_KF = 2;
    private static final int EF_KARAOKE_KO = 3;

    private static final int DECO_UNDERLINE = 1;
    private static final int DECO_STRIKETHROUGH = 2;
    private static final int DECO_ROTATE = 4;

    private static final int FILTER_BORDER_STYLE_3 = 1;
    private static final int FILTER_NONZERO_BORDER = 2;
    private static final int FILTER_NONZERO_SHADOW = 4;
    private static final int FILTER_FILL_IN_SHADOW = 8;
    private static final int FILTER_FILL_IN_BORDER = 16;

    private static final int SCROLL_LR = 0;
    private static final int SCROLL_RL = 1;
    private static final int SCROLL_TB = 2;
    private static final int SCROLL_BT = 3;

    /**
     * The first character a vertical ({@code @}) font draws rotated.
     */
    private static final int VERTICAL_LOWER_BOUND = 0x02F1;

    private static final int MAX_BE = 127;
    private static final double BLUR_MAX_RADIUS = 100;

    /**
     * The most glyphs an event may have.
     */
    private static final int MAX_GLYPHS = 1 << 16;

    /**
     * The largest distance between a curve and its lines, in pixels.
     */
    private static final double TOLERANCE = 0.1;

    private final AssTrack track;
    private final FontSet fonts;
    private final MediaLimits limits;
    private final Map<Object, int[]> placed = new HashMap<>();

    /**
     * Whether each glyph of a vertical ({@code @}) face advances by its vertical metrics: decided the first
     * time the glyph is reached, by whether a character from U+02F1 on (drawn turned) mapped to it, as
     * libass caches the metrics of a glyph when it first maps a character to it or first measures it.
     */
    private final Map<FontFace, Map<Integer, Boolean>> verticalMetrics = new HashMap<>();
    private int placedWidth;
    private int placedHeight;

    /**
     * Constructs a renderer.
     *
     * @param header the script header, or empty
     * @param fonts the fonts the events may name and fall back to
     * @param limits the bounds of the masks and outlines drawn
     */
    public AssRenderer(String header, FontSet fonts, MediaLimits limits) {
        this.track = AssTrack.parse(header);
        this.fonts = fonts;
        this.limits = limits;
    }

    /**
     * {@return the Y'CbCr matrix and range the script's colors are converted to video with (its
     * {@code YCbCr Matrix}), or {@code null} when they are drawn as written ({@code None})}
     */
    public ColorInfo colorMatrix() {
        return track.colorMatrix;
    }

    /**
     * {@return the script width}
     */
    public int playResX() {
        return track.playResX;
    }

    /**
     * {@return the script height}
     */
    public int playResY() {
        return track.playResY;
    }

    /**
     * Returns whether an event can draw differently at different times while it is shown.
     *
     * @param event the event to inspect
     * @return whether it moves, fades, transforms, scrolls or has karaoke
     */
    public static boolean isAnimated(AssEvent event) {
        if (!event.effect().isBlank()) {
            return true;
        }
        var text = event.text();
        for (var index = text.indexOf('\\'); index >= 0; index = text.indexOf('\\', index + 1)) {
            var rest = text.substring(index + 1).stripLeading();
            if (rest.startsWith("t(") || rest.startsWith("t ") || rest.startsWith("move") || rest.startsWith("fad")
                    || rest.startsWith("k") || rest.startsWith("K")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Renders the events shown at a time.
     *
     * @param events the events, shown or not
     * @param now the time in milliseconds
     * @param width the frame width, positive
     * @param height the frame height, positive
     * @return a picture per drawn event, in drawing order
     */
    public List<SubtitleBitmap> render(List<AssEvent> events, long now, int width, int height)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        if (width != placedWidth || height != placedHeight) {
            placed.clear();
            placedWidth = width;
            placedHeight = height;
        }
        var rendered = new ArrayList<EventImages>();
        for (var event : events) {
            if (event.start() <= now && now < event.start() + event.duration()) {
                var images = new EventRenderer(event, now, width, height).render();
                if (images != null) {
                    rendered.add(images);
                }
            }
        }
        rendered.sort(Comparator.<EventImages>comparingInt(images -> images.event.layer())
                .thenComparingLong(images -> images.event.readOrder()));
        var start = 0;
        for (var index = 1; index <= rendered.size(); index++) {
            if (index == rendered.size() || rendered.get(index).event.layer() != rendered.get(start).event.layer()) {
                fixCollisions(rendered.subList(start, index), height);
                start = index;
            }
        }
        var result = new ArrayList<SubtitleBitmap>();
        for (var images : rendered) {
            var bitmap = images.compose(width, height);
            if (bitmap != null) {
                result.add(bitmap);
            }
        }
        return result;
    }

    /**
     * Forgets the placement of events no longer shown, keeping memory bounded across a long track.
     *
     * @param shown the keys of the events still shown or to come
     */
    public void retain(java.util.Set<Object> shown) {
        placed.keySet().retainAll(shown);
    }

    private void fixCollisions(List<EventImages> images, int height) {
        var used = new ArrayList<int[]>();
        for (var image : images) {
            if (!image.detectCollisions || image.height == 0 || image.width == 0) {
                continue;
            }
            var fixed = placed.get(image.event.key());
            if (fixed == null) {
                continue;
            }
            var rect = new int[]{fixed[0], fixed[0] + fixed[1], fixed[2], fixed[2] + fixed[3]};
            var keep = fixed[1] == image.height;
            for (var other : used) {
                keep &= !overlap(rect, other);
            }
            if (keep) {
                used.add(rect);
                image.shift(fixed[0] - image.top, height);
            } else {
                placed.remove(image.event.key());
            }
        }
        used.sort(Comparator.comparingInt(rect -> rect[0]));
        for (var image : images) {
            if (!image.detectCollisions || image.height == 0 || image.width == 0
                    || placed.containsKey(image.event.key())) {
                continue;
            }
            var rect = new int[]{image.top, image.top + image.height, image.left, image.left + image.width};
            var shift = fit(rect, used, image.shiftDirection);
            if (shift != 0) {
                image.shift(shift, height);
            }
            placed.put(image.event.key(), new int[]{image.top, image.height, image.left, image.width});
        }
    }

    private static boolean overlap(int[] a, int[] b) {
        return !(a[0] >= b[1] || b[0] >= a[1] || a[2] >= b[3] || b[2] >= a[3]);
    }

    private static int fit(int[] rect, List<int[]> fixed, int direction) {
        var shift = 0;
        if (direction == 1) {
            for (var other : fixed) {
                if (rect[1] + shift <= other[0] || rect[0] + shift >= other[1] || rect[3] <= other[2]
                        || rect[2] >= other[3]) {
                    continue;
                }
                shift = other[1] - rect[0];
            }
        } else {
            for (var index = fixed.size() - 1; index >= 0; index--) {
                var other = fixed.get(index);
                if (rect[1] + shift <= other[0] || rect[0] + shift >= other[1] || rect[3] <= other[2]
                        || rect[2] >= other[3]) {
                    continue;
                }
                shift = other[0] - rect[1];
            }
        }
        fixed.add(new int[]{rect[0] + shift, rect[1] + shift, rect[2], rect[3]});
        fixed.sort(Comparator.comparingInt(value -> value[0]));
        return shift;
    }

    /**
     * One image of an event: a mask, its color, and the karaoke split.
     *
     * @param mask the coverage
     * @param color the color left of the split, {@code 0xRRGGBBAA} with the ASS alpha
     * @param color2 the color right of the split
     * @param split the picture column where the second color starts
     */
    private record Image(Coverage mask, int color, int color2, int split) {
    }

    /**
     * The images of one event and its box, which collision avoidance moves.
     */
    private final class EventImages {
        final AssEvent event;
        final List<Image> images = new ArrayList<>();
        int top;
        int left;
        int width;
        int height;
        boolean detectCollisions;
        int shiftDirection;
        int clipX0;
        int clipY0;
        int clipX1;
        int clipY1;
        boolean inverseClip;
        Coverage vectorClip;
        boolean inverseVectorClip;

        EventImages(AssEvent event) {
            this.event = event;
        }

        void shift(int amount, int frameHeight) {
            for (var image : images) {
                image.mask.top += amount;
            }
            top += amount;
            clipY0 += amount;
            clipY1 += amount;
            if (vectorClip != null) {
                vectorClip.top += amount;
            }
            // images moved off the frame are clipped by the frame bounds when composed
        }

        /**
         * Paints the images over each other, into one picture with straight alpha.
         */
        SubtitleBitmap compose(int frameWidth, int frameHeight) {
            int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE;
            for (var image : images) {
                var mask = image.mask;
                x0 = Math.min(x0, mask.left);
                y0 = Math.min(y0, mask.top);
                x1 = Math.max(x1, mask.left + mask.width);
                y1 = Math.max(y1, mask.top + mask.height);
            }
            x0 = Math.max(x0, 0);
            y0 = Math.max(y0, 0);
            x1 = Math.min(x1, frameWidth);
            y1 = Math.min(y1, frameHeight);
            if (!inverseClip) {
                x0 = Math.max(x0, clipX0);
                y0 = Math.max(y0, clipY0);
                x1 = Math.min(x1, clipX1);
                y1 = Math.min(y1, clipY1);
            }
            if (x1 <= x0 || y1 <= y0) {
                return null;
            }
            var w = x1 - x0;
            var h = y1 - y0;
            var red = new float[w * h];
            var green = new float[w * h];
            var blue = new float[w * h];
            var alpha = new float[w * h];
            var any = false;
            for (var image : images) {
                var mask = image.mask;
                var mx0 = Math.max(x0, mask.left);
                var my0 = Math.max(y0, mask.top);
                var mx1 = Math.min(x1, mask.left + mask.width);
                var my1 = Math.min(y1, mask.top + mask.height);
                for (var y = my0; y < my1; y++) {
                    for (var x = mx0; x < mx1; x++) {
                        var coverage = mask.data[(y - mask.top) * mask.width + x - mask.left] & 0xFF;
                        if (coverage == 0) {
                            continue;
                        }
                        if (inverseClip && x >= clipX0 && x < clipX1 && y >= clipY0 && y < clipY1) {
                            continue;
                        }
                        var weight = coverage / 255f;
                        if (vectorClip != null) {
                            var clip = vectorClip.at(x, y) / 255f;
                            weight *= inverseVectorClip ? 1 - clip : clip;
                        }
                        var color = x < image.split ? image.color : image.color2;
                        var opacity = weight * (255 - (color & 0xFF)) / 255f;
                        if (opacity <= 0) {
                            continue;
                        }
                        var at = (y - y0) * w + x - x0;
                        var under = alpha[at] * (1 - opacity);
                        var total = opacity + under;
                        red[at] = ((color >>> 24) * opacity + red[at] * under) / total;
                        green[at] = ((color >>> 16 & 0xFF) * opacity + green[at] * under) / total;
                        blue[at] = ((color >>> 8 & 0xFF) * opacity + blue[at] * under) / total;
                        alpha[at] = total;
                        any = true;
                    }
                }
            }
            if (!any) {
                return null;
            }
            var picture = RgbaPicture.allocate(w, h, true);
            var pixels = picture.pixels();
            var stride = picture.stride();
            for (var y = 0; y < h; y++) {
                for (var x = 0; x < w; x++) {
                    var at = y * w + x;
                    var index = y * stride + 4 * x;
                    if (alpha[at] <= 0) {
                        continue;
                    }
                    pixels[index] = (byte) Math.round(red[at]);
                    pixels[index + 1] = (byte) Math.round(green[at]);
                    pixels[index + 2] = (byte) Math.round(blue[at]);
                    pixels[index + 3] = (byte) Math.round(alpha[at] * 255);
                }
            }
            return new SubtitleBitmap(picture, x0, y0);
        }
    }

    /**
     * One character of an event, and the glyphs shaping gave it.
     */
    private static final class Glyph {
        int symbol;
        boolean skip;
        boolean trimmedWhitespace;
        int linebreak;
        boolean startsNewRun;
        String family;
        int bold;
        int italic;
        boolean vertical;
        FontFace face;
        int glyphIndex;
        Character.UnicodeScript script;
        int shapeRun;
        String drawing;
        int drawingScale;
        double drawingPbo;
        final int[] c = new int[4];
        final int[] alphaBeforeFade = new int[4];
        int effectType;
        int effectTiming;
        int effectSkipTiming;
        boolean resetEffect;
        double fontSize;
        int be;
        double blur;
        double shadowX;
        double shadowY;
        double scaleX;
        double scaleY;
        int borderStyle;
        double borderX;
        double borderY;
        double hspacing;
        double hspacingScaled;
        int flags;
        double frx;
        double fry;
        double frz;
        double fax;
        double fay;
        int fade;
        /**
         * The outline in pixels at the font size, y down, decorations included; {@code null} for none.
         */
        GlyphPath outline;
        double transformScaleX;
        double transformScaleY;
        double transformOffsetX;
        double transformOffsetY;
        double bboxXMin;
        double bboxYMin;
        double bboxXMax;
        double bboxYMax;
        double asc;
        double desc;
        double posX;
        double posY;
        double offsetX;
        double offsetY;
        double advanceX;
        double advanceY;
        double clusterAdvanceX;
        double clusterAdvanceY;
        double shiftX;
        double shiftY;
        Glyph next;
        int level;

        Glyph copy() {
            var copy = new Glyph();
            copy.symbol = symbol;
            copy.family = family;
            copy.bold = bold;
            copy.italic = italic;
            copy.vertical = vertical;
            copy.face = face;
            copy.script = script;
            copy.drawing = drawing;
            copy.drawingScale = drawingScale;
            copy.drawingPbo = drawingPbo;
            System.arraycopy(c, 0, copy.c, 0, 4);
            System.arraycopy(alphaBeforeFade, 0, copy.alphaBeforeFade, 0, 4);
            copy.effectType = effectType;
            copy.effectTiming = effectTiming;
            copy.fontSize = fontSize;
            copy.be = be;
            copy.blur = blur;
            copy.shadowX = shadowX;
            copy.shadowY = shadowY;
            copy.scaleX = scaleX;
            copy.scaleY = scaleY;
            copy.borderStyle = borderStyle;
            copy.borderX = borderX;
            copy.borderY = borderY;
            copy.hspacing = hspacing;
            copy.hspacingScaled = hspacingScaled;
            copy.flags = flags;
            copy.frx = frx;
            copy.fry = fry;
            copy.frz = frz;
            copy.fax = fax;
            copy.fay = fay;
            copy.fade = fade;
            copy.level = level;
            return copy;
        }
    }

    /**
     * Holds the glyphs of one style run once drawn, and the filters applied to them together.
     */
    private static final class Combined {
        final int[] c = new int[4];
        int effectType;
        double effectTiming;
        int flags;
        int be;
        double blurX;
        double blurY;
        double shadowX;
        double shadowY;
        double leftmostX = Double.POSITIVE_INFINITY;
        final List<Coverage> fills = new ArrayList<>();
        final List<Coverage> borders = new ArrayList<>();
        Coverage fill;
        Coverage border;
        Coverage shadow;
    }

    /**
     * Renders one event: the state of libass's {@code RenderContext} for it.
     */
    private final class EventRenderer {
        private final AssEvent event;
        private final long now;
        private final int frameWidth;
        private final int frameHeight;
        private final List<Glyph> glyphs = new ArrayList<>();
        private final List<double[]> lines = new ArrayList<>();

        private AssStyle style;
        private String family;
        private int bold;
        private int italic;
        private double fontSize;
        private final int[] c = new int[4];
        private int flags;
        private int borderStyle;
        private double borderX;
        private double borderY;
        private double scaleX;
        private double scaleY;
        private double hspacing;
        private int be;
        private double blur;
        private double shadowX;
        private double shadowY;
        private double frx;
        private double fry;
        private double frz;
        private double fax;
        private double fay;
        private int fontEncoding;

        private int eventType;
        private int parsedTags;
        private int wrapStyle;
        private double posX;
        private double posY;
        private double orgX;
        private double orgY;
        private boolean haveOrigin;
        private double clipX0;
        private double clipY0;
        private double clipX1;
        private double clipY1;
        private int clipMode;
        private String clipDrawing;
        private int clipDrawingScale;
        private int clipDrawingMode;
        private boolean detectCollisions;
        private int fade;
        private int drawingScale;
        private double pbo;
        private int effectType;
        private int effectTiming;
        private int effectSkipTiming;
        private boolean resetEffect;
        private int alignment;
        private int justify;
        private int scrollDirection;
        private double scrollShift;
        private int scrollY0;
        private int scrollY1;
        private boolean explicit;

        private double screenScaleX;
        private double screenScaleY;
        private double borderScaleX;
        private double borderScaleY;
        private double blurScaleX;
        private double blurScaleY;

        private double textHeight;
        private int borderTop;
        private int borderBottom;
        private int borderXMax;
        private final List<Combined> combined = new ArrayList<>();

        EventRenderer(AssEvent event, long now, int frameWidth, int frameHeight) {
            this.event = event;
            this.now = now;
            this.frameWidth = frameWidth;
            this.frameHeight = frameHeight;
        }

        // ---- context ----

        private void initFontScale() {
            screenScaleX = (double) frameWidth / track.playResX;
            screenScaleY = (double) frameHeight / track.playResY;
            var layoutX = track.layoutResX > 0 && track.layoutResY > 0 ? track.layoutResX : frameWidth;
            var layoutY = track.layoutResX > 0 && track.layoutResY > 0 ? track.layoutResY : frameHeight;
            blurScaleX = (double) frameWidth / layoutX;
            blurScaleY = (double) frameHeight / layoutY;
            if (track.scaledBorderAndShadow) {
                borderScaleX = screenScaleX;
                borderScaleY = screenScaleY;
            } else {
                borderScaleX = blurScaleX;
                borderScaleY = blurScaleY;
            }
        }

        private void resetContext(AssStyle requested) {
            var chosen = requested != null ? requested : track.style(event.style());
            style = chosen;
            initFontScale();
            c[0] = chosen.primary;
            c[1] = chosen.secondary;
            c[2] = chosen.outline;
            c[3] = chosen.back;
            flags = (chosen.underline ? DECO_UNDERLINE : 0) | (chosen.strikeout ? DECO_STRIKETHROUGH : 0);
            fontSize = chosen.fontSize;
            family = chosen.fontName;
            bold = chosen.bold;
            italic = chosen.italic;
            borderStyle = chosen.borderStyle;
            borderX = chosen.outlineWidth;
            borderY = chosen.outlineWidth;
            scaleX = chosen.scaleX;
            scaleY = chosen.scaleY;
            hspacing = chosen.spacing;
            be = 0;
            blur = chosen.blur;
            shadowX = chosen.shadow;
            shadowY = chosen.shadow;
            frx = 0;
            fry = 0;
            frz = chosen.angle;
            fax = 0;
            fay = 0;
            fontEncoding = chosen.encoding;
        }

        private void initContext() {
            parsedTags = 0;
            eventType = 0;
            wrapStyle = track.wrapStyle;
            posX = posY = orgX = orgY = 0;
            haveOrigin = false;
            clipX0 = 0;
            clipY0 = 0;
            clipX1 = track.playResX;
            clipY1 = track.playResY;
            clipMode = 0;
            detectCollisions = true;
            fade = 0;
            drawingScale = 0;
            pbo = 0;
            effectType = EF_NONE;
            effectTiming = 0;
            effectSkipTiming = 0;
            resetEffect = false;
            style = track.style(event.style());
            applyTransitionEffects();
            explicit = eventType != 0 || hasHardOverrides(event.text());
            resetContext(null);
            alignment = style.alignment;
            justify = style.justify;
        }

        // ---- the event ----

        EventImages render() throws MediaException.Malformed, MediaException.LimitExceeded {
            initContext();
            if (!parseEvent()) {
                return null;
            }
            if (glyphs.isEmpty()) {
                return null;
            }
            splitStyleRuns();
            shape();
            retrieveGlyphs();
            preliminaryLayout();
            var valign = alignment & 12;
            var marginL = event.marginL() != 0 ? event.marginL() : style.marginL;
            var marginR = event.marginR() != 0 ? event.marginR() : style.marginR;
            var marginV = event.marginV() != 0 ? event.marginV() : style.marginV;
            var maxTextWidth = x2scr(track.playResX - marginR) - x2scr(marginL);
            wrapLinesSmart(maxTextWidth);
            processKaraokeEffects();
            reorderText();
            alignLines(maxTextWidth);
            var bbox = stringBbox();
            applyBaselineShear();
            var deviceX = 0.0;
            var deviceY = 0.0;
            if ((eventType & EVENT_POSITIONED) != 0) {
                var base = basePoint(bbox, alignment);
                deviceX = x2scr(posX) - base[0];
                deviceY = y2scr(posY) - base[1];
            }
            if ((eventType & EVENT_HSCROLL) != 0) {
                if (scrollDirection == SCROLL_RL) {
                    deviceX = x2scr(track.playResX - scrollShift);
                } else if (scrollDirection == SCROLL_LR) {
                    deviceX = x2scr(scrollShift) - (bbox[2] - bbox[0]);
                }
            } else if ((eventType & EVENT_POSITIONED) == 0) {
                deviceX = x2scr(marginL);
            }
            if ((eventType & EVENT_VSCROLL) != 0) {
                if (scrollDirection == SCROLL_TB) {
                    deviceY = y2scr(scrollY0 + scrollShift) - bbox[3];
                } else if (scrollDirection == SCROLL_BT) {
                    deviceY = y2scr(scrollY1 - scrollShift) - bbox[1];
                }
            } else if ((eventType & EVENT_POSITIONED) == 0) {
                if (valign == AssStyle.TOP) {
                    deviceY = y2scr(marginV) + lines.getFirst()[0];
                } else if (valign == AssStyle.CENTER) {
                    deviceY = y2scr(track.playResY / 2.0) - (bbox[3] + bbox[1]) / 2;
                } else {
                    deviceY = y2scr(track.playResY - marginV) - textHeight + lines.getFirst()[0];
                }
            }
            var x0 = Math.round(x2scr(clipX0));
            var x1 = Math.round(x2scr(clipX1));
            var y0 = Math.round(y2scr(clipY0));
            var y1 = Math.round(y2scr(clipY1));
            if (explicit) {
                x0 = Math.max(x0, 0);
                y0 = Math.max(y0, 0);
                x1 = Math.min(x1, frameWidth);
                y1 = Math.min(y1, frameHeight);
            } else {
                x0 = 0;
                y0 = 0;
                x1 = frameWidth;
                y1 = frameHeight;
            }
            if ((eventType & EVENT_VSCROLL) != 0) {
                y0 = Math.max(y0, Math.round(y2scr(scrollY0)));
                y1 = Math.min(y1, Math.round(y2scr(scrollY1)));
            }
            calculateRotationParams(bbox, deviceX, deviceY);
            renderAndCombineGlyphs(deviceX, deviceY);
            var images = new EventImages(event);
            images.top = (int) (deviceY - lines.getFirst()[0] - borderTop);
            images.height = (int) (textHeight + borderBottom + borderTop);
            images.left = (int) ((deviceX + bbox[0]) - borderXMax + 0.5);
            images.width = (int) ((bbox[2] - bbox[0]) + 2 * borderXMax + 0.5);
            images.detectCollisions = detectCollisions;
            images.shiftDirection = valign == 0 ? -1 : 1;
            images.clipX0 = (int) x0;
            images.clipY0 = (int) y0;
            images.clipX1 = (int) x1;
            images.clipY1 = (int) y1;
            images.inverseClip = clipMode != 0;
            renderText(images);
            if (borderStyle == 4) {
                addBackground(images);
            }
            return images;
        }

        private double x2scr(double x) {
            return x * frameWidth / track.playResX;
        }

        private double y2scr(double y) {
            return y * frameHeight / track.playResY;
        }

        // ---- parsing ----

        private boolean parseEvent() {
            var text = event.text();
            var position = 0;
            while (true) {
                String drawingText = null;
                var code = 0;
                while (position < text.length()) {
                    var close = text.charAt(position) == '{' ? text.indexOf('}', position) : -1;
                    if (close >= 0) {
                        parseTags(text, position, close, 1, false);
                        position = close + 1;
                    } else if (drawingScale != 0) {
                        var end = position;
                        if (text.charAt(end) == '{') {
                            end++;
                        }
                        while (end < text.length() && text.charAt(end) != '{') {
                            end++;
                        }
                        drawingText = text.substring(position, end);
                        code = 0xFFFC;
                        position = end;
                        break;
                    } else {
                        var next = nextChar(text, position);
                        code = next[0];
                        position = next[1];
                        break;
                    }
                }
                if (code == 0) {
                    break;
                }
                if (glyphs.size() >= MAX_GLYPHS) {
                    return false;
                }
                var info = new Glyph();
                if (drawingText != null) {
                    info.drawing = drawingText;
                    info.drawingScale = drawingScale;
                    info.drawingPbo = pbo;
                }
                info.symbol = code;
                info.family = family;
                info.bold = bold;
                info.italic = italic;
                info.vertical = family.startsWith("@");
                for (var index = 0; index < 4; index++) {
                    var color = c[index];
                    info.alphaBeforeFade[index] = color & 0xFF;
                    info.c[index] = applyFade(color, fade);
                }
                info.effectType = effectType;
                info.effectTiming = effectTiming;
                info.effectSkipTiming = effectSkipTiming;
                info.resetEffect = resetEffect;
                info.fontSize = Math.abs(fontSize * screenScaleY);
                info.be = be;
                info.blur = blur;
                info.shadowX = shadowX;
                info.shadowY = shadowY;
                info.scaleX = scaleX;
                info.scaleY = scaleY;
                info.borderStyle = borderStyle;
                info.borderX = borderX;
                info.borderY = borderY;
                info.hspacing = hspacing;
                info.flags = flags;
                if (info.vertical && code >= VERTICAL_LOWER_BOUND) {
                    info.flags |= DECO_ROTATE;
                }
                info.frx = frx;
                info.fry = fry;
                info.frz = frz;
                info.fax = fax;
                info.fay = fay;
                info.fade = fade;
                if (drawingText == null) {
                    info.hspacingScaled = info.hspacing * screenScaleX * info.scaleX;
                }
                glyphs.add(info);
                effectType = EF_NONE;
                effectTiming = 0;
                effectSkipTiming = 0;
                resetEffect = false;
            }
            return true;
        }

        /**
         * Reads the next character of event text, with the escapes ASS defines.
         *
         * @return the character and the position after it
         */
        private int[] nextChar(String text, int position) {
            var ch = text.charAt(position);
            if (ch == '\t') {
                return new int[]{' ', position + 1};
            }
            if (ch == '\\' && position + 1 < text.length()) {
                var next = text.charAt(position + 1);
                if (next == 'N' || next == 'n' && wrapStyle == 2) {
                    return new int[]{'\n', position + 2};
                }
                if (next == 'n') {
                    return new int[]{' ', position + 2};
                }
                if (next == 'h') {
                    return new int[]{0xA0, position + 2};
                }
                if (next == '{' || next == '}') {
                    return new int[]{next, position + 2};
                }
            }
            var codePoint = text.codePointAt(position);
            return new int[]{codePoint, position + Character.charCount(codePoint)};
        }

        private static boolean hasHardOverrides(String text) {
            var index = 0;
            while (index < text.length()) {
                var ch = text.charAt(index);
                if (ch == '\\' && index + 1 < text.length()) {
                    index += 2;
                } else if (ch == '{') {
                    index++;
                    while (index < text.length() && text.charAt(index) != '}') {
                        if (text.charAt(index) == '\\') {
                            var rest = text.substring(index + 1);
                            if (rest.startsWith("pos") || rest.startsWith("move") || rest.startsWith("clip")
                                    || rest.startsWith("iclip") || rest.startsWith("org") || rest.startsWith("pbo")
                                    || rest.startsWith("p")) {
                                return true;
                            }
                        }
                        index++;
                    }
                } else {
                    index++;
                }
            }
            return false;
        }

        /**
         * Applies the override tags of a block, as {@code ass_parse_tags} does.
         *
         * @param text the event text
         * @param start the start of the block (its brace, or the first tag of a {@code \t})
         * @param end the end of the block
         * @param pwr the progress of the enclosing {@code \t}, 1 outside one
         * @param nested whether the block is the tags of a {@code \t}
         * @return the position after the block
         */
        private int parseTags(String text, int start, int end, double pwr, boolean nested) {
            var p = start;
            int q;
            for (; p < end; p = q) {
                while (p < end && text.charAt(p) != '\\') {
                    p++;
                }
                if (p >= end) {
                    break;
                }
                p++;
                while (p < end && AssText.isBlank(text.charAt(p))) {
                    p++;
                }
                q = p;
                while (q < end && text.charAt(q) != '(' && text.charAt(q) != '\\') {
                    q++;
                }
                if (q == p) {
                    continue;
                }
                var nameEnd = q;
                var args = new ArrayList<String>();
                var bounds = new ArrayList<int[]>();
                var hasBackslashArg = false;
                if (q < end && text.charAt(q) == '(') {
                    q++;
                    while (true) {
                        while (q < end && AssText.isBlank(text.charAt(q))) {
                            q++;
                        }
                        var r = q;
                        while (r < end && text.charAt(r) != ',' && text.charAt(r) != '\\' && text.charAt(r) != ')') {
                            r++;
                        }
                        if (r < end && text.charAt(r) == ',') {
                            pushArg(args, bounds, text, q, r);
                            q = r + 1;
                        } else {
                            if (r < end && text.charAt(r) == '\\') {
                                hasBackslashArg = true;
                                var paren = text.indexOf(')', r);
                                r = paren >= 0 && paren < end ? paren : end;
                            }
                            pushArg(args, bounds, text, q, r);
                            q = r;
                            if (q < end) {
                                q++;
                            }
                            break;
                        }
                    }
                }
                var name = text.substring(p, nameEnd);
                var tag = matchTag(name);
                if (tag == null) {
                    continue;
                }
                var simple = !tag.startsWith("(");
                var tagName = simple ? tag : tag.substring(1);
                if (simple) {
                    pushArg(args, bounds, text, p + tagName.length(), nameEnd);
                }
                var nargs = args.size();
                var arg0 = nargs > 0 ? args.getFirst() : null;
                switch (tagName) {
                    case "xbord" -> borderX = nargs > 0 ? Math.max(0, borderX * (1 - pwr) + AssText.toDouble(arg0) * pwr)
                            : style.outlineWidth;
                    case "ybord" -> borderY = nargs > 0 ? Math.max(0, borderY * (1 - pwr) + AssText.toDouble(arg0) * pwr)
                            : style.outlineWidth;
                    case "xshad" -> shadowX = nargs > 0 ? shadowX * (1 - pwr) + AssText.toDouble(arg0) * pwr : style.shadow;
                    case "yshad" -> shadowY = nargs > 0 ? shadowY * (1 - pwr) + AssText.toDouble(arg0) * pwr : style.shadow;
                    case "fax" -> fax = nargs > 0 ? AssText.toDouble(arg0) * pwr + fax * (1 - pwr) : 0;
                    case "fay" -> fay = nargs > 0 ? AssText.toDouble(arg0) * pwr + fay * (1 - pwr) : 0;
                    case "iclip", "clip" -> {
                        var inverse = tagName.equals("iclip") ? 1 : 0;
                        if (nargs == 4) {
                            clipX0 = clipX0 * (1 - pwr) + AssText.toInt(args.get(0), 10) * pwr;
                            clipY0 = clipY0 * (1 - pwr) + AssText.toInt(args.get(1), 10) * pwr;
                            clipX1 = clipX1 * (1 - pwr) + AssText.toInt(args.get(2), 10) * pwr;
                            clipY1 = clipY1 * (1 - pwr) + AssText.toInt(args.get(3), 10) * pwr;
                            clipX0 = (int) clipX0;
                            clipY0 = (int) clipY0;
                            clipX1 = (int) clipX1;
                            clipY1 = (int) clipY1;
                            clipMode = inverse;
                        } else if (clipDrawing == null && (nargs == 1 || nargs == 2)) {
                            clipDrawingScale = nargs == 2 ? AssText.toInt(args.get(0), 10) : 1;
                            clipDrawing = args.get(nargs - 1);
                            clipDrawingMode = inverse;
                        }
                    }
                    case "blur" -> blur = nargs > 0
                            ? Math.clamp(blur * (1 - pwr) + AssText.toDouble(arg0) * pwr, 0, BLUR_MAX_RADIUS) : 0;
                    case "fscx" -> scaleX = nargs > 0
                            ? Math.max(0, scaleX * (1 - pwr) + AssText.toDouble(arg0) / 100 * pwr) : style.scaleX;
                    case "fscy" -> scaleY = nargs > 0
                            ? Math.max(0, scaleY * (1 - pwr) + AssText.toDouble(arg0) / 100 * pwr) : style.scaleY;
                    case "fsc" -> {
                        scaleX = style.scaleX;
                        scaleY = style.scaleY;
                    }
                    case "fsp" -> hspacing = nargs > 0 ? hspacing * (1 - pwr) + AssText.toDouble(arg0) * pwr : style.spacing;
                    case "fs" -> {
                        var value = 0.0;
                        if (nargs > 0) {
                            value = AssText.toDouble(arg0);
                            var first = arg0.isEmpty() ? ' ' : arg0.charAt(0);
                            value = first == '+' || first == '-' ? fontSize * (1 + pwr * value / 10)
                                    : fontSize * (1 - pwr) + value * pwr;
                        }
                        fontSize = value <= 0 ? style.fontSize : value;
                    }
                    case "bord" -> {
                        if (nargs > 0) {
                            var value = AssText.toDouble(arg0);
                            borderX = Math.max(0, borderX * (1 - pwr) + value * pwr);
                            borderY = Math.max(0, borderY * (1 - pwr) + value * pwr);
                        } else {
                            borderX = borderY = style.outlineWidth;
                        }
                    }
                    case "move" -> {
                        if (nargs != 4 && nargs != 6) {
                            continue;
                        }
                        var x1 = AssText.toDouble(args.get(0));
                        var y1 = AssText.toDouble(args.get(1));
                        var x2 = AssText.toDouble(args.get(2));
                        var y2 = AssText.toDouble(args.get(3));
                        long t1 = 0;
                        long t2 = 0;
                        if (nargs == 6) {
                            t1 = AssText.toInt(args.get(4), 10);
                            t2 = AssText.toInt(args.get(5), 10);
                            if (t1 > t2) {
                                var swap = t2;
                                t2 = t1;
                                t1 = swap;
                            }
                        }
                        if (t1 <= 0 && t2 <= 0) {
                            t1 = 0;
                            t2 = event.duration();
                        }
                        var t = now - event.start();
                        double k;
                        if (t <= t1) {
                            k = 0;
                        } else if (t >= t2) {
                            k = 1;
                        } else {
                            k = (double) (t - t1) / (t2 - t1);
                        }
                        if ((eventType & EVENT_POSITIONED) == 0) {
                            posX = k * (x2 - x1) + x1;
                            posY = k * (y2 - y1) + y1;
                            detectCollisions = false;
                            eventType |= EVENT_POSITIONED;
                        }
                    }
                    case "frx" -> frx = nargs > 0 ? AssText.toDouble(arg0) * pwr + frx * (1 - pwr) : 0;
                    case "fry" -> fry = nargs > 0 ? AssText.toDouble(arg0) * pwr + fry * (1 - pwr) : 0;
                    case "frz", "fr" -> frz = nargs > 0 ? AssText.toDouble(arg0) * pwr + frz * (1 - pwr) : style.angle;
                    case "fn" -> {
                        if (nargs > 0 && !arg0.equals("0")) {
                            family = arg0.stripLeading();
                        } else {
                            family = style.fontName;
                        }
                    }
                    case "alpha" -> {
                        if (nargs > 0) {
                            var a = alphaTag(arg0);
                            for (var index = 0; index < 4; index++) {
                                c[index] = changeAlpha(c[index], a, pwr);
                            }
                        } else {
                            c[0] = changeAlpha(c[0], style.primary & 0xFF, 1);
                            c[1] = changeAlpha(c[1], style.secondary & 0xFF, 1);
                            c[2] = changeAlpha(c[2], style.outline & 0xFF, 1);
                            c[3] = changeAlpha(c[3], style.back & 0xFF, 1);
                        }
                    }
                    case "an" -> {
                        var value = nargs > 0 ? AssText.toInt(arg0, 10) : 0;
                        if ((parsedTags & 1) == 0) {
                            alignment = value >= 1 && value <= 9 ? AssStyle.numpad(value) : style.alignment;
                            parsedTags |= 1;
                        }
                    }
                    case "a" -> {
                        var value = nargs > 0 ? AssText.toInt(arg0, 10) : 0;
                        if ((parsedTags & 1) == 0) {
                            alignment = value >= 1 && value <= 11 ? (value & 3) == 0 ? 5 : value : style.alignment;
                            parsedTags |= 1;
                        }
                    }
                    case "pos" -> {
                        if (nargs != 2) {
                            continue;
                        }
                        if ((eventType & EVENT_POSITIONED) == 0) {
                            eventType |= EVENT_POSITIONED;
                            detectCollisions = false;
                            posX = AssText.toDouble(args.get(0));
                            posY = AssText.toDouble(args.get(1));
                        }
                    }
                    case "fade", "fad" -> {
                        int a1, a2, a3;
                        long t1, t2, t3, t4;
                        if (nargs == 2) {
                            a1 = 0xFF;
                            a2 = 0;
                            a3 = 0xFF;
                            t1 = -1;
                            t2 = AssText.toInt(args.get(0), 10);
                            t3 = AssText.toInt(args.get(1), 10);
                            t4 = -1;
                        } else if (nargs == 7) {
                            a1 = AssText.toInt(args.get(0), 10);
                            a2 = AssText.toInt(args.get(1), 10);
                            a3 = AssText.toInt(args.get(2), 10);
                            t1 = AssText.toInt(args.get(3), 10);
                            t2 = AssText.toInt(args.get(4), 10);
                            t3 = AssText.toInt(args.get(5), 10);
                            t4 = AssText.toInt(args.get(6), 10);
                        } else {
                            continue;
                        }
                        if (t1 == -1 && t4 == -1) {
                            t1 = 0;
                            t4 = event.duration();
                            t3 = t4 - t3;
                        }
                        if ((parsedTags & 2) == 0) {
                            fade = interpolateAlpha(now - event.start(), t1, t2, t3, t4, a1, a2, a3);
                            parsedTags |= 2;
                        }
                    }
                    case "org" -> {
                        if (nargs != 2) {
                            continue;
                        }
                        if (!haveOrigin) {
                            orgX = AssText.toDouble(args.get(0));
                            orgY = AssText.toDouble(args.get(1));
                            haveOrigin = true;
                            detectCollisions = false;
                        }
                    }
                    case "t" -> {
                        var count = nargs - 1;
                        long t1;
                        long t2;
                        double accel;
                        if (count == 3) {
                            t1 = AssText.toInt(args.get(0), 10);
                            t2 = AssText.toInt(args.get(1), 10);
                            accel = AssText.toDouble(args.get(2));
                        } else if (count == 2) {
                            t1 = (long) AssText.toDouble(args.get(0));
                            t2 = (long) AssText.toDouble(args.get(1));
                            accel = 1;
                        } else if (count == 1) {
                            t1 = 0;
                            t2 = 0;
                            accel = AssText.toDouble(args.get(0));
                        } else {
                            t1 = 0;
                            t2 = 0;
                            accel = 1;
                        }
                        detectCollisions = false;
                        if (t2 == 0) {
                            t2 = event.duration();
                        }
                        var t = now - event.start();
                        double k;
                        if (t < t1) {
                            k = 0;
                        } else if (t >= t2) {
                            k = 1;
                        } else {
                            k = StrictMath.pow((double) (t - t1) / (t2 - t1), accel);
                        }
                        if (count < 0 || count > 3 || !hasBackslashArg) {
                            continue;
                        }
                        var argument = bounds.get(count);
                        parseTags(text, argument[0], argument[1], k, true);
                    }
                    case "1c", "c" -> c[0] = nargs > 0 ? changeColor(c[0], colorTag(arg0), pwr) : changeColor(c[0],
                            style.primary, 1);
                    case "2c" -> c[1] = nargs > 0 ? changeColor(c[1], colorTag(arg0), pwr) : changeColor(c[1],
                            style.secondary, 1);
                    case "3c" -> c[2] = nargs > 0 ? changeColor(c[2], colorTag(arg0), pwr) : changeColor(c[2],
                            style.outline, 1);
                    case "4c" -> c[3] = nargs > 0 ? changeColor(c[3], colorTag(arg0), pwr) : changeColor(c[3],
                            style.back, 1);
                    case "1a" -> c[0] = changeAlpha(c[0], nargs > 0 ? alphaTag(arg0) : style.primary & 0xFF,
                            nargs > 0 ? pwr : 1);
                    case "2a" -> c[1] = changeAlpha(c[1], nargs > 0 ? alphaTag(arg0) : style.secondary & 0xFF,
                            nargs > 0 ? pwr : 1);
                    case "3a" -> c[2] = changeAlpha(c[2], nargs > 0 ? alphaTag(arg0) : style.outline & 0xFF,
                            nargs > 0 ? pwr : 1);
                    case "4a" -> c[3] = changeAlpha(c[3], nargs > 0 ? alphaTag(arg0) : style.back & 0xFF,
                            nargs > 0 ? pwr : 1);
                    case "r" -> resetContext(nargs > 0 ? track.strictStyle(arg0) : null);
                    case "be" -> {
                        if (nargs > 0) {
                            var value = be * (1 - pwr) + AssText.toDouble(arg0) * pwr + 0.5;
                            be = (int) Math.clamp(Double.isNaN(value) ? 0 : value, 0, MAX_BE);
                        } else {
                            be = 0;
                        }
                    }
                    case "b" -> {
                        var value = nargs > 0 ? AssText.toInt(arg0, 10) : 0;
                        if (nargs == 0 || !(value == 0 || value == 1 || value >= 100)) {
                            value = style.bold;
                        }
                        bold = value;
                    }
                    case "i" -> {
                        var value = nargs > 0 ? AssText.toInt(arg0, 10) : 0;
                        if (nargs == 0 || !(value == 0 || value == 1)) {
                            value = style.italic;
                        }
                        italic = value;
                    }
                    case "kt" -> {
                        effectSkipTiming = (int) (nargs > 0 ? AssText.toDouble(arg0) * 10 : 0);
                        effectTiming = 0;
                        resetEffect = true;
                    }
                    case "kf", "K", "ko", "k" -> {
                        var value = nargs > 0 ? AssText.toDouble(arg0) : 100;
                        effectType = tagName.equals("ko") ? EF_KARAOKE_KO : tagName.equals("k") ? EF_KARAOKE
                                : EF_KARAOKE_KF;
                        effectSkipTiming += effectTiming;
                        effectTiming = (int) (value * 10);
                    }
                    case "shad" -> {
                        if (nargs > 0) {
                            var value = AssText.toDouble(arg0);
                            shadowX = Math.max(0, shadowX * (1 - pwr) + value * pwr);
                            shadowY = Math.max(0, shadowY * (1 - pwr) + value * pwr);
                        } else {
                            shadowX = shadowY = style.shadow;
                        }
                    }
                    case "s" -> {
                        var value = nargs > 0 ? AssText.toInt(arg0, 10) : 0;
                        if (nargs == 0 || !(value == 0 || value == 1)) {
                            value = style.strikeout ? 1 : 0;
                        }
                        flags = value != 0 ? flags | DECO_STRIKETHROUGH : flags & ~DECO_STRIKETHROUGH;
                    }
                    case "u" -> {
                        var value = nargs > 0 ? AssText.toInt(arg0, 10) : 0;
                        if (nargs == 0 || !(value == 0 || value == 1)) {
                            value = style.underline ? 1 : 0;
                        }
                        flags = value != 0 ? flags | DECO_UNDERLINE : flags & ~DECO_UNDERLINE;
                    }
                    case "pbo" -> pbo = nargs > 0 ? AssText.toDouble(arg0) : 0;
                    case "p" -> drawingScale = Math.max(0, nargs > 0 ? AssText.toInt(arg0, 10) : 0);
                    case "q" -> {
                        var value = nargs > 0 ? AssText.toInt(arg0, 10) : -1;
                        wrapStyle = nargs > 0 && value >= 0 && value <= 3 ? value : track.wrapStyle;
                    }
                    case "fe" -> fontEncoding = nargs > 0 ? AssText.toInt(arg0, 10) : style.encoding;
                    default -> {
                    }
                }
            }
            return p;
        }

        private static void pushArg(List<String> args, List<int[]> bounds, String text, int start, int end) {
            if (args.size() > 7) {
                return;
            }
            while (end > start && AssText.isBlank(text.charAt(end - 1))) {
                end--;
            }
            if (end > start) {
                args.add(text.substring(start, end));
                bounds.add(new int[]{start, end});
            }
        }

        /**
         * Returns the tag a name starts with, in libass's matching order, with a parenthesis prefix for
         * the tags that take only parenthesized arguments.
         *
         * @param name the text between the backslash and the next backslash or parenthesis
         * @return the tag, or {@code null}
         */
        private static String matchTag(String name) {
            String[] tags = {"xbord", "ybord", "xshad", "yshad", "fax", "fay", "(iclip", "blur", "fscx", "fscy", "fsc",
                    "fsp", "fs", "bord", "(move", "frx", "fry", "frz", "fr", "fn", "alpha", "an", "a", "(pos", "(fade",
                    "(fad", "(org", "(t", "(clip", "c", "1c", "2c", "3c", "4c", "1a", "2a", "3a", "4a", "r", "be", "b",
                    "i", "kt", "kf", "K", "ko", "k", "shad", "s", "u", "pbo", "p", "q", "fe"};
            for (var tag : tags) {
                var bare = tag.startsWith("(") ? tag.substring(1) : tag;
                if (name.startsWith(bare)) {
                    return tag;
                }
            }
            return null;
        }

        private static int alphaTag(String text) {
            var index = 0;
            while (index < text.length() && (text.charAt(index) == '&' || text.charAt(index) == 'H')) {
                index++;
            }
            return AssText.toInt(text.substring(index), 16);
        }

        private static int colorTag(String text) {
            var index = 0;
            while (index < text.length() && (text.charAt(index) == '&' || text.charAt(index) == 'H')) {
                index++;
            }
            return Integer.reverseBytes(AssText.toInt(text.substring(index), 16));
        }

        private static int calcAnimInt(int value, int old, double pwr) {
            var result = (1 - pwr) * old + value * pwr;
            if (Double.isNaN(result) || result <= Integer.MIN_VALUE || result >= Integer.MAX_VALUE + 1L) {
                return Integer.MIN_VALUE;
            }
            return (int) result;
        }

        private static int changeColor(int current, int target, double pwr) {
            var co = Integer.reverseBytes(current);
            var cn = Integer.reverseBytes(target);
            var cc = calcAnimInt(cn & 0xFF0000, co & 0xFF0000, pwr) & 0xFF0000
                    | calcAnimInt(cn & 0x00FF00, co & 0x00FF00, pwr) & 0x00FF00
                    | calcAnimInt(cn & 0x0000FF, co & 0x0000FF, pwr) & 0x0000FF;
            return Integer.reverseBytes(cc & 0xFFFFFF) | current & 0xFF;
        }

        private static int changeAlpha(int current, int target, double pwr) {
            return current & 0xFFFFFF00 | calcAnimInt(target, current & 0xFF, pwr) & 0xFF;
        }

        private static int multiplyAlpha(int a, int b) {
            return (int) (a - ((long) a * b + 0x7F) / 0xFF + b);
        }

        private static int applyFade(int color, int fade) {
            if (fade > 0) {
                return changeAlpha(color, multiplyAlpha(color & 0xFF, fade), 1);
            }
            return color;
        }

        private static int interpolateAlpha(long now, long t1, long t2, long t3, long t4, int a1, int a2, int a3) {
            if (now < t1) {
                return a1;
            }
            if (now < t2) {
                var cf = (double) (now - t1) / (t2 - t1);
                return (int) (a1 * (1 - cf) + a2 * cf);
            }
            if (now < t3) {
                return a2;
            }
            if (now < t4) {
                var cf = (double) (now - t3) / (t4 - t3);
                return (int) (a2 * (1 - cf) + a3 * cf);
            }
            return a3;
        }

        private void applyTransitionEffects() {
            var effect = event.effect();
            if (effect == null || effect.isEmpty()) {
                return;
            }
            var values = new int[4];
            var count = 0;
            for (var index = effect.indexOf(';'); index >= 0 && count < 4; index = effect.indexOf(';', index + 1)) {
                values[count++] = atoi(effect.substring(index + 1));
            }
            var layoutX = track.layoutResX > 0 && track.layoutResY > 0 ? track.layoutResX : frameWidth;
            var layoutY = track.layoutResX > 0 && track.layoutResY > 0 ? track.layoutResY : frameHeight;
            if (effect.startsWith("Banner;")) {
                if (count < 1) {
                    return;
                }
                scrollDirection = count >= 2 && values[1] != 0 ? SCROLL_LR : SCROLL_RL;
                var scale = (double) layoutX / track.playResX;
                var delay = ((int) Math.max(values[0] / scale, 1)) * scale;
                scrollShift = (now - event.start()) / delay;
                eventType |= EVENT_HSCROLL;
                detectCollisions = false;
                wrapStyle = 2;
                return;
            }
            if (effect.startsWith("Scroll up;")) {
                scrollDirection = SCROLL_BT;
            } else if (effect.startsWith("Scroll down;")) {
                scrollDirection = SCROLL_TB;
            } else {
                return;
            }
            if (count < 3) {
                return;
            }
            var scale = (double) layoutY / track.playResY;
            var delay = ((int) Math.max(values[2] / scale, 1)) * scale;
            scrollShift = (now - event.start()) / delay;
            scrollY0 = Math.min(values[0], values[1]);
            scrollY1 = Math.max(values[0], values[1]);
            eventType |= EVENT_VSCROLL;
            detectCollisions = false;
        }

        private static int atoi(String text) {
            return AssText.toInt(text, 10);
        }

        // ---- runs and shaping ----

        private void splitStyleRuns() {
            var lastEffect = glyphs.getFirst().effectType;
            glyphs.getFirst().startsNewRun = true;
            for (var index = 1; index < glyphs.size(); index++) {
                var info = glyphs.get(index);
                var last = glyphs.get(index - 1);
                var effect = info.effectType;
                info.startsNewRun = info.effectTiming != 0 || effect != EF_NONE && effect != lastEffect
                        || info.drawing != null || last.drawing != null
                        || !last.family.equals(info.family) || last.vertical != info.vertical
                        || last.fontSize != info.fontSize || !Arrays.equals(last.c, info.c) || last.be != info.be
                        || last.blur != info.blur || last.shadowX != info.shadowX || last.shadowY != info.shadowY
                        || last.frx != info.frx || last.fry != info.fry || last.frz != info.frz
                        || last.fax != info.fax || last.fay != info.fay || last.scaleX != info.scaleX
                        || last.scaleY != info.scaleY || last.borderStyle != info.borderStyle
                        || last.borderX != info.borderX || last.borderY != info.borderY
                        || last.hspacing != info.hspacing || last.italic != info.italic || last.bold != info.bold
                        || ((last.flags ^ info.flags) & ~DECO_ROTATE) != 0;
                if (effect != EF_NONE) {
                    lastEffect = effect;
                }
            }
        }

        private int slant(int value) {
            return value == 1 ? 100 : Math.max(0, value);
        }

        private int weight(int value) {
            if (value == 1 || value == -1) {
                return 700;
            }
            return value <= 0 ? 400 : value;
        }

        private void shape() throws MediaException.Malformed, MediaException.LimitExceeded {
            var length = glyphs.size();
            // scripts: common and inherited characters take the script of their context
            Character.UnicodeScript last = null;
            for (var info : glyphs) {
                var script = Character.UnicodeScript.of(info.symbol);
                if (script == Character.UnicodeScript.COMMON || script == Character.UnicodeScript.INHERITED) {
                    if (last != null) {
                        script = last;
                    }
                } else {
                    last = script;
                }
                info.script = script;
            }
            last = null;
            for (var index = length - 1; index >= 0; index--) {
                var info = glyphs.get(index);
                var original = Character.UnicodeScript.of(info.symbol);
                if (original == Character.UnicodeScript.COMMON || original == Character.UnicodeScript.INHERITED) {
                    if (last != null && (info.script == Character.UnicodeScript.COMMON
                            || info.script == Character.UnicodeScript.INHERITED)) {
                        info.script = last;
                    }
                } else {
                    last = info.script;
                }
            }
            for (var info : glyphs) {
                if (OpenTypeLayout.isDefaultIgnorable(info.symbol)) {
                    info.skip = true;
                }
            }
            var run = 0;
            for (var index = 0; index < length; index++) {
                var info = glyphs.get(index);
                if (info.drawing == null) {
                    var family = info.vertical ? info.family.substring(1) : info.family;
                    info.face = fonts.select(family, weight(info.bold), info.italic != 0, info.symbol < 0x20 ? 0
                            : info.symbol);
                }
                if (index > 0) {
                    var previous = glyphs.get(index - 1);
                    if (!previous.family.equals(info.family) || previous.bold != info.bold
                            || previous.italic != info.italic || !info.skip && previous.face != info.face
                            || previous.script != info.script || info.startsNewRun || info.hspacing != 0
                            || previous.flags != info.flags) {
                        run++;
                    } else if (info.skip) {
                        info.face = previous.face;
                    }
                }
                info.shapeRun = run;
            }
            // bidi levels, a paragraph per style run (and at paragraph separators), base direction LTR unless
            // the encoding asks for autodetection
            var automatic = fontEncoding == -1;
            var levels = new int[length];
            var start = 0;
            for (var index = 0; index < length; index++) {
                var info = glyphs.get(index);
                var separator = isParagraphSeparator(info.symbol);
                var end = index == length - 1 || separator || !automatic
                        && (glyphs.get(index + 1).startsNewRun || info.hspacing != 0);
                if (end) {
                    bidi(start, index + 1, automatic, levels);
                    start = index + 1;
                }
            }
            for (var index = 0; index < length; index++) {
                glyphs.get(index).level = levels[index];
            }
            for (var info : glyphs) {
                info.skip = true;
            }
            for (var index = 0; index < length; ) {
                var info = glyphs.get(index);
                if (info.drawing != null) {
                    info.skip = false;
                    index++;
                    continue;
                }
                var end = index + 1;
                while (end < length && glyphs.get(end).drawing == null && glyphs.get(end).shapeRun == info.shapeRun
                        && glyphs.get(end).level == info.level) {
                    end++;
                }
                shapeRun(index, end);
                index = end;
            }
        }

        private static boolean isParagraphSeparator(int codePoint) {
            return codePoint == '\n' || codePoint == 0x0D || codePoint == 0x1C || codePoint == 0x1D
                    || codePoint == 0x1E || codePoint == 0x85 || codePoint == 0x2029;
        }

        private void bidi(int start, int end, boolean automatic, int[] levels) {
            var builder = new StringBuilder();
            var offsets = new int[end - start];
            for (var index = start; index < end; index++) {
                offsets[index - start] = builder.length();
                builder.appendCodePoint(glyphs.get(index).symbol);
            }
            var text = builder.toString();
            var bidi = new Bidi(text, automatic ? Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT : Bidi.DIRECTION_LEFT_TO_RIGHT);
            for (var index = start; index < end; index++) {
                levels[index] = bidi.getLevelAt(offsets[index - start]);
            }
            if (automatic) {
                baseLevels.put(start, bidi.getBaseLevel());
            }
        }

        private final Map<Integer, Integer> baseLevels = new HashMap<>();

        private void shapeRun(int start, int end) throws MediaException.Malformed, MediaException.LimitExceeded {
            var first = glyphs.get(start);
            var face = first.face;
            var rightToLeft = (first.level & 1) != 0;
            var codePoints = new int[end - start];
            for (var index = start; index < end; index++) {
                var symbol = glyphs.get(index).symbol;
                codePoints[index - start] = symbol == 0xA0 && !face.has(0xA0) ? ' ' : symbol;
            }
            var winMetrics = face.font().windowsMetrics();
            // libass shapes with the grid-fitted advances FreeType gives at its 256-pixel working size: the
            // advance rounded up to a whole pixel there (measured against libass renderings, which the
            // unrounded and the nearest-rounded advances match two to three times worse)
            var pixels = 256.0 / (winMetrics[0] - winMetrics[1]);
            var font = face.font();
            // a vertical font draws the glyphs of the characters from U+02F1 on turned a quarter, advancing by
            // their vertical metrics, and applies the vertical alternates
            var rotated = first.vertical ? verticalMetrics.computeIfAbsent(face, ignored -> new HashMap<>())
                    : Map.<Integer, Boolean>of();
            if (first.vertical) {
                for (var codePoint : codePoints) {
                    var glyph = font.glyph(codePoint);
                    if (glyph != 0) {
                        rotated.putIfAbsent(glyph, codePoint >= VERTICAL_LOWER_BOUND);
                    }
                }
            }
            var buffer = Shaper.shape(font, face.layout(), codePoints, start, first.script, rightToLeft,
                    first.hspacing == 0, track.kerning, first.vertical, glyph -> Math.ceil(
                            (rotated.getOrDefault(glyph, false) ? font.verticalAdvance(glyph) : font.advance(glyph))
                                    * pixels) / pixels);
            if (first.vertical) {
                for (var index = 0; index < buffer.length(); index++) {
                    rotated.putIfAbsent(buffer.glyph(index), false);
                }
            }
            if (rightToLeft) {
                buffer.reverse();
            }
            var unitScale = first.fontSize / (winMetrics[0] - winMetrics[1]);
            for (var index = 0; index < buffer.length(); index++) {
                var cluster = buffer.cluster(index);
                var root = glyphs.get(cluster);
                var info = root;
                if (!info.skip) {
                    while (info.next != null) {
                        info = info.next;
                    }
                    info.next = info.copy();
                    info = info.next;
                }
                info.skip = false;
                info.face = face;
                info.glyphIndex = Math.max(0, buffer.glyph(index));
                if (buffer.glyph(index) < 0) {
                    info.glyphIndex = -1;
                }
                info.offsetX = buffer.xOffset(index) * unitScale * info.scaleX;
                info.offsetY = -buffer.yOffset(index) * unitScale * info.scaleY;
                info.advanceX = buffer.xAdvance(index) * unitScale * info.scaleX;
                info.advanceY = -buffer.yAdvance(index) * unitScale * info.scaleY;
                root.clusterAdvanceX += info.advanceX;
                root.clusterAdvanceY += info.advanceY;
            }
        }

        // ---- outlines ----

        private void retrieveGlyphs() throws MediaException.Malformed, MediaException.LimitExceeded {
            for (var index = 0; index < glyphs.size(); index++) {
                for (var info = glyphs.get(index); info != null; info = info.next) {
                    outlineGlyph(info);
                }
                var info = glyphs.get(index);
                if (index > 0 && glyphs.get(index - 1).italic != 0 && info.italic == 0) {
                    var back = index - 1;
                    var og = glyphs.get(back);
                    while (back > 0 && og.bboxXMax - og.bboxXMin == 0 && og.italic != 0) {
                        og = glyphs.get(--back);
                    }
                    if (og.bboxXMax > og.clusterAdvanceX) {
                        og.clusterAdvanceX = og.bboxXMax;
                    }
                }
                info.clusterAdvanceX += info.hspacingScaled;
            }
        }

        private void outlineGlyph(Glyph info) throws MediaException.Malformed, MediaException.LimitExceeded {
            if (info.drawing != null) {
                var shape = AssDrawing.parse(info.drawing, limits);
                if (shape.isEmpty()) {
                    return;
                }
                var scaleBase = info.drawingScale - 1 >= 31 || info.drawingScale - 1 < 0 ? 0
                        : 1L << (info.drawingScale - 1);
                var w = scaleBase > 0 ? 1.0 / scaleBase : 0;
                info.transformScaleX = info.scaleX * w * screenScaleX;
                info.transformScaleY = info.scaleY * w * screenScaleY;
                var desc = info.drawingPbo;
                var asc = shape.maxY() - shape.minY() - desc;
                info.transformOffsetX = 0;
                info.transformOffsetY = -asc * info.transformScaleY;
                info.outline = shape.path();
                info.bboxXMin = shape.minX() * info.transformScaleX;
                info.bboxYMin = shape.minY() * info.transformScaleY + info.transformOffsetY;
                info.bboxXMax = shape.maxX() * info.transformScaleX;
                info.bboxYMax = shape.maxY() * info.transformScaleY + info.transformOffsetY;
                info.advanceX = Math.rint((shape.maxX() - shape.minX()) * info.transformScaleX * 64) / 64;
                info.clusterAdvanceX = info.advanceX;
                info.advanceY = 0;
                info.clusterAdvanceY = 0;
                info.asc = asc * info.transformScaleY;
                info.desc = desc * info.transformScaleY;
                return;
            }
            if (info.face == null || info.glyphIndex < 0 || info.symbol == '\n') {
                if (info.face != null) {
                    var metrics = info.face.font().windowsMetrics();
                    var unit = info.fontSize / (metrics[0] - metrics[1]);
                    info.asc = metrics[0] * unit * info.scaleY;
                    info.desc = -metrics[1] * unit * info.scaleY;
                }
                return;
            }
            var font = info.face.font();
            var metrics = font.windowsMetrics();
            var unit = info.fontSize / (metrics[0] - metrics[1]);
            var source = info.face.path(info.glyphIndex);
            var path = new GlyphPath();
            // font units y up to pixels y down
            var shear = 0.0;
            if (!font.isItalic() && slant(info.italic) > 55) {
                shear = font.isPostScript() ? 0x02D24 / 65536.0 : 0x05700 / 65536.0;
            }
            path.append(source, unit, shear * unit, 0, -unit, 0, 0);
            if (!font.isBold() && weight(info.bold) > font.weight() + 150) {
                path = Embolden.apply(path, font.unitsPerEm() * unit / 64);
            }
            var advance = font.advance(info.glyphIndex) * unit;
            if ((info.flags & DECO_ROTATE) != 0) {
                advance = font.verticalAdvance(info.glyphIndex) * unit;
                var descender = font.typoDescender() * unit;
                var rotated = new GlyphPath();
                // turn 90 degrees counter-clockwise on the screen and move to the vertical origin
                rotated.append(path, 0, 1, -1, 0, advance + descender, -descender);
                path = rotated;
            }
            if (advance > 0 && (info.flags & DECO_UNDERLINE) != 0) {
                var position = font.underlinePosition();
                var thickness = font.underlineThickness();
                if (position <= 0 && thickness > 0) {
                    var size = Math.rint(thickness * unit * 64) / 64;
                    var top = -Math.rint(position * unit * 64) / 64 - Math.floor(size * 32) / 64;
                    path.rectangle(0, top, advance, top + size);
                }
            }
            if (advance > 0 && (info.flags & DECO_STRIKETHROUGH) != 0) {
                var strike = font.strikeout();
                if (strike != null) {
                    var size = Math.rint(strike[1] * unit * 64) / 64;
                    var top = -Math.rint(strike[0] * unit * 64) / 64 - Math.floor(size * 32) / 64;
                    path.rectangle(0, top, advance, top + size);
                }
            }
            info.outline = path;
            info.transformScaleX = info.scaleX;
            info.transformScaleY = info.scaleY;
            info.transformOffsetX = 0;
            info.transformOffsetY = 0;
            var bounds = path.isEmpty() ? new double[4] : path.controlBounds();
            info.bboxXMin = Math.rint(bounds[0] * info.scaleX);
            info.bboxYMin = Math.rint(bounds[1] * info.scaleY);
            info.bboxXMax = Math.rint(bounds[2] * info.scaleX);
            info.bboxYMax = Math.rint(bounds[3] * info.scaleY);
            info.asc = Math.rint(metrics[0] * unit * info.scaleY * 64) / 64;
            info.desc = Math.rint(-metrics[1] * unit * info.scaleY * 64) / 64;
        }

        // ---- layout ----

        private void preliminaryLayout() {
            var penX = 0.0;
            var penY = 0.0;
            for (var root : glyphs) {
                var clusterX = penX;
                var clusterY = penY;
                for (var info = root; info != null; info = info.next) {
                    info.posX = clusterX;
                    info.posY = clusterY;
                    clusterX += info.advanceX;
                    clusterY += info.advanceY;
                }
                penX += root.clusterAdvanceX;
                penY += root.clusterAdvanceY;
            }
        }

        private void wrapLinesSmart(double maxTextWidth) {
            wrapNaive(maxTextWidth);
            rebalance();
            trimWhitespace();
            measureText();
            wrapMeasure();
        }

        private int lineCount = 1;

        private void wrapNaive(double maxTextWidth) {
            var lineStart = 0;
            var lastBreakable = -1;
            lineCount = 1;
            for (var index = 0; index < glyphs.size(); index++) {
                var current = glyphs.get(index);
                var start = glyphs.get(lineStart);
                var breakAt = -1;
                var breakType = 0;
                var offset = start.bboxXMin + start.posX;
                var length = current.bboxXMax + current.posX - offset;
                if (current.symbol == '\n') {
                    breakType = 2;
                    breakAt = index;
                } else if (length >= maxTextWidth && current.symbol != ' ' && wrapStyle != 2) {
                    breakType = 1;
                    breakAt = lastBreakable;
                }
                if (current.symbol == ' ') {
                    lastBreakable = index;
                }
                if (breakAt != -1) {
                    var lead = breakAt + 1;
                    if (lead < glyphs.size()) {
                        glyphs.get(lead).linebreak = breakType;
                        lastBreakable = -1;
                        lineStart = lead;
                        lineCount++;
                    }
                }
            }
        }

        private int rewindTrailingSpaces(int start1, int start2) {
            var g = start2;
            do {
                g--;
            } while (g > start1 && glyphs.get(g).symbol == ' ');
            return g;
        }

        private void rebalance() {
            var exit = false;
            while (!exit && wrapStyle != 1) {
                exit = true;
                var s1 = -1;
                var s2 = -1;
                var s3 = 0;
                for (var index = 0; index <= glyphs.size(); index++) {
                    if (index == glyphs.size() || glyphs.get(index).linebreak != 0) {
                        s1 = s2;
                        s2 = s3;
                        s3 = index;
                        if (s1 >= 0 && glyphs.get(s2).linebreak == 1) {
                            var w = rewindTrailingSpaces(s1, s2);
                            var e1Old = w;
                            while (w > s1 && glyphs.get(w).symbol != ' ') {
                                w--;
                            }
                            var e1 = w;
                            while (e1 > s1 && glyphs.get(e1).symbol == ' ') {
                                e1--;
                            }
                            if (glyphs.get(w).symbol == ' ') {
                                w++;
                            }
                            if (w == s1) {
                                continue;
                            }
                            var e2 = rewindTrailingSpaces(s2, s3);
                            var l1 = right(e1Old) - left(s1);
                            var l2 = right(e2) - left(s2);
                            var l1New = right(e1) - left(s1);
                            var l2New = right(e2) - left(w);
                            if (Math.abs(l1New - l2New) < Math.abs(l1 - l2)) {
                                glyphs.get(w).linebreak = 1;
                                glyphs.get(s2).linebreak = 0;
                                s2 = w;
                                exit = false;
                            }
                        }
                    }
                    if (index == glyphs.size()) {
                        break;
                    }
                }
            }
        }

        private double right(int index) {
            var info = glyphs.get(index);
            return info.bboxXMax + info.posX;
        }

        private double left(int index) {
            var info = glyphs.get(index);
            return info.bboxXMin + info.posX;
        }

        private boolean isWhitespace(Glyph info) {
            return (info.symbol == ' ' || info.symbol == '\n') && info.linebreak == 0;
        }

        private void trimWhitespace() {
            var length = glyphs.size();
            var index = length - 1;
            while (index > 0 && isWhitespace(glyphs.get(index))) {
                glyphs.get(index).skip = true;
                glyphs.get(index).trimmedWhitespace = true;
                index--;
            }
            index = 0;
            while (index < length && isWhitespace(glyphs.get(index))) {
                glyphs.get(index).skip = true;
                glyphs.get(index).trimmedWhitespace = true;
                index++;
            }
            if (index < length) {
                glyphs.get(index).startsNewRun = true;
            }
            for (index = 0; index < length; index++) {
                var current = glyphs.get(index);
                if (current.linebreak != 0) {
                    var j = index - 1;
                    while (j > 0 && isWhitespace(glyphs.get(j))) {
                        glyphs.get(j).skip = true;
                        glyphs.get(j).trimmedWhitespace = true;
                        j--;
                    }
                    var after = index;
                    if (current.symbol == ' ' || current.symbol == '\n') {
                        current.skip = true;
                        current.trimmedWhitespace = true;
                        j = index + 1;
                        while (j < length && isWhitespace(glyphs.get(j))) {
                            glyphs.get(j).skip = true;
                            glyphs.get(j).trimmedWhitespace = true;
                            j++;
                        }
                        index = j - 1;
                        after = j;
                    }
                    if (after < length) {
                        glyphs.get(after).startsNewRun = true;
                    }
                }
            }
        }

        private void measureText() {
            textHeight = 0;
            borderXMax = 0;
            lines.clear();
            var scale = 0.5;
            double maxAsc = 0, maxDesc = 0, maxBorderY = 0, maxBorderX = 0;
            var emptyTrimmedLine = true;
            for (var info : glyphs) {
                if (info.linebreak != 0) {
                    endOfLine(scale, maxAsc, maxDesc, maxBorderX, maxBorderY);
                    emptyTrimmedLine = true;
                    maxAsc = maxDesc = maxBorderY = maxBorderX = 0;
                    scale = 0.5;
                }
                if (emptyTrimmedLine && !info.trimmedWhitespace) {
                    emptyTrimmedLine = false;
                    maxAsc = maxDesc = maxBorderY = maxBorderX = 0;
                } else if (!emptyTrimmedLine && info.trimmedWhitespace) {
                    continue;
                }
                maxAsc = Math.max(maxAsc, info.asc);
                maxDesc = Math.max(maxDesc, info.desc);
                maxBorderY = Math.max(maxBorderY, info.borderY);
                maxBorderX = Math.max(maxBorderX, info.borderX);
                if (info.symbol != '\n') {
                    scale = 1;
                }
            }
            endOfLine(scale, maxAsc, maxDesc, maxBorderX, maxBorderY);
        }

        private void endOfLine(double scale, double maxAsc, double maxDesc, double maxBorderX, double maxBorderY) {
            lines.add(new double[]{scale * maxAsc, scale * maxDesc, 0, 0});
            textHeight += scale * maxAsc + scale * maxDesc;
            borderBottom = (int) (borderScaleY * maxBorderY + 0.5);
            if (lines.size() == 1) {
                borderTop = borderBottom;
            }
            borderXMax = Math.max(borderXMax, (int) (borderScaleX * maxBorderX + 0.5));
        }

        private void wrapMeasure() {
            var currentLine = 1;
            var index = 0;
            while (index < glyphs.size() && glyphs.get(index).skip) {
                index++;
            }
            var penShiftX = index < glyphs.size() ? -glyphs.get(index).posX : 0;
            var penShiftY = 0.0;
            for (index = 0; index < glyphs.size(); index++) {
                var current = glyphs.get(index);
                if (current.linebreak != 0) {
                    while (index < glyphs.size() && current.skip && current.symbol != '\n') {
                        index++;
                        if (index < glyphs.size()) {
                            current = glyphs.get(index);
                        }
                    }
                    if (index >= glyphs.size()) {
                        break;
                    }
                    var height = lines.get(currentLine - 1)[1] + lines.get(currentLine)[0];
                    currentLine++;
                    penShiftX = -current.posX;
                    penShiftY += height;
                }
                for (var info = current; info != null; info = info.next) {
                    info.posX += penShiftX;
                    info.posY += penShiftY;
                }
            }
        }

        private void processKaraokeEffects() {
            var current = now - event.start();
            long timing = 0;
            long skipTiming = 0;
            var effect = EF_NONE;
            var lastBoundary = -1;
            var hasReset = false;
            for (var index = 0; index <= glyphs.size(); index++) {
                if (index < glyphs.size() && !glyphs.get(index).startsNewRun) {
                    if (glyphs.get(index).resetEffect) {
                        hasReset = true;
                        skipTiming = 0;
                    }
                    skipTiming += glyphs.get(index).effectSkipTiming;
                    continue;
                }
                var start = lastBoundary;
                var end = index;
                lastBoundary = end;
                if (start < 0) {
                    continue;
                }
                var first = glyphs.get(start);
                if (first.effectType != EF_NONE) {
                    effect = first.effectType;
                }
                if (effect == EF_NONE) {
                    continue;
                }
                if (first.resetEffect) {
                    timing = 0;
                }
                var tmStart = timing + first.effectSkipTiming;
                var tmEnd = tmStart + first.effectTiming;
                timing = (hasReset ? 0 : tmEnd) + skipTiming;
                skipTiming = 0;
                hasReset = false;
                if (effect != EF_KARAOKE_KF) {
                    tmEnd = tmStart;
                }
                double x;
                if (current < tmStart) {
                    x = -100000000;
                } else if (current >= tmEnd) {
                    x = 100000000;
                } else {
                    var firstVisible = start;
                    var lastVisible = end - 1;
                    while (firstVisible < lastVisible && glyphs.get(firstVisible).skip) {
                        firstVisible++;
                    }
                    while (firstVisible < lastVisible && glyphs.get(lastVisible).skip) {
                        lastVisible--;
                    }
                    var xStart = glyphs.get(firstVisible).posX;
                    var xEnd = glyphs.get(lastVisible).posX + glyphs.get(lastVisible).advanceX;
                    var dt = (double) (current - tmStart) / (tmEnd - tmStart);
                    var angle = first.frz % 360;
                    if (angle > 90 && angle < 270) {
                        dt = 1 - dt;
                        for (var swap = start; swap < end; swap++) {
                            var info = glyphs.get(swap);
                            var tmp = info.c[0];
                            info.c[0] = info.c[1];
                            info.c[1] = tmp;
                        }
                    }
                    x = xStart + Math.rint((xEnd - xStart) * dt);
                }
                for (var k = start; k < end; k++) {
                    var info = glyphs.get(k);
                    info.effectType = effect;
                    info.effectTiming = (int) Math.clamp(x - info.posX, -1e9, 1e9);
                    karaokeBoundary.put(info, x - info.posX);
                }
            }
        }

        private final Map<Glyph, Double> karaokeBoundary = new HashMap<>();

        private int[] visualOrder;

        private void reorderText() {
            var length = glyphs.size();
            visualOrder = new int[length];
            for (var index = 0; index < length; index++) {
                visualOrder[index] = index;
            }
            var start = 0;
            var automatic = fontEncoding == -1;
            for (var index = 0; index < length; index++) {
                var end = index == length - 1 || glyphs.get(index + 1).linebreak != 0
                        || isParagraphSeparator(glyphs.get(index).symbol)
                        || !automatic && (glyphs.get(index + 1).startsNewRun || glyphs.get(index).hspacing != 0);
                if (end) {
                    reorderLine(start, index + 1, automatic ? baseLevelAt(start) : 0);
                    start = index + 1;
                }
            }
            var penX = 0.0;
            var penY = 0.0;
            var line = 1;
            for (var index = 0; index < length; index++) {
                var info = glyphs.get(visualOrder[index]);
                if (glyphs.get(index).linebreak != 0) {
                    penX = 0;
                    penY += lines.get(line - 1)[1] + lines.get(line)[0];
                    line++;
                }
                if (info.skip) {
                    continue;
                }
                var clusterX = penX;
                var clusterY = penY;
                penX += info.clusterAdvanceX;
                penY += info.clusterAdvanceY;
                for (var glyph = info; glyph != null; glyph = glyph.next) {
                    glyph.posX = glyph.offsetX + clusterX;
                    glyph.posY = glyph.offsetY + clusterY;
                    clusterX += glyph.advanceX;
                    clusterY += glyph.advanceY;
                }
            }
        }

        private int baseLevelAt(int start) {
            var level = 0;
            for (var entry : baseLevels.entrySet()) {
                if (entry.getKey() <= start) {
                    level = entry.getValue();
                }
            }
            return level;
        }

        /**
         * Reorders one line into visual order (Unicode Bidirectional Algorithm, rules L1 and L2).
         */
        private void reorderLine(int start, int end, int baseLevel) {
            var levels = new int[end - start];
            for (var index = start; index < end; index++) {
                levels[index - start] = glyphs.get(index).level;
            }
            // L1: trailing whitespace and isolate formatting characters take the paragraph level
            for (var index = end - 1; index >= start; index--) {
                var symbol = glyphs.get(index).symbol;
                if (Character.isWhitespace(symbol) || symbol == 0xA0 || OpenTypeLayout.isDefaultIgnorable(symbol)) {
                    levels[index - start] = baseLevel;
                } else {
                    break;
                }
            }
            var highest = 0;
            var lowestOdd = Integer.MAX_VALUE;
            for (var level : levels) {
                highest = Math.max(highest, level);
                if ((level & 1) != 0) {
                    lowestOdd = Math.min(lowestOdd, level);
                }
            }
            var order = new int[end - start];
            for (var index = 0; index < order.length; index++) {
                order[index] = start + index;
            }
            for (var level = highest; level >= lowestOdd && level > 0; level--) {
                for (var index = 0; index < order.length; ) {
                    if (levels[index] >= level) {
                        var runEnd = index;
                        while (runEnd < order.length && levels[runEnd] >= level) {
                            runEnd++;
                        }
                        for (var low = index; low < runEnd - 1 - (low - index); low++) {
                            var high = runEnd - 1 - (low - index);
                            var t = order[low];
                            order[low] = order[high];
                            order[high] = t;
                            var l = levels[low];
                            levels[low] = levels[high];
                            levels[high] = l;
                        }
                        index = runEnd;
                    } else {
                        index++;
                    }
                }
            }
            System.arraycopy(order, 0, visualOrder, start, order.length);
        }

        private void alignLines(double maxTextWidth) {
            var halign = alignment & AssStyle.HALIGN;
            var justified = justify;
            if ((eventType & EVENT_HSCROLL) != 0) {
                justified = halign;
                halign = 1;
            }
            var width = 0.0;
            var maxWidth = 0.0;
            for (var index = 0; index <= glyphs.size(); index++) {
                if (index == glyphs.size() || glyphs.get(index).linebreak != 0) {
                    maxWidth = Math.max(maxWidth, width);
                    width = 0;
                }
                if (index < glyphs.size() && !glyphs.get(index).skip && glyphs.get(index).symbol != '\n') {
                    width += glyphs.get(index).clusterAdvanceX;
                }
            }
            var lastBreak = -1;
            width = 0;
            for (var index = 0; index <= glyphs.size(); index++) {
                if (index == glyphs.size() || glyphs.get(index).linebreak != 0) {
                    double shift;
                    if (halign == 1) {
                        shift = justified == 3 ? maxWidth - width : justified == 2 ? (maxWidth - width) / 2 : 0;
                    } else if (halign == 3) {
                        shift = justified == 1 ? maxTextWidth - maxWidth
                                : justified == 2 ? maxTextWidth - maxWidth + (maxWidth - width) / 2
                                : maxTextWidth - width;
                    } else {
                        shift = justified == 1 ? (maxTextWidth - maxWidth) / 2
                                : justified == 3 ? (maxTextWidth - maxWidth) / 2 + maxWidth - width
                                : (maxTextWidth - width) / 2;
                    }
                    for (var j = lastBreak + 1; j < index; j++) {
                        for (var info = glyphs.get(j); info != null; info = info.next) {
                            info.posX += shift;
                        }
                    }
                    lastBreak = index - 1;
                    width = 0;
                }
                if (index < glyphs.size() && !glyphs.get(index).skip && glyphs.get(index).symbol != '\n') {
                    width += glyphs.get(index).clusterAdvanceX;
                }
            }
        }

        private double[] stringBbox() {
            var bbox = new double[]{32000, -lines.getFirst()[0], -32000, 0};
            bbox[3] = bbox[1] + textHeight;
            for (var info : glyphs) {
                if (info.skip) {
                    continue;
                }
                bbox[0] = Math.min(bbox[0], info.posX);
                bbox[2] = Math.max(bbox[2], info.posX + info.clusterAdvanceX);
            }
            return bbox;
        }

        private void applyBaselineShear() {
            var shear = 0.0;
            for (var index = 0; index < glyphs.size(); index++) {
                var info = glyphs.get(visualOrder[index]);
                if (glyphs.get(index).linebreak != 0 || glyphs.get(index).startsNewRun) {
                    shear = 0;
                }
                if (info.scaleX == 0 || info.scaleY == 0) {
                    info.skip = true;
                }
                if (info.skip) {
                    continue;
                }
                for (var glyph = info; glyph != null; glyph = glyph.next) {
                    glyph.posY += shear;
                }
                shear += info.fay / info.scaleX * info.scaleY * info.clusterAdvanceX;
            }
        }

        private double[] basePoint(double[] bbox, int alignment) {
            var halign = alignment & 3;
            var valign = alignment & 12;
            var x = halign == 1 ? bbox[0] : halign == 3 ? bbox[2] : (bbox[2] + bbox[0]) / 2;
            var y = valign == AssStyle.TOP ? bbox[1] : valign == AssStyle.CENTER ? (bbox[3] + bbox[1]) / 2 : bbox[3];
            if (halign == 0) {
                x = 0;
            }
            return new double[]{x, y};
        }

        private void calculateRotationParams(double[] bbox, double deviceX, double deviceY) {
            double centerX;
            double centerY;
            if (haveOrigin) {
                centerX = x2scr(orgX);
                centerY = y2scr(orgY);
            } else {
                var base = basePoint(bbox, alignment);
                centerX = deviceX + base[0];
                centerY = deviceY + base[1];
            }
            for (var root : glyphs) {
                for (var info = root; info != null; info = info.next) {
                    info.shiftX = info.posX + deviceX - centerX + info.shadowX * borderScaleX;
                    info.shiftY = info.posY + deviceY - centerY + info.shadowY * borderScaleY;
                }
            }
        }

        // ---- drawing ----

        private double[] transformMatrix(Glyph info) {
            var rx = Math.toRadians(info.frx);
            var ry = Math.toRadians(info.fry);
            var rz = Math.toRadians(info.frz);
            var sx = -StrictMath.sin(rx);
            var cx = StrictMath.cos(rx);
            var sy = StrictMath.sin(ry);
            var cy = StrictMath.cos(ry);
            var sz = -StrictMath.sin(rz);
            var cz = StrictMath.cos(rz);
            var faxValue = info.fax * info.scaleX / info.scaleY;
            var fayValue = info.fay * info.scaleY / info.scaleX;
            var x1 = new double[]{1, faxValue, info.shiftX + info.asc * faxValue};
            var y1 = new double[]{fayValue, 1, info.shiftY};
            var x2 = new double[3];
            var y2 = new double[3];
            var y3 = new double[3];
            var z3 = new double[3];
            var x4 = new double[3];
            var z4 = new double[3];
            for (var i = 0; i < 3; i++) {
                x2[i] = x1[i] * cz - y1[i] * sz;
                y2[i] = x1[i] * sz + y1[i] * cz;
                y3[i] = y2[i] * cx;
                z3[i] = y2[i] * sx;
                x4[i] = x2[i] * cy - z3[i] * sy;
                z4[i] = x2[i] * sy + z3[i] * cy;
            }
            var dist = 20000 / 64.0 * blurScaleY;
            z4[2] += dist;
            var offsX = info.posX - info.shiftX;
            var offsY = info.posY - info.shiftY;
            var m = new double[9];
            for (var i = 0; i < 3; i++) {
                m[i] = z4[i] * offsX + x4[i] * dist;
                m[3 + i] = z4[i] * offsY + y3[i] * dist;
                m[6 + i] = z4[i];
            }
            return m;
        }

        private static double[] scaled(double[] m1, double scaleX, double scaleY, double offsetX, double offsetY) {
            var m = new double[9];
            for (var i = 0; i < 3; i++) {
                m[3 * i] = m1[3 * i] * scaleX;
                m[3 * i + 1] = m1[3 * i + 1] * scaleY;
                m[3 * i + 2] = m1[3 * i] * offsetX + m1[3 * i + 1] * offsetY + m1[3 * i + 2];
            }
            return m;
        }

        /**
         * Fills an outline into a mask clipped to the pixels that can reach the picture: those the blur of a run
         * spreads into it, those its shadow moves into it, up to a picture width or height away, and, for an event
         * that avoiding collisions may move, those up to a picture height above and below it.
         *
         * @param path the outline
         * @param matrix the projective transform to the picture
         * @param run the run whose blur and shadow apply to the mask, or {@code null} for none
         * @return the mask, or {@code null} when nothing is covered
         */
        private Coverage rasterize(GlyphPath path, double[] matrix, Combined run) throws MediaException.LimitExceeded {
            var lines = new Coverage.Lines(limits);
            path.flatten(matrix, TOLERANCE, lines);
            var marginX = run == null ? 0 : margin(run.blurX, run.be);
            var marginY = run == null ? 0 : margin(run.blurY, run.be);
            var left = run == null ? 0 : (int) Math.clamp(Math.ceil(run.shadowX), 0, frameWidth);
            var right = run == null ? 0 : (int) Math.clamp(Math.ceil(-run.shadowX), 0, frameWidth);
            var top = detectCollisions ? frameHeight
                    : run == null ? 0 : (int) Math.clamp(Math.ceil(run.shadowY), 0, frameHeight);
            var bottom = detectCollisions ? frameHeight
                    : run == null ? 0 : (int) Math.clamp(Math.ceil(-run.shadowY), 0, frameHeight);
            return lines.fill(-left - marginX, -top - marginY, frameWidth + right + marginX,
                    frameHeight + bottom + marginY);
        }

        /**
         * {@return how far the blurs of a run carry coverage, with the pixel a sub-pixel shift needs}
         *
         * @param variance the variance of its Gaussian blur, in squared pixels
         * @param passes the passes of its box blur
         */
        private static int margin(double variance, int passes) {
            return Coverage.radius(variance) + passes + 2;
        }

        private void renderAndCombineGlyphs(double deviceX, double deviceY) throws MediaException.LimitExceeded {
            var newRun = true;
            Combined current = null;
            for (var root : glyphs) {
                if (root.startsNewRun) {
                    newRun = true;
                }
                if (root.skip) {
                    continue;
                }
                for (var info = root; info != null; info = info.next) {
                    var filter = 0;
                    if (info.borderStyle == 3) {
                        filter |= FILTER_BORDER_STYLE_3;
                    }
                    if (info.borderX != 0 || info.borderY != 0) {
                        filter |= FILTER_NONZERO_BORDER;
                    }
                    if (info.shadowX != 0 || info.shadowY != 0) {
                        filter |= FILTER_NONZERO_SHADOW;
                    }
                    if ((filter & FILTER_NONZERO_SHADOW) != 0 && (info.effectType == EF_KARAOKE_KF
                            || info.effectType == EF_KARAOKE_KO || info.alphaBeforeFade[0] != 0xFF
                            || info.borderStyle == 3)) {
                        filter |= FILTER_FILL_IN_SHADOW;
                    }
                    if ((filter & FILTER_NONZERO_BORDER) == 0 && (filter & FILTER_FILL_IN_SHADOW) == 0) {
                        filter &= ~FILTER_NONZERO_SHADOW;
                    }
                    if ((filter & FILTER_NONZERO_BORDER) != 0 && info.alphaBeforeFade[0] == 0
                            && info.alphaBeforeFade[1] == 0 && info.fade == 0 || info.borderStyle == 3) {
                        filter |= FILTER_FILL_IN_BORDER;
                    }
                    if (newRun) {
                        current = new Combined();
                        System.arraycopy(info.c, 0, current.c, 0, 4);
                        current.effectType = info.effectType;
                        current.effectTiming = karaokeBoundary.getOrDefault(info, (double) info.effectTiming);
                        current.flags = filter;
                        current.be = info.be;
                        var radiusScale = 2 / Math.sqrt(StrictMath.log(256));
                        current.blurX = StrictMath.pow(info.blur * blurScaleX * radiusScale, 2);
                        current.blurY = StrictMath.pow(info.blur * blurScaleY * radiusScale, 2);
                        if ((filter & FILTER_NONZERO_SHADOW) != 0) {
                            current.shadowX = info.shadowX * borderScaleX;
                            current.shadowY = info.shadowY * borderScaleY;
                        }
                        combined.add(current);
                        newRun = false;
                    }
                    info.posX = deviceX + info.posX;
                    info.posY = deviceY + info.posY;
                    glyphBitmaps(info, current, filter);
                }
            }
            for (var run : combined) {
                if (run.effectType == EF_KARAOKE_KF) {
                    run.effectTiming = Math.round(run.leftmostX + run.effectTiming);
                }
                run.fill = Coverage.sum(run.fills.toArray(Coverage[]::new), run.fills.size(), 0, limits);
                run.border = Coverage.sum(run.borders.toArray(Coverage[]::new), run.borders.size(), 0, limits);
                var flags = run.flags;
                if ((flags & FILTER_NONZERO_BORDER) == 0 || (flags & FILTER_BORDER_STYLE_3) != 0) {
                    synthBlur(run.fill, run.be, run.blurX, run.blurY);
                }
                synthBlur(run.border, run.be, run.blurX, run.blurY);
                if ((flags & FILTER_FILL_IN_BORDER) == 0 && (flags & FILTER_FILL_IN_SHADOW) == 0) {
                    Coverage.fixOutline(run.fill, run.border);
                }
                if ((flags & FILTER_NONZERO_SHADOW) != 0) {
                    if ((flags & FILTER_NONZERO_BORDER) != 0) {
                        run.shadow = run.border == null ? null : run.border.copy();
                        if ((flags & FILTER_FILL_IN_BORDER) != 0 && (flags & FILTER_FILL_IN_SHADOW) == 0) {
                            Coverage.fixOutline(run.fill, run.shadow);
                        }
                    } else if ((flags & FILTER_BORDER_STYLE_3) != 0) {
                        run.shadow = run.border;
                        run.border = null;
                    } else {
                        run.shadow = run.fill == null ? null : run.fill.copy();
                    }
                    if (run.shadow != null) {
                        var whole = (int) Math.floor(run.shadowX);
                        var wholeY = (int) Math.floor(run.shadowY);
                        run.shadow.left += whole;
                        run.shadow.top += wholeY;
                        run.shadow.shift(run.shadowX - whole, run.shadowY - wholeY);
                    }
                }
                if ((flags & FILTER_FILL_IN_SHADOW) != 0 && (flags & FILTER_FILL_IN_BORDER) == 0) {
                    Coverage.fixOutline(run.fill, run.border);
                }
            }
        }

        private void synthBlur(Coverage mask, int be, double varianceX, double varianceY)
                throws MediaException.LimitExceeded {
            if (mask == null) {
                return;
            }
            if (varianceX > 0.001 || varianceY > 0.001) {
                mask.gaussian(varianceX, varianceY);
            }
            mask.boxBlur(be);
        }

        private void glyphBitmaps(Glyph info, Combined run, int filter) throws MediaException.LimitExceeded {
            if (info.outline == null || info.symbol == '\n' || info.symbol == 0 || info.skip) {
                return;
            }
            var m1 = transformMatrix(info);
            var m2 = scaled(m1, info.transformScaleX, info.transformScaleY, info.transformOffsetX,
                    info.transformOffsetY);
            if (info.effectType == EF_KARAOKE_KF) {
                var minimum = new double[]{Double.POSITIVE_INFINITY};
                info.outline.flatten(m2, 1, (x0, y0, x1, y1) -> minimum[0] = Math.min(minimum[0], Math.min(x0, x1)));
                run.leftmostX = Math.min(run.leftmostX, minimum[0]);
            }
            var fill = rasterize(info.outline, m2, run);
            if (fill != null) {
                run.fills.add(fill);
            }
            if ((filter & FILTER_BORDER_STYLE_3) != 0) {
                if ((filter & (FILTER_NONZERO_BORDER | FILTER_NONZERO_SHADOW)) == 0) {
                    return;
                }
                var bordX = info.borderX * borderScaleX * info.scaleX;
                var bordY = info.borderY * borderScaleY * info.scaleY;
                var width = (info.hspacingScaled + info.advanceX) * info.scaleX;
                var height = (info.asc + info.desc) * info.scaleY;
                bordX = Math.max(1, bordX);
                bordY = Math.max(1, bordY);
                var box = new GlyphPath();
                box.rectangle(0, 0, 1, 1);
                var m = scaled(m1, width + 2 * bordX, height + 2 * bordY, -bordX, -bordY - info.asc);
                var border = rasterize(box, m, run);
                if (border != null) {
                    run.borders.add(border);
                }
                return;
            }
            if ((filter & FILTER_NONZERO_BORDER) == 0) {
                return;
            }
            var radiusX = borderScaleX * info.borderX / info.transformScaleX;
            var radiusY = borderScaleY * info.borderY / info.transformScaleY;
            if (!(radiusX * info.transformScaleX >= 1 / 128.0 || radiusY * info.transformScaleY >= 1 / 128.0)) {
                if (fill != null) {
                    run.borders.add(fill.copy());
                }
                return;
            }
            var scale = Math.max(Math.abs(info.transformScaleX), Math.abs(info.transformScaleY));
            var tolerance = TOLERANCE / Math.max(scale, 1e-6);
            var stroked = Stroker.stroke(info.outline, Math.max(radiusX, 1e-4), Math.max(radiusY, 1e-4), tolerance);
            var border = rasterize(stroked, m2, run);
            if (border != null) {
                run.borders.add(border);
            }
        }

        private void renderText(EventImages images) throws MediaException.LimitExceeded {
            for (var run : combined) {
                if (run.shadow == null || borderStyle == 4) {
                    continue;
                }
                images.images.add(new Image(run.shadow, run.c[3], run.c[3], Integer.MAX_VALUE));
            }
            for (var run : combined) {
                if (run.border == null) {
                    continue;
                }
                if (run.effectType == EF_KARAOKE_KO && run.effectTiming <= 0) {
                    continue;
                }
                images.images.add(new Image(run.border, run.c[2], run.c[2], Integer.MAX_VALUE));
            }
            for (var run : combined) {
                if (run.fill == null) {
                    continue;
                }
                if (run.effectType == EF_KARAOKE || run.effectType == EF_KARAOKE_KO) {
                    var color = run.effectTiming > 0 ? run.c[0] : run.c[1];
                    images.images.add(new Image(run.fill, color, color, Integer.MAX_VALUE));
                } else if (run.effectType == EF_KARAOKE_KF) {
                    images.images.add(new Image(run.fill, run.c[0], run.c[1], (int) run.effectTiming));
                } else {
                    images.images.add(new Image(run.fill, run.c[0], run.c[0], Integer.MAX_VALUE));
                }
            }
            if (clipDrawing != null) {
                var shape = AssDrawing.parse(clipDrawing, limits);
                if (!shape.isEmpty()) {
                    var scaleBase = clipDrawingScale - 1 >= 31 || clipDrawingScale - 1 < 0 ? 0
                            : 1L << (clipDrawingScale - 1);
                    var w = scaleBase > 0 ? 1.0 / scaleBase : 0;
                    var m = new double[]{screenScaleX * w, 0, 0, 0, screenScaleY * w, 0, 0, 0, 1};
                    images.vectorClip = rasterize(shape.path(), m, null);
                    if (images.vectorClip == null) {
                        images.vectorClip = new Coverage(0, 0, 1, 1, limits);
                    }
                    images.inverseVectorClip = clipDrawingMode != 0;
                }
            }
        }

        private void addBackground(EventImages images) throws MediaException.LimitExceeded {
            var sizeX = shadowX > 0 ? (int) Math.round(shadowX * borderScaleX) : 0;
            var sizeY = shadowY > 0 ? (int) Math.round(shadowY * borderScaleY) : 0;
            var left = Math.clamp(images.left - sizeX, 0, frameWidth);
            var top = Math.clamp(images.top - sizeY, 0, frameHeight);
            var right = Math.clamp(images.left + images.width + sizeX, 0, frameWidth);
            var bottom = Math.clamp(images.top + images.height + sizeY, 0, frameHeight);
            if (right - left < 1 || bottom - top < 1) {
                return;
            }
            var mask = new Coverage(left, top, right - left, bottom - top, limits);
            Arrays.fill(mask.data, (byte) 0xFF);
            images.images.addFirst(new Image(mask, c[3], c[3], Integer.MAX_VALUE));
        }
    }
}
