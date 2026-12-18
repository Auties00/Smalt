package com.github.auties00.smalt.internal.io;

import com.github.auties00.smalt.internal.task.Uninterruptible;
import com.github.auties00.smalt.io.MediaSink;

import java.io.IOException;
import java.util.Objects;

/**
 * Takes back what a one-shot write handed a sink before an interrupt ended it: a remux, a tag edit or a transcode
 * writes a whole file in one call, which then has no effect when it ends with {@link InterruptedException}.
 *
 * <p>A seekable sink is cut back to the position it had when the call began, and the next write lands there; the
 * bytes it held past that position before the call are gone too, since they could have been overwritten. A sink that
 * cannot seek cannot give bytes back: what it took stays, and the callers document it.
 */
public final class SinkRollback {
    /**
     * Prevents instantiation.
     */
    private SinkRollback() {
        throw new AssertionError();
    }

    /**
     * Cuts a seekable sink back to where a one-shot call began, after an interrupt ended the call, and clears the
     * interrupt status, which the caller then reports by throwing the exception.
     *
     * <p>An interrupt that comes while the sink is cut is answered by the exception already thrown: the cut, which
     * took nothing when it was interrupted, is made again. A failure of the sink to cut is added to the exception as
     * suppressed; an unchecked one, which only a broken sink throws, propagates with the interrupt status set.
     *
     * @param sink the sink the call wrote
     * @param start the position of the sink when the call began
     * @param interrupt the exception that ended the call
     */
    public static void cut(MediaSink sink, long start, InterruptedException interrupt) {
        Objects.requireNonNull(sink, "sink");
        Objects.requireNonNull(interrupt, "interrupt");
        if (sink.isSeekable()) {
            var ended = false;
            try {
                Uninterruptible.complete(() -> {
                    sink.position(start);
                    sink.truncate(start);
                });
                ended = true;
            } catch (IOException failure) {
                ended = true;
                interrupt.addSuppressed(failure);
            } finally {
                // an unchecked failure of the sink, a bug, ends the call instead: the status then reports the interrupt
                Uninterruptible.restore(!ended);
            }
        }
        // the call ends with the exception, which reports the interrupt
        Thread.interrupted();
    }
}
