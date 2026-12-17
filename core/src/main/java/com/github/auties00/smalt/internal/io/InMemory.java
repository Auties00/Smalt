package com.github.auties00.smalt.internal.io;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.task.ParallelBands;

import java.io.EOFException;
import java.io.IOException;

/**
 * The boundary of the in-memory entry points over components typed on {@link com.github.auties00.smalt.io.MediaSource}
 * and {@link com.github.auties00.smalt.io.MediaSink} (demuxers and the tag editors built on them), whose
 * {@link IOException} a source or sink in memory cannot raise.
 *
 * <p>Every in-memory entry point that reads through such a component runs it here, once: an exact read past the end
 * of the memory ({@link EOFException}) is {@link MediaException.Malformed}, as an exact read of the memory input
 * past its end is, and any other {@link IOException} is an {@link AssertionError}. An {@link InterruptedException}
 * passes through: reads of memory never wait, but the operation may compute (decode a picture, scan the samples),
 * and a computation stops when its thread is interrupted. The operation must do no I/O but reads of sources in
 * memory and writes to sinks in memory.
 */
public final class InMemory {
    /**
     * Prevents instantiation.
     */
    private InMemory() {
        throw new AssertionError();
    }

    /**
     * Refuses an input whose demuxer reads files of its own, which an entry point over memory cannot give it.
     *
     * @param data the input
     * @param operation what the entry point does, for the message
     * @throws MediaException.Unsupported if the input is an HLS playlist or a DASH manifest
     */
    public static void requireSelfContained(byte[] data, String operation) throws MediaException.Unsupported {
        var format = Containers.detect(data).orElse(null);
        if (format == ContainerFormat.HLS || format == ContainerFormat.DASH) {
            throw new MediaException.Unsupported.Feature(format.shortName(), "an " + format + " presentation is many"
                    + " files, which " + operation + " of memory does not read: pass its source instead");
        }
    }

    /**
     * Runs an operation over sources and sinks in memory, unless the calling thread is interrupted already.
     *
     * @param <T> the result type
     * @param operation reads sources and writes sinks in memory only
     * @return the result of the operation
     * @throws MediaException if the operation fails with one, or reads past the end of the memory
     * @throws InterruptedException if the thread was interrupted before the operation or while it computed
     */
    public static <T> T run(IoSupplier<T, MediaException> operation) throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        try {
            return operation.get();
        } catch (EOFException exception) {
            throw new MediaException.Malformed("the data ends inside a structure that needs more bytes", exception);
        } catch (IOException exception) {
            throw new AssertionError("a source or sink in memory never fails", exception);
        }
    }
}
