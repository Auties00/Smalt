package com.github.auties00.smalt.image.png;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AnimationFrame;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.task.ParallelBands;

import java.io.IOException;
import java.util.Arrays;

/**
 * Reads the frames of an APNG, or the single frame of a static PNG, composited onto the canvas.
 *
 * <p>The canvas has the {@code IHDR} size and starts fully transparent black. Each frame is
 * decoded into a frame buffer, its region is saved first when its dispose operation is
 * {@code PREVIOUS}, and it is written onto the canvas with its blend operation; the frame's
 * disposal is applied when the next frame is requested. A first frame whose dispose operation is
 * {@code PREVIOUS} is treated as {@code BACKGROUND} (PNG 3rd edition 11.3.6.2). When the first
 * {@code fcTL} follows {@code IDAT}, the static image is not part of the animation and is
 * skipped.
 *
 * <p>Sequence numbers must run from 0 without gaps across {@code fcTL} and {@code fdAT}; frame
 * regions must lie inside the canvas; the default image's frame must cover the whole canvas; any
 * violation, a truncated or corrupt frame, or an {@code fcTL}/{@code fdAT} CRC mismatch raises
 * {@link MediaException.Malformed}. Frames beyond the count declared by {@code acTL} are ignored;
 * when the datastream holds fewer, the animation ends after the last one present. A missing
 * {@code IEND} is tolerated.
 *
 * <p>{@code OVER} is straight-alpha Porter-Duff compositing in 8-bit integers. With source
 * alpha {@code sa} and canvas alpha {@code da}: a source pixel with {@code sa = 0} leaves the
 * canvas unchanged; one with {@code sa = 255}, or over a canvas pixel with {@code da = 0}, is
 * copied; over an opaque canvas pixel each color becomes
 * {@code round((src * sa + dst * (255 - sa)) / 255)}, the integer form of the PNG 3rd edition
 * 13.16 compositing equation; over a translucent canvas pixel the alpha becomes
 * {@code sa + round((255 - sa) * da / 255)} and each color
 * {@code floor((src * sa + floor(dst * da * (255 - sa) / 255)) / alpha)}.
 *
 * <p>A 16-bit datastream read with 16-bit frames keeps its samples on a canvas of packed 16-bit
 * RGBA. Its {@code OVER} is the same equation evaluated exactly and rounded to the nearest
 * integer, halves up: with {@code m = 65535}, a source pixel with {@code sa = 0} leaves the canvas
 * unchanged, one with {@code sa = m} or over a canvas pixel with {@code da = 0} is copied, and
 * otherwise, with {@code w = sa * m + da * (m - sa)}, the alpha becomes {@code round(w / m)} and
 * each color {@code round((src * sa * m + dst * da * (m - sa)) / w)}.
 *
 * @implNote This implementation's rounding for {@code OVER} was chosen to agree bit for bit with
 * the APNG decoder of ffmpeg, the test oracle (measured on randomized pixel pairs covering every
 * alpha combination), so that composited frames can be compared exactly. The specification
 * fixes only the real-valued equation.
 */
final class ApngAnimationReader implements AnimationReader {
    /**
     * The operation the calls of this reader form, whose computing time decides how long a call keeps
     * its carrier thread.
     */
    private final ParallelBands.Operation operation = new ParallelBands.Operation();

    /**
     * The chunk reader, positioned inside the datastream.
     */
    private final PngReader<IOException, InterruptedException> reader;

    private final ReaderCalls<State> calls;

    /**
     * The pixel decoder shared by every frame.
     */
    private final PngPixelDecoder pixels;

    /**
     * The composited canvas handed out by {@link #frame()}: an {@link RgbaPicture}, or an
     * {@link Rgba16Picture} when {@link #wide} is set.
     */
    private final Picture canvas;

    /**
     * The canvas samples of an 8-bit canvas, or {@code null}.
     */
    private final byte[] canvasPixels;

    /**
     * The canvas samples of a 16-bit canvas, or {@code null}.
     */
    private final short[] canvasWide;

