package com.github.auties00.smalt.internal.io;

import com.github.auties00.smalt.io.ByteArrayMediaSink;
import com.github.auties00.smalt.io.MediaSink;

import java.io.IOException;
import java.util.Objects;

/**
 * Writes a media output sequentially, failing with the exceptions of the output it writes, so that a writer written
 * once declares {@link IOException} and {@link InterruptedException} when it writes a {@link MediaSink} and neither
 * when it writes a {@link ByteArrayMediaSink}: the output side of {@link Input}.
 *
 * <p>A writer generic over the output takes an {@code Output<X, Y>}, usually with an {@code Input<X, Y, ?>} it
 * copies from, and declares {@code throws X, Y} beside its media categories.
 *
 * @param <X> the exception of a failed write, or {@link RuntimeException} for none
 * @param <Y> the exception of an interrupted wait, or {@link RuntimeException} for none
 */
public sealed interface Output<X extends Exception, Y extends Exception> {
    /**
     * Returns the output of a sink.
     *
     * @param sink the sink to write
     * @return the output, failing as the sink fails
     */
    static Output<IOException, InterruptedException> of(MediaSink sink) {
        return new Sink(Objects.requireNonNull(sink, "sink"));
    }

    /**
     * Returns the output of a sink in memory.
     *
     * @param sink the sink to write
     * @return the output, which never fails
     */
    static Output<RuntimeException, RuntimeException> of(ByteArrayMediaSink sink) {
        return new Memory(Objects.requireNonNull(sink, "sink"));
    }

    /**
     * Returns the output of a call of a writer whose calls have their whole effect or none: a write the sink's
     * interrupt stops is owed by the call output, so the writes of a call never wait for an interrupt.
     *
     * @param output the output of the writer's calls, between {@link CallOutput#begin()} and {@link CallOutput#end()}
     * @return the output, failing as the sink fails
     */
    static Output<IOException, RuntimeException> of(CallOutput output) {
        return new Call(Objects.requireNonNull(output, "output"));
    }

    /**
     * Writes bytes at the current position.
     *
     * @param data the bytes
     * @param offset the index of the first byte
     * @param length the number of bytes
     * @throws X if writing fails
     * @throws Y if the thread is interrupted while it waits for the output
     */
    void write(byte[] data, int offset, int length) throws X, Y;

    /**
     * Writes a {@link MediaSink}.
     *
     * @param sink the sink to write
     */
    record Sink(MediaSink sink) implements Output<IOException, InterruptedException> {
        @Override
        public void write(byte[] data, int offset, int length) throws IOException, InterruptedException {
            sink.write(data, offset, length);
        }
    }

    /**
     * Writes a {@link ByteArrayMediaSink}.
     *
     * @param sink the sink to write
     */
    record Memory(ByteArrayMediaSink sink) implements Output<RuntimeException, RuntimeException> {
        @Override
        public void write(byte[] data, int offset, int length) {
            sink.write(data, offset, length);
        }
    }

    /**
     * The output of a writer's call.
     *
     * @param output the output of the writer's calls
     */
    record Call(CallOutput output) implements Output<IOException, RuntimeException> {
        @Override
        public void write(byte[] data, int offset, int length) throws IOException {
            output.write(data, offset, length);
        }
    }
}
