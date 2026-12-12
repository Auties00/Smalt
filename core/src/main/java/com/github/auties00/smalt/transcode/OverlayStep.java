package com.github.auties00.smalt.transcode;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.color.ColorTransformOptions;
import com.github.auties00.smalt.image.ops.CompositeOptions;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.WatermarkOptions;
import com.github.auties00.smalt.internal.color.YcbcrModel;
import com.github.auties00.smalt.internal.plane.PictureCopy;
import com.github.auties00.smalt.subtitle.SubtitleCue;
import com.github.auties00.smalt.subtitle.SubtitleRenderer;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.FieldOrder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Draws the burned-in subtitles and the watermark on the frames shown at each time.
 *
 * <p>The cues shown at a frame's time are drawn together by the track's {@link SubtitleRenderer},
 * which stacks or places them; the drawing is kept while the same cues are shown and none of them is
 * animated, and made again otherwise. A frame with nothing to draw passes unchanged; another is copied
 * and drawn on. An instance is not thread-safe.
 */
final class OverlayStep implements FrameSink {
    private final FrameSink next;

    /**
     * The cues by start time, or {@code null} without burned-in subtitles.
     */
    private final List<SubtitleCue> cues;

    /**
     * The renderer of the cues, or {@code null} without burned-in subtitles.
     */
    private final SubtitleRenderer renderer;

    /**
     * The watermark, or {@code null} for none.
     */
    private final Picture watermark;

    private final WatermarkOptions watermarkOptions;

    private final ColorTransformOptions conversion;

    private final Rational timeBase;

    /**
     * The start of the kept range in the input time base.
     */
    private final long start;

    /**
     * Whether {@link #cues} needs sorting before the next frame.
     */
    private boolean unsorted;

    /**
     * The cues of the last drawing, in order.
     */
    private final List<SubtitleCue> drawnCues = new ArrayList<>();

    /**
     * Whether a cue of the last drawing is animated.
     */
    private boolean animated;

    /**
     * The width the last drawing was made for.
     */
    private int drawnWidth;

    /**
     * The height the last drawing was made for.
     */
    private int drawnHeight;

    /**
     * The prepared watermark, or {@code null} before the first frame.
     */
    private VideoOverlay mark;

    /**
     * The copy frames are drawn on, or {@code null} before the first.
     */
    private Picture canvas;

    /**
     * The overlays of the current cues.
     */
    private final List<VideoOverlay> shown = new ArrayList<>();

    /**
     * The cues shown at the current frame, reused from frame to frame.
     */
    private final List<SubtitleCue> active = new ArrayList<>();

    /**
     * Constructs a step.
     *
     * @param next the receiver of the drawn frames
     * @param cues the cues known before the first frame, with times on the input timeline in
     * microseconds, or {@code null} without burned-in subtitles
     * @param renderer the renderer of the cues, or {@code null} without burned-in subtitles
     * @param watermark the watermark, or {@code null} for none
     * @param watermarkOptions the placement of the watermark
     * @param conversion the options of the conversion of the drawn colors to the frame color
     * @param timeBase the time base of the frame times
     * @param start the start of the kept range in {@code timeBase}
     */
    OverlayStep(FrameSink next, List<SubtitleCue> cues, SubtitleRenderer renderer, Picture watermark,
                WatermarkOptions watermarkOptions, ColorTransformOptions conversion, Rational timeBase, long start) {
        this.next = next;
        this.cues = cues == null ? null : new ArrayList<>(cues);
        this.renderer = renderer;
        this.watermark = watermark;
        this.watermarkOptions = watermarkOptions;
        this.conversion = conversion;
        this.timeBase = timeBase;
        this.start = start;
        this.unsorted = true;
    }

    /**
     * Adds a cue that arrived during the transcode.
     *
     * @param cue the cue, with times on the input timeline in microseconds
     */
    void addCue(SubtitleCue cue) {
        if (cues != null) {
            cues.add(cue);
            unsorted = true;
        }
    }