    /**
     * Whether the frames keep the 16 bits of a 16-bit datastream.
     */
    private final boolean wide;

    /**
     * The canvas width.
     */
    private final int width;

    /**
     * The canvas height.
     */
    private final int height;

    /**
     * Whether the datastream is an APNG rather than a static PNG.
     */
    private final boolean animated;

    /**
     * The number of frames declared.
     */
    private final int frameCount;

    /**
     * The number of plays declared, {@code 0} for forever.
     */
    private final int loopCount;

    /**
     * The decoded pixels of the current frame of an 8-bit canvas, before blending.
     */
    private byte[] frameBuffer;

    /**
     * The decoded pixels of the current frame of a 16-bit canvas, before blending.
     */
    private short[] frameWide;

    /**
     * The canvas region saved for a {@code PREVIOUS} disposal: a {@code byte[]}, or a
     * {@code short[]} for a 16-bit canvas.
     */
    private Object saved;

    /**
     * Constructs a reader over a datastream whose prelude has been read.
     *
     * @param reader the chunk reader, positioned at the start of the image data
     * @param limits the limits checked before allocating
     * @param highBitDepth whether a 16-bit datastream keeps its 16 bits
     * @throws MediaException.Malformed if the APNG chunks before {@code IDAT} are invalid
     * @throws MediaException.LimitExceeded if the canvas or frame count exceeds the limits
     */
    ApngAnimationReader(PngReader<IOException, InterruptedException> reader, MediaLimits limits, boolean highBitDepth)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        var header = reader.header();
        this.reader = reader;
        this.calls = new ReaderCalls<>(State::new, reader.in());
        reader.placeIn(calls.state().place);
        this.width = header.width();
        this.height = header.height();
        this.wide = highBitDepth && header.bitDepth() == 16;
        LimitChecks.checkPicture(limits, width, height);
        LimitChecks.checkAllocation(limits, (long) width * height * (wide ? 8 : 4));
        this.animated = reader.animated();
        if (animated) {
            if (reader.animationError() != null) {
                throw new MediaException.Malformed("invalid APNG: " + reader.animationError());
            }
            LimitChecks.checkFrames(limits, reader.animationFrames());
            var control = reader.defaultFrameControl();
            if (control != null) {
                reader.checkSequence(control.sequence());
                if (control.x() != 0 || control.y() != 0 || control.width() != width || control.height() != height) {
                    throw new MediaException.Malformed("APNG default image frame does not cover the canvas");
                }
                control.validate(width, height);
            }
            this.frameCount = reader.animationFrames();
            this.loopCount = reader.animationPlays();
        } else {
            this.frameCount = 1;
            this.loopCount = 1;
        }
        var alpha = animated || reader.hasAlpha();
        if (wide) {
            var picture = Rgba16Picture.allocate(width, height, alpha);
            this.canvas = picture;
            this.canvasPixels = null;
            this.canvasWide = picture.pixels();
        } else {
            var picture = RgbaPicture.allocate(width, height, alpha);
            this.canvas = picture;
            this.canvasPixels = picture.pixels();
            this.canvasWide = null;
        }
        this.pixels = new PngPixelDecoder(header,
                PngRowConverter.of(header, reader.palette(), reader.paletteSize(), reader.transparencyKey()),
                PngFilterKernel.INSTANCE);
    }

    @Override
    public int width() {
        return width;
    }

    @Override
    public int height() {
        return height;
    }

    @Override
    public int loopCount() {
        return loopCount;
    }

    @Override
    public int frameCount() {
        return frameCount;
    }

    @Override
    public AnimationFrame read() throws IOException, MediaException, InterruptedException {
        return calls.call(() -> {
            if (!advance()) {
                return null;
            }
            var state = calls.state();
            var micros = state.duration * 1000L;
            var frame = new AnimationFrame(canvas, state.elapsedMicros, micros);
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
            if (state.ended) {
                return false;
            }
            try {
                if (renderNext()) {
                    return true;
                }
                state.ended = true;
                return false;
            } catch (MediaException exception) {
                state.ended = true;
                throw exception;
            }
        }
    }

    /**
     * Renders the next frame onto the canvas.
     *
     * @return {@code true} when a frame was rendered, {@code false} at the end
     */
    private boolean renderNext() throws IOException, MediaException, InterruptedException {
        var state = calls.state();
        reader.restartChecksum();
        if (!animated) {
            if (state.index == 1) {
                return false;
            }
            if (wide) {
                pixels.decodeWide(reader, width, height, canvasWide, 0, width * 4);
            } else {
                pixels.decode(reader, width, height, canvasPixels, 0, width * 4);
            }
            state.index = 1;
            state.duration = 0;
            return true;
        }
        if (state.index >= frameCount) {
            return false;
        }
        ApngFrameControl control;
        if (state.index == 0 && reader.defaultFrameControl() != null) {
            control = reader.defaultFrameControl();
        } else {
            if (state.index == 0) {
                reader.drainImageData();
            }
            control = nextFrameControl();
            if (control == null) {
                return false;
            }
            control.validate(width, height);
            reader.beginFrameData();
        }
        var frameWidth = (int) control.width();
        var frameHeight = (int) control.height();
        var dispose = control.dispose();
        if (state.index == 0 && dispose == ApngFrameControl.DISPOSE_PREVIOUS) {
            dispose = ApngFrameControl.DISPOSE_BACKGROUND;
        }
        var frameSamples = frameWidth * frameHeight * 4;
        if (wide && (frameWide == null || frameWide.length < frameSamples)) {
            frameWide = new short[frameSamples];
        } else if (!wide && (frameBuffer == null || frameBuffer.length < frameSamples)) {
            frameBuffer = new byte[frameSamples];
        }
        if (wide) {
            pixels.decodeWide(reader, frameWidth, frameHeight, frameWide, 0, frameWidth * 4);
        } else {
            pixels.decode(reader, frameWidth, frameHeight, frameBuffer, 0, frameWidth * 4);
        }
        if (state.index > 0 || reader.defaultFrameControl() == null) {
            pixels.checkEnd(reader);
        }
        reader.drainImageData();
        // nothing waits from here on: an interrupted call has not touched the canvas
        if (state.previous != null) {
            dispose();
        }
        if (dispose == ApngFrameControl.DISPOSE_PREVIOUS) {
            saveRegion(control);
        }
        if (control.blend() == ApngFrameControl.BLEND_OVER && state.index > 0) {
            if (wide) {
                blendOverWide(control);
            } else {
                blendOver(control);
            }
        } else {
            blendSource(control);
        }
        state.previous = control;
        state.previousDispose = dispose;
        state.duration = control.durationMillis();
        state.index++;
        return true;
    }

    /**
     * Reads chunks up to the next {@code fcTL} and parses it.
     *
     * @return the frame control, or {@code null} at {@code IEND} or the end of the input
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if a chunk is misplaced, corrupt or out of sequence
     * @throws MediaException.Unsupported.Feature if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws InterruptedException if the thread is interrupted
     */
    private ApngFrameControl nextFrameControl()
            throws IOException, MediaException.Malformed, MediaException.Unsupported.Feature,
                   MediaException.LimitExceeded, InterruptedException {
        while (reader.nextChunk()) {
            switch (reader.chunkType()) {
                case PngChunks.FCTL -> {
                    if (reader.chunkLength() != ApngFrameControl.LENGTH) {
                        throw new MediaException.Malformed("fcTL has invalid length " + reader.chunkLength());
                    }
                    var data = reader.readChunk(false);
                    if (data == null) {
                        throw new MediaException.Malformed("CRC mismatch in fcTL");
                    }
                    var control = ApngFrameControl.parse(data);
                    reader.checkSequence(control.sequence());
                    return control;
                }
                case PngChunks.IEND -> {
                    return null;
                }
                case PngChunks.FDAT -> throw new MediaException.Malformed("fdAT chunk without a preceding fcTL");
                case PngChunks.IDAT -> throw new MediaException.Malformed("IDAT chunks are not consecutive");
                default -> reader.skipUnknown();
            }
        }
        return null;
    }

    /**
     * Applies the disposal of the last rendered frame.
     */
    private void dispose() {
        var previous = calls.state().previous;
        var x = (int) previous.x();
        var y = (int) previous.y();
        var frameWidth = (int) previous.width();
        var frameHeight = (int) previous.height();
        var rowSamples = frameWidth * 4;
        switch (calls.state().previousDispose) {
            case ApngFrameControl.DISPOSE_BACKGROUND -> {
                for (var row = 0; row < frameHeight; row++) {
                    var start = ((y + row) * width + x) * 4;
                    if (wide) {
                        Arrays.fill(canvasWide, start, start + rowSamples, (short) 0);
                    } else {
                        Arrays.fill(canvasPixels, start, start + rowSamples, (byte) 0);
                    }
                }
            }
            case ApngFrameControl.DISPOSE_PREVIOUS -> {
                for (var row = 0; row < frameHeight; row++) {
                    System.arraycopy(saved, row * rowSamples, canvasSamples(), ((y + row) * width + x) * 4,
                            rowSamples);
                }
            }
            default -> {
            }
        }
    }

    /**
     * Saves the canvas region a frame covers, for its {@code PREVIOUS} disposal.
     *
     * @param control the frame control
     */
    private void saveRegion(ApngFrameControl control) {
        var x = (int) control.x();
        var y = (int) control.y();
        var frameHeight = (int) control.height();
        var rowSamples = (int) control.width() * 4;
        var size = rowSamples * frameHeight;
        if (wide && (!(saved instanceof short[] samples) || samples.length < size)) {
            saved = new short[size];
        } else if (!wide && (!(saved instanceof byte[] samples) || samples.length < size)) {
            saved = new byte[size];
        }
        for (var row = 0; row < frameHeight; row++) {
            System.arraycopy(canvasSamples(), ((y + row) * width + x) * 4, saved, row * rowSamples, rowSamples);
        }
    }

    /**
     * Returns the canvas sample array.
     *
     * @return the {@code byte[]} of an 8-bit canvas or the {@code short[]} of a 16-bit one
     */
    private Object canvasSamples() {
        return wide ? canvasWide : canvasPixels;
    }

    /**
     * Replaces the frame region of the canvas with the frame.
     *
     * @param control the frame control
     */
    private void blendSource(ApngFrameControl control) {
        var x = (int) control.x();
        var y = (int) control.y();
        var frameHeight = (int) control.height();
        var rowSamples = (int) control.width() * 4;
        Object source = wide ? frameWide : frameBuffer;
        for (var row = 0; row < frameHeight; row++) {
            System.arraycopy(source, row * rowSamples, canvasSamples(), ((y + row) * width + x) * 4, rowSamples);
        }
    }

    /**
     * Composites the frame over its region of the canvas with the formula described on the class.
     *
     * @param control the frame control
     */
    private void blendOver(ApngFrameControl control) {
        var x = (int) control.x();
        var y = (int) control.y();
        var frameWidth = (int) control.width();
        var frameHeight = (int) control.height();
        var source = frameBuffer;
        var target = canvasPixels;
        for (var row = 0; row < frameHeight; row++) {
            var s = row * frameWidth * 4;
            var t = ((y + row) * width + x) * 4;
            for (var column = 0; column < frameWidth; column++, s += 4, t += 4) {
                var sourceAlpha = source[s + 3] & 0xFF;
                if (sourceAlpha == 0) {
                    continue;
                }
                var targetAlpha = target[t + 3] & 0xFF;
                if (sourceAlpha == 0xFF || targetAlpha == 0) {
                    target[t] = source[s];
                    target[t + 1] = source[s + 1];
                    target[t + 2] = source[s + 2];
                    target[t + 3] = source[s + 3];
                    continue;
                }
                var inverse = 255 - sourceAlpha;
                if (targetAlpha == 0xFF) {
                    target[t] = (byte) (((source[s] & 0xFF) * sourceAlpha + (target[t] & 0xFF) * inverse + 127) / 255);
                    target[t + 1] = (byte) (((source[s + 1] & 0xFF) * sourceAlpha + (target[t + 1] & 0xFF) * inverse + 127) / 255);
                    target[t + 2] = (byte) (((source[s + 2] & 0xFF) * sourceAlpha + (target[t + 2] & 0xFF) * inverse + 127) / 255);
                    continue;
                }
                var weight = targetAlpha * inverse;
                var alpha = sourceAlpha + (weight * 2 + 255) / 510;
                target[t] = (byte) (((source[s] & 0xFF) * sourceAlpha + (target[t] & 0xFF) * weight / 255) / alpha);
                target[t + 1] = (byte) (((source[s + 1] & 0xFF) * sourceAlpha + (target[t + 1] & 0xFF) * weight / 255) / alpha);
                target[t + 2] = (byte) (((source[s + 2] & 0xFF) * sourceAlpha + (target[t + 2] & 0xFF) * weight / 255) / alpha);
                target[t + 3] = (byte) alpha;
            }
        }
    }

    /**
     * Composites a 16-bit frame over its region of the canvas with the exact formula described on
     * the class.
     *
     * @param control the frame control
     */
    private void blendOverWide(ApngFrameControl control) {
        var x = (int) control.x();
        var y = (int) control.y();
        var frameWidth = (int) control.width();
        var frameHeight = (int) control.height();
        var source = frameWide;
        var target = canvasWide;
        for (var row = 0; row < frameHeight; row++) {
            var s = row * frameWidth * 4;
            var t = ((y + row) * width + x) * 4;
            for (var column = 0; column < frameWidth; column++, s += 4, t += 4) {
                long sourceAlpha = source[s + 3] & 0xFFFF;
                if (sourceAlpha == 0) {
                    continue;
                }
                long targetAlpha = target[t + 3] & 0xFFFF;
                if (sourceAlpha == 0xFFFF || targetAlpha == 0) {
                    System.arraycopy(source, s, target, t, 4);
                    continue;
                }
                var sourceWeight = sourceAlpha * 0xFFFF;
                var targetWeight = targetAlpha * (0xFFFF - sourceAlpha);
                var weight = sourceWeight + targetWeight;
                for (var channel = 0; channel < 3; channel++) {
                    var sum = (source[s + channel] & 0xFFFF) * sourceWeight
                            + (target[t + channel] & 0xFFFF) * targetWeight;
                    target[t + channel] = (short) ((sum * 2 + weight) / (weight * 2));
                }
                target[t + 3] = (short) ((weight * 2 + 0xFFFF) / (0xFFFF * 2));
            }
        }
    }

    /**
     * Releases the native zlib state; the source is not closed.
     */
    @Override
    public void close() {
        calls.state().ended = true;
        pixels.close();
    }

    /**
     * Where the reader is and what the canvas holds.
     */
    static final class State implements ReaderState<State> {
        /**
         * Where the chunks go on.
         */
        private final PngReader.Place place = new PngReader.Place();

        /**
         * The control of the last frame on the canvas, or {@code null}.
         */
        private ApngFrameControl previous;

        /**
         * How the last frame is disposed of.
         */
        private int previousDispose;

        /**
         * The number of frames returned.
         */
        private int index;

        /**
         * Whether there is no further frame, or the last one was corrupt.
         */
        private boolean ended;

        /**
         * The duration of the last frame in milliseconds.
         */
        private int duration;

        /**
         * The time at which the next frame starts.
         */
        private long elapsedMicros;

        @Override
        public void copyFrom(State from) {
            place.copyFrom(from.place);
            previous = from.previous;
            previousDispose = from.previousDispose;
            index = from.index;
            ended = from.ended;
            duration = from.duration;
            elapsedMicros = from.elapsedMicros;
        }
    }
}
