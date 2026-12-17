package com.github.auties00.smalt.container;

import com.github.auties00.smalt.io.MediaSink;

import java.io.IOException;

/**
 * Receives the segments of a segmented output, one sink per segment.
 *
 * <p>Muxers that cut their output into segments, for adaptive streaming, call {@link #open(Segment)} once
 * per segment, in order, from the thread that writes to the muxer.
 *
 * <p>Interrupts. A segment whose writing is interrupted is closed unfinished and opened again, with an equal
 * {@link Segment}, before any later one: by the same call of the muxer when that call goes on, else by its next call.
 * A {@link Muxer#finish() finish()} that ends with {@link InterruptedException}
 * may have written segments already; the next call of the muxer opens them again. A segment opened again is written
 * whole, so the sink replaces what it holds of it.
 */
@FunctionalInterface
public interface SegmentSink {
    /**
     * Returns the sink a segment is written to.
     *
     * <p>The muxer writes the whole segment, {@link Segment#size()} bytes, to the returned sink, then
     * {@linkplain MediaSink#finish() finishes} and closes it. A segment opened again after an interrupt replaces
     * everything written for it before.
     *
     * @param segment the description of the segment about to be written
     * @return the sink
     * @throws IOException if the sink cannot be opened
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    MediaSink open(Segment segment) throws IOException, InterruptedException;
}
