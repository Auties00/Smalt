package com.github.auties00.smalt.image.webp.internal.anim;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AnimationFrame;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.webp.internal.riff.WebpParser;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.io.SourceReader;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.MediaSource;

import java.io.IOException;
import java.util.Arrays;

/**
 * Plays a WebP animation: decodes each {@code ANMF} frame and composites it onto the canvas.
 *
 * <p>The canvas starts fully transparent. A frame replaces the pixels of its rectangle; when it
 * is blended, its non-opaque pixels are then alpha-blended (straight alpha) over the previous
 * canvas. After display, a frame whose dispose flag is set leaves its rectangle transparent for
 * the next frame. The {@code ANIM} background color is reported by the container but, as in
 * libwebp, not used for disposal. Frames are read from the source one at a time, so memory does
 * not grow with the frame count.
 *
 * @implNote This implementation follows libwebp's {@code src/demux/anim_decode.c} with
 * {@code MODE_RGBA} output: its key-frame detection (a key frame is composited on a cleared canvas
 * instead of the previous one), its integer blending formula
 * ({@code dst_factor_a = dst_a * (256 - src_a) >> 8}, channels scaled by
 * {@code (1 << 24) / blend_a}), and its restriction of blending to the part of a row outside the
 * previous frame's rectangle when that frame was disposed.
 */
public final class WebpAnimationReader implements AnimationReader {
    /**
     * The operation the calls of this reader form, whose computing time decides how long a call keeps
     * its carrier thread.
     */
    private final ParallelBands.Operation operation = new ParallelBands.Operation();

    /**
     * The file.
     */
    private final SourceReader<IOException, InterruptedException> in;

    /**
     * The parsed structure of the file.
     */
    private final WebpParser.Layout layout;

    private final ReaderCalls<State> calls;

    /**
     * The resource bounds.
     */
    private final MediaLimits limits;

    /**
     * The canvas holding the current frame.
     */
    private final byte[] current;

    /**
     * The previous canvas after disposal.
     */
    private final byte[] previousDisposed;

    /**
     * The picture wrapping {@link #current}.
     */
    private final RgbaPicture picture;