    @Override
    public void accept(Picture picture, long time, long duration, FieldOrder scan) throws IOException, MediaException,
            InterruptedException {
        if (watermark != null && mark == null) {
            mark = prepareWatermark(picture);
        }
        var overlays = active(timeBase.toMicros(time + start), picture);
        if (overlays.isEmpty() && (mark == null || mark.isEmpty())) {
            next.accept(picture, time, duration, scan);
            return;
        }
        canvas = PictureCopy.copy(picture, canvas);
        for (var overlay : overlays) {
            overlay.apply(canvas);
        }
        if (mark != null) {
            mark.apply(canvas);
        }
        next.accept(canvas, time, duration, scan);
    }

    /**
     * Returns the drawn cues shown at a time, drawing them again when the cues shown changed or one of
     * them is animated.
     *
     * @param micros the time on the input timeline, in microseconds
     * @param template a frame of the size and color the cues are drawn for
     * @return the overlays to apply, in order
     */
    private List<VideoOverlay> active(long micros, Picture template) throws MediaException {
        if (cues == null || cues.isEmpty()) {
            shown.clear();
            return shown;
        }
        if (unsorted) {
            cues.sort(Comparator.comparingLong(SubtitleCue::startMicros));
            unsorted = false;
        }
        active.clear();
        for (var cue : cues) {
            if (cue.startMicros() > micros) {
                break;
            }
            if (cue.endMicros() > micros) {
                active.add(cue);
            }
        }
        if (!animated && sameCues(active, drawnCues) && template.width() == drawnWidth
                && template.height() == drawnHeight) {
            return shown;
        }
        shown.clear();
        drawnCues.clear();
        drawnCues.addAll(active);
        drawnWidth = template.width();
        drawnHeight = template.height();
        animated = false;
        for (var cue : active) {
            animated |= renderer.isAnimated(cue);
        }
        if (active.isEmpty()) {
            return shown;
        }
        var color = VideoOverlay.colorOf(template);
        // on standard-dynamic-range Y'CbCr video the subtitle colors are the video's own signals, reaching
        // Y'CbCr through the matrix the script names (libass's YCbCr Matrix rules); on RGB and HDR video they
        // are sRGB colors converted as other marks are
        var signals = color != null && !color.transfer().isHdr();
        var scriptColor = signals ? renderer.colorMatrix().orElse(null) : null;
        for (var bitmap : renderer.render(active, micros, template.width(), template.height())) {
            var picture = scriptColor == null ? bitmap.picture() : convertMatrix(bitmap.picture(), scriptColor, color);
            shown.add(new VideoOverlay(picture, bitmap.x(), bitmap.y(), CompositeOptions.defaults(), template,
                    conversion, signals));
        }
        return shown;
    }

