package com.github.auties00.smalt.image.gif;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.image.AnimationFrame;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.task.ParallelBands;
import java.io.IOException;

/**
 * Reads the images of a GIF datastream one at a time, composited onto the canvas by
 * {@link GifCanvas}.
 *
 * <p>Each frame's duration is its graphic control delay times 10 milliseconds, as stored: a zero
 * delay stays zero. The animation ends at the trailer, at the end of the input, after a truncated
 * image, or at bytes that introduce no known block; a datastream with no image yields one transparent frame of
 * duration zero. A failure while reading or decompressing an
 * image is reported by the call that reaches that image, after the images before it, as reading
 * them one at a time would. Instances are not thread-safe.
 *
 * @implNote This implementation reads images ahead in groups when the canvas is large enough and
 * decompresses the LZW data of the next group on the shared threads while the current group is
 * composited in order. The read-ahead holds at most two groups of {@link #MAX_GROUP} images and
 * {@link #GROUP_BYTES} color indices each, so memory does not depend on the number of frames.
 */
final class GifAnimationReader implements AnimationReader {
    /**
     * The operation the calls of this reader form, whose computing time decides how long a call keeps
     * its carrier thread.
     */
    private final ParallelBands.Operation operation = new ParallelBands.Operation();

    /**
     * The largest number of images read ahead and decompressed together.
     */
    private static final int MAX_GROUP = 8;

    /**
     * The most color-index bytes the images of one group may hold together, which bounds the
     * read-ahead on large canvases.
     */
    private static final long GROUP_BYTES = 8L << 20;

    /**
     * The block reader, positioned after the header.
     */
    private final GifReader<IOException, InterruptedException> reader;

    private final ReaderCalls<State> calls;

    /**
     * Whether images are read and decompressed in groups rather than one by one.
     */
    private final boolean grouped;

    /**
     * The compositing canvas.
     */
    private final GifCanvas canvas;

    /**
     * The limits the frame count is checked against.
     */
    private final MediaLimits limits;

    /**
     * The summary of the datastream.
     */
    private final GifSummary summary;

    /**
     * Constructs a reader over a datastream whose header has been read.
     *
     * @param reader the block reader, positioned after the header
     * @param summary the summary produced by {@link GifSummary#scan}
     * @param limits the limits checked while reading
     */
    GifAnimationReader(GifReader<IOException, InterruptedException> reader, GifSummary summary, MediaLimits limits) {
        this.reader = reader;
        this.summary = summary;
        this.limits = limits;
        this.canvas = new GifCanvas(summary.width(), summary.height(), summary.hasAlpha(), limits);
        var area = (long) summary.width() * summary.height();
        var ahead = (int) Math.min(Math.min(MAX_GROUP, summary.frames()), GROUP_BYTES / Math.max(1, area));
        var group = ParallelBands.bands(ahead, area * ahead);
        this.grouped = group > 1;
        this.calls = new ReaderCalls<>(State::new, reader.in());
        var state = calls.state();
        state.current = new Group(Math.max(1, group));
        state.current.count = 0;
        state.ahead = grouped ? new Group(group) : null;
        reader.placeIn(state.place);
    }

    @Override
    public int width() {
        return summary.width();
    }

    @Override
    public int height() {
        return summary.height();
    }

    /**
     * Returns how many times the animation plays in total.
     *
     * <p>The {@code NETSCAPE2.0} or {@code ANIMEXTS1.0} extension stores a repeat count: a stored
     * {@code n > 0} plays the animation {@code n + 1} times and a stored {@code 0} plays it forever. A
     * datastream without the extension plays once.
     *
     * @return the number of plays, {@code 0} meaning forever
     */
    @Override
    public int loopCount() {
        var repeats = summary.loopCount();
        if (repeats < 0) {
            return 1;
        }
        return repeats == 0 ? 0 : repeats + 1;
    }

    @Override
    public int frameCount() {
        return summary.frames();
    }

    @Override
    public AnimationFrame read() throws IOException, MediaException, InterruptedException {
        return calls.call(() -> {
            if (!advance()) {
                return null;
            }
            var state = calls.state();
            var micros = state.duration * 1000L;
            var frame = new AnimationFrame(canvas.picture(), state.elapsedMicros, micros);
            state.elapsedMicros += micros;
            return frame;
        });
    }