    /**
     * Opens an animation whose layout was parsed.
     *
     * @param source the file
     * @param layout the parsed structure, an animation
     * @param limits the resource bounds
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.LimitExceeded if the canvas exceeds {@code limits}
     */
    public WebpAnimationReader(MediaSource source, WebpParser.Layout layout, MediaLimits limits)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        this.in = SourceReader.of(source, 16 * 1024);
        this.layout = layout;
        this.limits = limits;
        this.calls = new ReaderCalls<>(State::new, in);
        var width = layout.canvasWidth;
        var height = layout.canvasHeight;
        LimitChecks.checkPicture(limits, width, height);
        LimitChecks.checkAllocation(limits, (long) width * height * 4);
        this.current = new byte[width * height * 4];
        this.previousDisposed = new byte[width * height * 4];
        var hasAlpha = (layout.flags & WebpParser.FLAG_ALPHA) != 0 || !layout.framesCoverCanvas;
        this.picture = RgbaPicture.of(width, height, width * 4, current, hasAlpha);
    }

    @Override
    public int width() {
        return layout.canvasWidth;
    }

    @Override
    public int height() {
        return layout.canvasHeight;
    }

    /**
     * Returns the total number of plays stored in the {@code ANIM} chunk, unchanged.
     *
     * <p>WebP's loop count already counts plays, as Chromium's decoder reads it: {@code 1} plays
     * the animation once and {@code 0} plays it forever.
     *
     * @return the number of plays, {@code 0} meaning forever
     */
    @Override
    public int loopCount() {
        return layout.loopCount;
    }

    @Override
    public int frameCount() {
        return layout.frameCount;
    }

    /**
     * Returns the background color of the {@code ANIM} chunk.
     *
     * @return the color as {@code 0xAARRGGBB}
     */
    public int backgroundColor() {
        var bgra = layout.backgroundColor;
        return (bgra & 0xFF00FF00) | ((bgra >>> 16) & 0xFF) | ((bgra & 0xFF) << 16);
    }

    @Override
    public AnimationFrame read() throws IOException, MediaException, InterruptedException {
        return calls.call(() -> {
            if (!advance()) {
                return null;
            }
            var state = calls.state();
            var micros = state.duration * 1000L;
            var frame = new AnimationFrame(picture, state.elapsedMicros, micros);
            state.elapsedMicros += micros;
            return frame;
        });
    }

    /**
     * Composites the next frame onto the canvas.
     *
     * @return {@code true} when a frame was rendered, {@code false} at the end of the animation
     */
    private boolean advance() throws IOException, MediaException, InterruptedException {
        var state = calls.state();
        try (var _ = ParallelBands.operation(operation)) {
            if (state.failed) {
                throw new IllegalStateException("the animation reader state.failed");
            }
            if (state.rendered >= layout.frameCount) {
                return false;
            }
            try {
                var frame = state.cursor.next(in, layout);
                if (frame == null) {
                    return false;
                }
                render(frame);
                return true;
            } catch (MediaException exception) {
                state.failed = true;
                throw exception;
            }
        }
    }

    /**
     * Decodes and composites one frame.
     *
     * @param frame the frame header
     */
    private void render(WebpParser.Frame frame) throws IOException, MediaException, InterruptedException {
        var state = calls.state();
        var width = layout.canvasWidth;
        var height = layout.canvasHeight;
        var stride = width * 4;
        LimitChecks.checkFrames(limits, state.rendered + 1L);
        var keyFrame = isKeyFrame(frame);
        if (keyFrame) {
            Arrays.fill(current, (byte) 0);
        } else {
            System.arraycopy(previousDisposed, 0, current, 0, current.length);
        }
        FrameDecoder.decodeInto(in, frame.image(), frame.lossless(), frame.alpha(), frame.width(), frame.height(),
                limits, current, frame.yOffset() * stride + frame.xOffset() * 4, stride, true);
        if (state.rendered > 0 && frame.blend() && !keyFrame) {
            if (!state.previous.disposeBackground()) {
                for (var y = 0; y < frame.height(); y++) {
                    var offset = ((frame.yOffset() + y) * width + frame.xOffset()) * 4;
                    blendRow(current, previousDisposed, offset, frame.width());
                }
            } else {
                for (var y = 0; y < frame.height(); y++) {
                    var canvasY = frame.yOffset() + y;
                    blendOutsidePrevious(frame, canvasY, width);
                }
            }
        }
        state.previous = frame;
        state.previousWasKeyFrame = keyFrame;
        System.arraycopy(current, 0, previousDisposed, 0, current.length);
        if (frame.disposeBackground()) {
            for (var y = 0; y < frame.height(); y++) {
                var offset = ((frame.yOffset() + y) * width + frame.xOffset()) * 4;
                Arrays.fill(previousDisposed, offset, offset + frame.width() * 4, (byte) 0);
            }
        }
        state.duration = frame.duration();
        ++state.rendered;
    }

    /**
     * Decodes the first frame of an animation, composited onto a transparent canvas as {@link #read()} composites
     * it.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param in the reader of the file
     * @param layout the parsed layout of an animated file
     * @param limits the resource bounds
     * @return the canvas of the first frame
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the animation holds no frame or the frame is invalid
     * @throws MediaException.Unsupported if the frame uses a feature the decoder lacks
     * @throws MediaException.LimitExceeded if the canvas exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws Y if the thread is interrupted while it waits for the input
     * @throws InterruptedException if the thread is interrupted
     */
    public static <X extends Exception, Y extends Exception> RgbaPicture firstFrame(SourceReader<X, Y> in,
                                                                                   WebpParser.Layout layout,
                                                                                   MediaLimits limits)
            throws X, MediaException, Y, InterruptedException {
        var width = layout.canvasWidth;
        var height = layout.canvasHeight;
        LimitChecks.checkPicture(limits, width, height);
        LimitChecks.checkAllocation(limits, (long) width * height * 4);
        var frame = new WebpParser.AnimationCursor().next(in, layout);
        if (frame == null) {
            throw new MediaException.Malformed("animation holds no frame");
        }
        LimitChecks.checkFrames(limits, 1);
        var canvas = new byte[width * height * 4];
        var stride = width * 4;
        FrameDecoder.decodeInto(in, frame.image(), frame.lossless(), frame.alpha(), frame.width(), frame.height(),
                limits, canvas, frame.yOffset() * stride + frame.xOffset() * 4, stride, true);
        var hasAlpha = (layout.flags & WebpParser.FLAG_ALPHA) != 0 || !layout.framesCoverCanvas;
        return RgbaPicture.of(width, height, stride, canvas, hasAlpha);
    }

    /**
     * Returns whether a frame can be composited on a cleared canvas.
     *
     * @param frame the frame header
     * @return whether it is a key frame
     */
    private boolean isKeyFrame(WebpParser.Frame frame) {
        var state = calls.state();
        if (state.rendered == 0) {
            return true;
        }
        if ((!frame.hasAlpha() || !frame.blend()) && isFullFrame(frame)) {
            return true;
        }
        return state.previous.disposeBackground() && (isFullFrame(state.previous) || state.previousWasKeyFrame);
    }

    /**
     * Returns whether a frame covers the whole canvas.
     *
     * @param frame the frame header
     * @return whether its size equals the canvas size
     */
    private boolean isFullFrame(WebpParser.Frame frame) {
        return frame.width() == layout.canvasWidth && frame.height() == layout.canvasHeight;
    }

    /**
     * Blends the parts of one canvas row of a frame that lie outside the disposed rectangle of
     * the previous frame.
     *
     * @param frame the current frame
     * @param canvasY the canvas row
     * @param width the canvas width
     */
    private void blendOutsidePrevious(WebpParser.Frame frame, int canvasY, int width) {
        var state = calls.state();
        var previous = state.previous;
        var srcMaxX = frame.xOffset() + frame.width();
        var dstMaxX = previous.xOffset() + previous.width();
        var dstMaxY = previous.yOffset() + previous.height();
        if (canvasY < previous.yOffset() || canvasY >= dstMaxY || frame.xOffset() >= dstMaxX || srcMaxX <= previous.xOffset()) {
            blendRow(current, previousDisposed, (canvasY * width + frame.xOffset()) * 4, frame.width());
            return;
        }
        if (frame.xOffset() < previous.xOffset()) {
            blendRow(current, previousDisposed, (canvasY * width + frame.xOffset()) * 4, previous.xOffset() - frame.xOffset());
        }
        if (srcMaxX > dstMaxX) {
            blendRow(current, previousDisposed, (canvasY * width + dstMaxX) * 4, srcMaxX - dstMaxX);
        }
    }

    /**
     * Blends the non-opaque pixels of a run over the corresponding pixels of another canvas.
     *
     * @param src the canvas holding the frame pixels, updated in place
     * @param dst the canvas blended under them
     * @param offset the index of the first byte of the run
     * @param count the number of pixels
     */
    static void blendRow(byte[] src, byte[] dst, int offset, int count) {
        for (var i = 0; i < count; i++) {
            var p = offset + (i << 2);
            var srcA = src[p + 3] & 0xFF;
            if (srcA == 0xFF) {
                continue;
            }
            if (srcA == 0) {
                src[p] = dst[p];
                src[p + 1] = dst[p + 1];
                src[p + 2] = dst[p + 2];
                src[p + 3] = dst[p + 3];
                continue;
            }
            var dstA = dst[p + 3] & 0xFF;
            var dstFactorA = (dstA * (256 - srcA)) >> 8;
            var blendA = srcA + dstFactorA;
            var scale = (1L << 24) / blendA;
            for (var c = 0; c < 3; c++) {
                var unscaled = (src[p + c] & 0xFF) * srcA + (dst[p + c] & 0xFF) * dstFactorA;
                src[p + c] = (byte) ((unscaled * scale) >>> 24);
            }
            src[p + 3] = (byte) blendA;
        }
    }

    /**
     * Leaves the underlying source open and does nothing else: the reader owns no threads, and no
     * work of it runs once a call to {@link #advance()} has returned.
     */
    @Override
    public void close() {
    }

    /**
     * Where the reader is.
     */
    static final class State implements ReaderState<State> {
        /**
         * Where the chunks go on.
         */
        private final WebpParser.AnimationCursor cursor = new WebpParser.AnimationCursor();

        /**
         * The last frame rendered, or {@code null}.
         */
        private WebpParser.Frame previous;

        /**
         * Whether that frame did not depend on the ones before it.
         */
        private boolean previousWasKeyFrame;

        /**
         * The number of frames rendered.
         */
        private int rendered;

        /**
         * The duration of the last frame in milliseconds.
         */
        private int duration;

        /**
         * The time at which the next frame starts.
         */
        private long elapsedMicros;

        /**
         * Whether a frame was corrupt.
         */
        private boolean failed;

        @Override
        public void copyFrom(State from) {
            cursor.copyFrom(from.cursor);
            previous = from.previous;
            previousWasKeyFrame = from.previousWasKeyFrame;
            rendered = from.rendered;
            duration = from.duration;
            elapsedMicros = from.elapsedMicros;
            failed = from.failed;
        }
    }
}
