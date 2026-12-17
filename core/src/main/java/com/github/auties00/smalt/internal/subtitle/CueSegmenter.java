package com.github.auties00.smalt.internal.subtitle;

import com.github.auties00.smalt.exception.MediaException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Cuts a stream of possibly overlapping cues into a gapless sequence of segments, each listing the
 * cues shown during it, the form of subtitle tracks in MP4 files.
 *
 * <p>Cues arrive in start order through {@link #offer(long, long, Object)}. A segment ends wherever
 * a cue starts or ends, so within a segment the set of shown cues is constant; a segment where no
 * cue is shown has an empty list, and the timeline starts at zero (or at the first cue, when it
 * starts earlier), so a leading gap becomes an empty segment. A cue that starts before the end of
 * the segments already emitted is clipped to start there. Memory is bounded by the cues shown at
 * once.
 *
 * <p>Instances are not thread-safe.
 *
 * @param <T> the type of the value each cue carries
 * @param <X> the exception of the output that is not an {@link IOException} or a {@link MediaException}
 */
public final class CueSegmenter<T, X extends Exception> {
    /**
     * Receives the segments.
     *
     * @param <T> the type of the value each cue carries
     * @param <X> the exception of the output
     */
    @FunctionalInterface
    public interface Output<T, X extends Exception> {
        /**
         * Receives one segment.
         *
         * @param start the segment start
         * @param end the segment end, after {@code start}
         * @param cues the values of the cues shown, in arrival order, empty in a gap; valid only
         * during the call
         * @throws IOException if writing the sink fails
         * @throws MediaException.Malformed if the data is corrupt
         * @throws MediaException.CapacityExceeded if the output cannot represent the result
         * @throws X if the output fails otherwise
         */
        void segment(long start, long end, List<T> cues)
                throws IOException, MediaException.Malformed, MediaException.CapacityExceeded, X;
    }

    /**
     * Holds a cue being shown.
     *
     * @param end the cue end
     * @param value the cue value
     * @param <T> the type of the value
     */
    private record Entry<T>(long end, T value) {
    }

    /**
     * The receiver of the segments.
     */
    private final Output<T, X> output;

    /**
     * The cues not yet ended at {@link #cursor}, in arrival order.
     */
    private final List<Entry<T>> active;

    /**
     * The values passed to the output, reused across segments.
     */
    private final List<T> shown;

    /**
     * The end of the emitted segments.
     */
    private long cursor;

    /**
     * Whether a cue was offered.
     */
    private boolean started;

    /**
     * Constructs a segmenter.
     *
     * @param output the receiver of the segments
     */
    public CueSegmenter(Output<T, X> output) {
        this.output = output;
        this.active = new ArrayList<>();
        this.shown = new ArrayList<>();
    }

    /**
     * Adds a cue, emitting the segments that end at or before its start.
     *
     * @param start the cue start
     * @param end the cue end; a cue that ends at or before its start, or at or before the emitted
     * segments, is ignored
     * @param value the value the cue carries
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws X if the output fails otherwise
     */
    public void offer(long start, long end, T value) throws IOException, MediaException.Malformed,
            MediaException.CapacityExceeded, X {
        if (!started) {
            started = true;
            cursor = Math.min(0, start);
        }
        start = Math.max(start, cursor);
        if (end <= start) {
            return;
        }
        advance(start);
        active.add(new Entry<>(end, value));
    }

    /**
     * Emits the segments up to the end of the last cue shown.
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws X if the output fails otherwise
     */
    public void finish() throws IOException, MediaException.Malformed, MediaException.CapacityExceeded,
            X {
        var last = cursor;
        for (var entry : active) {
            last = Math.max(last, entry.end());
        }
        advance(last);
    }

    /**
     * Saves the state that later calls change, for a call of a writer that may be taken back.
     *
     * @return puts the segmenter back to its state at the time of this call
     */
    public Runnable undo() {
        var cursor = this.cursor;
        var started = this.started;
        var active = List.copyOf(this.active);
        var shown = new ArrayList<>(this.shown);
        return () -> {
            this.cursor = cursor;
            this.started = started;
            this.active.clear();
            this.active.addAll(active);
            this.shown.clear();
            this.shown.addAll(shown);
        };
    }

    /**
     * {@return the end of the segments emitted so far}
     */
    public long position() {
        return cursor;
    }

    /**
     * Emits segments until the cursor reaches a time.
     *
     * @param time the time to reach, in microseconds
     */
    private void advance(long time) throws IOException, MediaException.Malformed, MediaException.CapacityExceeded,
            X {
        while (cursor < time) {
            var boundary = time;
            for (var entry : active) {
                boundary = Math.min(boundary, entry.end());
            }
            shown.clear();
            for (var entry : active) {
                shown.add(entry.value());
            }
            output.segment(cursor, boundary, shown);
            cursor = boundary;
            active.removeIf(entry -> entry.end() <= cursor);
        }
    }
}