    /**
     * Renders the next frame onto the canvas.
     *
     * @return {@code false} at the end of the animation
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the next image is corrupt
     * @throws MediaException.LimitExceeded if the image or the frame count exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    private boolean advance() throws IOException, MediaException, InterruptedException {
        var state = calls.state();
        try (var _ = ParallelBands.operation(operation)) {
            if (state.ended) {
                return false;
            }
            if (summary.blank()) {
                state.ended = true;
                state.duration = 0;
                return true;
            }
            try {
                if (!grouped) {
                    return nextAlone();
                }
                if (state.position == state.current.count && !readGroup()) {
                    state.ended = true;
                    return false;
                }
                // nothing waits from here on: an interrupted call has not touched the canvas
                var slot = state.current.slots[state.position++];
                if (slot.readFailure != null) {
                    throw slot.readFailure;
                }
                state.index++;
                LimitChecks.checkFrames(limits, state.index);
                var frame = slot.frame;
                canvas.begin(frame);
                if (slot.decodeFailure != null) {
                    throw slot.decodeFailure;
                }
                if (slot.decoded > 0) {
                    canvas.draw(frame, slot.indices, slot.decoded);
                }
                state.duration = frame.delay * 10;
                return true;
            } catch (MediaException exception) {
                state.ended = true;
                throw exception;
            }
        }
    }

    /**
     * Reads, decompresses and composites the next image without reading ahead.
     *
     * @return {@code false} at the end of the animation
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.LimitExceeded if the content exceeds the configured limits
     * @throws InterruptedException if the thread is interrupted
     */
    private boolean nextAlone()
            throws IOException, MediaException.Malformed, MediaException.LimitExceeded, InterruptedException {
        var state = calls.state();
        var frame = state.current.slots[0].frame;
        if (!reader.nextFrame(frame, true)) {
            state.ended = true;
            return false;
        }
        state.index++;
        LimitChecks.checkFrames(limits, state.index);
        canvas.draw(frame);
        state.duration = frame.delay * 10;
        return true;
    }

    /**
     * Makes the next group the current one and starts decompressing the group after it on the shared threads, whose
     * blocks are read by the calling thread. A step that an interrupt ends is made again by the next call.
     *
     * @return {@code false} when no image is left
     * @throws IOException if reading the source fails
     * @throws InterruptedException if the thread is interrupted
     */
    private boolean readGroup() throws IOException, InterruptedException {
        var state = calls.state();
        var next = state.ahead;
        fill(next);
        next.decompress(limits);
        if (next.count == 0) {
            return false;
        }
        state.ahead = state.current;
        state.current = next;
        state.position = 0;
        state.ahead.count = -1;
        calls.progress();
        if (next.slots[next.count - 1].readFailure == null && next.count == next.slots.length) {
            fill(state.ahead);
            state.ahead.start(limits);
        }
        return true;
    }

    /**
     * Reads the blocks of the images of a group, unless that was done before.
     *
     * @param group the group to read
     * @throws IOException if reading the source fails
     * @throws InterruptedException if the thread is interrupted; the group is then not read
     */
    private void fill(Group group) throws IOException, InterruptedException {
        if (group.count >= 0) {
            return;
        }
        group.count = read(group.slots);
        group.decompressed = group.count == 0;
        calls.progress();
    }

    /**
     * Reads the blocks of up to a whole group of images.
     *
     * <p>A failure is recorded in its slot and ends the group, so that it is reported once every
     * image before it has been composited.
     *
     * @param group the slots to fill
     * @return the number of slots filled
     * @throws IOException if reading the source fails
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    private int read(Slot[] group) throws IOException, InterruptedException {
        var filled = 0;
        for (var s = 0; s < group.length; s++) {
            var slot = group[s];
            slot.readFailure = null;
            slot.decodeFailure = null;
            slot.decoded = 0;
            try {
                if (!reader.nextFrame(slot.frame, true)) {
                    break;
                }
            } catch (MediaException exception) {
                slot.readFailure = exception;
                return s + 1;
            }
            filled = s + 1;
        }
        return filled;
    }

    /**
     * Stops and waits for a decompression in flight; the source is not closed.
     */
    @Override
    public void close() {
        var state = calls.state();
        state.ended = true;
        if (state.ahead != null) {
            state.ahead.stop();
        }
    }

    /**
     * A run of images that are read together and decompressed concurrently.
     */
    private static final class Group {
        /**
         * The images, in order.
         */
        private final Slot[] slots;