    /**
     * Converts the colors of a drawn cue so that, placed on video of one Y'CbCr matrix and range, they
     * give the Y'CbCr values another matrix and range give them: each color is converted to Y'CbCr codes
     * with the script's matrix and range, and back to R'G'B' with the video's.
     *
     * @param picture the drawing, 8-bit RGBA with straight alpha
     * @param script the matrix and range of the script's colors
     * @param video the color of the video
     * @return the converted drawing, 16-bit RGBA with the same alpha
     */
    private static Picture convertMatrix(RgbaPicture picture, ColorInfo script, ColorInfo video) {
        if (script.matrix() == video.matrix() && script.range() == video.range()) {
            return picture;
        }
        var from = YcbcrModel.of(script);
        var to = YcbcrModel.of(video);
        var result = Rgba16Picture.allocate(picture.width(), picture.height(), true);
        var source = picture.pixels();
        var target = result.pixels();
        var ycc = new double[3];
        var rgb = new double[3];
        var cache = new java.util.HashMap<Integer, long[]>();
        for (var y = 0; y < picture.height(); y++) {
            for (var x = 0; x < picture.width(); x++) {
                var in = y * picture.stride() + 4 * x;
                var out = y * result.stride() + 4 * x;
                var alpha = source[in + 3] & 0xFF;
                target[out + 3] = (short) (alpha * 257);
                if (alpha == 0) {
                    continue;
                }
                var key = (source[in] & 0xFF) << 16 | (source[in + 1] & 0xFF) << 8 | source[in + 2] & 0xFF;
                var converted = cache.get(key);
                if (converted == null) {
                    from.toYcbcr((source[in] & 0xFF) / 255.0, (source[in + 1] & 0xFF) / 255.0,
                            (source[in + 2] & 0xFF) / 255.0, ycc);
                    var luma = decode(encode(ycc[0], false, script.range()), false, video.range());
                    var cb = decode(encode(ycc[1], true, script.range()), true, video.range());
                    var cr = decode(encode(ycc[2], true, script.range()), true, video.range());
                    to.toRgb(luma, cb, cr, rgb);
                    converted = new long[]{channel(rgb[0]), channel(rgb[1]), channel(rgb[2])};
                    cache.put(key, converted);
                }
                for (var channel = 0; channel < 3; channel++) {
                    target[out + channel] = (short) converted[channel];
                }
            }
        }
        return result;
    }

    /**
     * {@return an 8-bit code of a luma or color difference signal, unrounded}
     */
    private static double encode(double signal, boolean chroma, ColorRange range) {
        if (range == ColorRange.LIMITED) {
            return chroma ? 128 + 224 * signal : 16 + 219 * signal;
        }
        return chroma ? 128 + 255 * signal : 255 * signal;
    }

    /**
     * {@return the signal of an 8-bit code of a luma or color difference}
     */
    private static double decode(double code, boolean chroma, ColorRange range) {
        if (range == ColorRange.LIMITED) {
            return chroma ? (code - 128) / 224 : (code - 16) / 219;
        }
        return chroma ? (code - 128) / 255 : code / 255;
    }

    /**
     * {@return a signal as a 16-bit channel, clamped}
     */
    private static long channel(double signal) {
        return Math.round(Math.clamp(signal, 0, 1) * 65535);
    }

    /**
     * {@return whether two lists hold the same cues, by identity, in the same order}
     *
     * @param a a list
     * @param b another list
     */
    private static boolean sameCues(List<SubtitleCue> a, List<SubtitleCue> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (var index = 0; index < a.size(); index++) {
            if (a.get(index) != b.get(index)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Prepares the watermark for frames like a template.
     *
     * @param template the first frame
     * @return the prepared watermark
     */
    private VideoOverlay prepareWatermark(Picture template) throws MediaException {
        var overlay = watermark;
        if (watermarkOptions.scale() > 0) {
            var width = (int) Math.max(1, Math.round(template.width() * watermarkOptions.scale()));
            var height = (int) Math.max(1, Math.round((double) width * overlay.height() / overlay.width()));
            overlay = ImageOps.resize(overlay, width, height, watermarkOptions.filter());
        }
        var anchor = watermarkOptions.anchor().ordinal();
        var x = offset(anchor % 3, template.width(), overlay.width(), watermarkOptions.marginX());
        var y = offset(anchor / 3, template.height(), overlay.height(), watermarkOptions.marginY());
        return new VideoOverlay(overlay, x, y, watermarkOptions.composite(), template, conversion);
    }

    /**
     * {@return the offset of an anchored span along one axis, as the image watermark computes it}
     *
     * @param position the anchored position: 0 start, 1 center, 2 end
     * @param outer the length of the frame
     * @param inner the length of the mark
     * @param margin the distance from the anchored edge
     */
    private static int offset(int position, int outer, int inner, int margin) {
        return switch (position) {
            case 0 -> margin;
            case 1 -> Math.floorDiv(outer - inner, 2);
            default -> outer - inner - margin;
        };
    }

    @Override
    public void finish(long end) throws IOException, MediaException, InterruptedException {
        next.finish(end);
    }
}