        /**
         * The number of images read, or {@code -1} while the group is not read.
         */
        private int count = -1;

        /**
         * Whether every image read is decompressed.
         */
        private boolean decompressed;

        /**
         * The decompression in flight, or {@code null}.
         */
        private ParallelBands.InterruptiblePending<Void, RuntimeException> pending;

        /**
         * Constructs a group that is not read.
         *
         * @param size the number of slots
         */
        Group(int size) {
            this.slots = new Slot[size];
            for (var s = 0; s < size; s++) {
                slots[s] = new Slot();
            }
        }

        /**
         * Starts decompressing the images on the shared threads.
         *
         * @param limits the limits the index buffers are checked against
         */
        void start(MediaLimits limits) {
            if (!decompressed) {
                pending = ParallelBands.startInterruptibly(() -> decompressAll(limits));
            }
        }

        /**
         * Decompresses the images, or waits for the decompression in flight.
         *
         * @param limits the limits the index buffers are checked against
         * @throws InterruptedException if the thread is interrupted; the images are decompressed again later
         */
        void decompress(MediaLimits limits) throws InterruptedException {
            if (decompressed) {
                return;
            }
            var handle = pending;
            if (handle != null) {
                // an interrupt stops it
                pending = null;
                handle.join();
            } else {
                decompressAll(limits);
            }
            decompressed = true;
        }

        private void decompressAll(MediaLimits limits) throws InterruptedException {
            ParallelBands.runInterruptibly(count, band -> slots[band].decode(limits));
        }

        /**
         * Stops and waits for the decompression in flight.
         */
        void stop() {
            if (pending != null) {
                var handle = pending;
                pending = null;
                handle.cancel();
            }
        }
    }

    /**
     * One image of a group read ahead, with its decompressed color indices.
     */
    private static final class Slot {
        /**
         * The image.
         */
        private final GifFrame frame;

        /**
         * The decompressor, owned by the slot so that slots decompress concurrently.
         */
        private final GifLzwDecoder lzw;

        /**
         * The color indices, grown as needed.
         */
        private byte[] indices;

        /**
         * The number of indices the LZW data produced.
         */
        private int decoded;

        /**
         * The failure that stopped reading this image, or {@code null}.
         */
        private MediaException readFailure;

        /**
         * The failure that stopped decompressing this image, or {@code null}.
         */
        private MediaException decodeFailure;

        /**
         * Constructs an empty slot.
         */
        Slot() {
            this.frame = new GifFrame();
            this.lzw = new GifLzwDecoder();
            this.indices = new byte[0];
        }

        /**
         * Decompresses the image's LZW data, keeping a failure instead of throwing it.
         *
         * @param limits the limits the index buffer is checked against
         * @throws InterruptedException if the decoding was stopped
         */
        void decode(MediaLimits limits) throws InterruptedException {
            if (readFailure != null) {
                return;
            }
            try {
                var total = (long) frame.width * frame.height;
                if (total == 0) {
                    return;
                }
                if (indices.length < total) {
                    LimitChecks.checkAllocation(limits, total);
                    indices = new byte[(int) total];
                }
                decoded = lzw.decode(frame.data, frame.dataLength, frame.minimumCodeSize, indices, (int) total);
            } catch (MediaException exception) {
                decodeFailure = exception;
            }
        }
    }

    /**
     * Where the reader is.
     */
    static final class State implements ReaderState<State> {
        /**
         * Where the blocks go on.
         */
        private final GifReader.Place place = new GifReader.Place();

        /**
         * The images being composited.
         */
        private Group current;

        /**
         * The images after them, or {@code null} when the reader reads them one by one.
         */
        private Group ahead;

        /**
         * The place in the current group of the next image to composite.
         */
        private int position;

        /**
         * The number of frames rendered.
         */
        private int index;

        /**
         * The display time of the last frame, in milliseconds.
         */
        private int duration;

        /**
         * The time at which the next frame starts.
         */
        private long elapsedMicros;

        /**
         * Whether the animation has ended or failed.
         */
        private boolean ended;

        @Override
        public void copyFrom(State from) {
            place.copyFrom(from.place);
            current = from.current;
            ahead = from.ahead;
            position = from.position;
            index = from.index;
            duration = from.duration;
            elapsedMicros = from.elapsedMicros;
            ended = from.ended;
        }
    }
}
