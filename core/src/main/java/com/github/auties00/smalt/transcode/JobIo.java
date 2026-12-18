package com.github.auties00.smalt.transcode;

import com.github.auties00.smalt.internal.io.ForwardOnlySource;
import com.github.auties00.smalt.internal.io.LocalSource;
import com.github.auties00.smalt.internal.io.SegmentBacked;
import com.github.auties00.smalt.io.ByteArrayMediaSink;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Watches the reads and writes of a job's sources and sinks for {@link TranscodeJob#cancel()}: each call that can wait
 * goes through {@link Cancellation#enterIo()} and {@link Cancellation#leaveIo()}, so that a request ends it before it
 * waits, or interrupts the wait.
 *
 * <p>A source or sink in memory never waits and is used as it is. The views keep what the library reads from a source
 * (whether it is local, whether it reads its input once) and pass every other call through.
 */
final class JobIo {
    private JobIo() {
        throw new AssertionError();
    }

    /**
     * A read or write of a source or sink.
     *
     * @param <T> the result
     */
    @FunctionalInterface
    private interface Call<T> {
        /**
         * Makes the call.
         *
         * @return the result
         * @throws IOException if the source or sink fails
         * @throws InterruptedException if the thread is interrupted
         */
        T call() throws IOException, InterruptedException;
    }

    /**
     * Returns the inputs with every source watched.
     *
     * @param inputs the inputs of the job
     * @param cancellation the cancellation of the job
     * @return the watched inputs, in the same order
     */
    static List<TranscodeInput> inputs(List<TranscodeInput> inputs, Cancellation cancellation) {
        var watched = new ArrayList<TranscodeInput>(inputs.size());
        for (var input : inputs) {
            var sources = new ArrayList<MediaSource>(input.sources().size());
            for (var source : input.sources()) {
                sources.add(source(source, cancellation));
            }
            watched.add(input.isConcatenation() ? TranscodeInput.concat(sources) : TranscodeInput.of(sources.getFirst()));
        }
        return watched;
    }

    /**
     * Returns the outputs with every sink watched.
     *
     * @param outputs the outputs of the job
     * @param cancellation the cancellation of the job
     * @return the watched outputs, in the same order
     */
    static List<TranscodeOutput> outputs(List<TranscodeOutput> outputs, Cancellation cancellation) {
        var watched = new ArrayList<TranscodeOutput>(outputs.size());
        for (var output : outputs) {
            var sink = output.sink();
            watched.add(new TranscodeOutput(sink instanceof ByteArrayMediaSink ? sink : new Sink(sink, cancellation),
                    output.options()));
        }
        return watched;
    }

    /**
     * Returns a source watched for the job.
     *
     * @param source a source of the job
     * @param cancellation the cancellation of the job
     * @return the source itself when it is in memory, a watched view otherwise
     */
    private static MediaSource source(MediaSource source, Cancellation cancellation) {
        if (SegmentBacked.isInMemory(source)) {
            return source;
        }
        return source instanceof ForwardOnlySource ? new ForwardSource(source, cancellation)
                : new Source(source, cancellation);
    }

    /**
     * Makes a read or write of the job.
     *
     * <p>A call that the interrupt of {@link TranscodeJob#cancel()} ended stands for the request and ends with
     * {@link InterruptedException}: one that ended with an {@link IOException} after the interrupt (a channel the JDK
     * closed for it, a stream that reports it as an {@link java.io.InterruptedIOException}) gets one with that cause. A
     * call that ended with {@link InterruptedException} while the interrupt status still held the request's interrupt
     * ended before that interrupt, so for another caller, and keeps its exception.
     *
     * @param cancellation the cancellation of the job
     * @param call the read or write
     * @param <T> the result
     * @return the result of the call
     * @throws IOException if the call fails
     * @throws InterruptedException if the call was interrupted, or cancellation was requested
     */
    private static <T> T watch(Cancellation cancellation, Call<T> call) throws IOException, InterruptedException {
        if (!cancellation.enterIo()) {
            return call.call();
        }
        T result;
        var left = false;
        try {
            result = call.call();
        } catch (InterruptedException failure) {
            left = true;
            if (cancellation.leaveIo() == Cancellation.IoEnd.TAKEN) {
                cancellation.deliver();
            }
            throw failure;
        } catch (IOException failure) {
            left = true;
            if (cancellation.leaveIo() == Cancellation.IoEnd.NONE) {
                throw failure;
            }
            cancellation.deliver();
            var canceled = new InterruptedException("the transcode was canceled");
            canceled.initCause(failure);
            throw canceled;
        } finally {
            if (!left) {
                cancellation.leaveIo();
            }
        }
        return result;
    }

    /**
     * A watched source with random access.
     */
    private static class Source implements MediaSource, LocalSource {
        final MediaSource source;
        final Cancellation cancellation;

        private Source(MediaSource source, Cancellation cancellation) {
            this.source = source;
            this.cancellation = cancellation;
        }

        @Override
        public long size() {
            return source.size();
        }

        @Override
        public int read(long position, byte[] buffer, int offset, int length) throws IOException, InterruptedException {
            return watch(cancellation, () -> source.read(position, buffer, offset, length));
        }

        @Override
        public void readFully(long position, byte[] buffer, int offset, int length)
                throws IOException, InterruptedException {
            watch(cancellation, () -> {
                source.readFully(position, buffer, offset, length);
                return null;
            });
        }

        @Override
        public boolean isLocal() {
            return LocalSource.isLocal(source);
        }

        @Override
        public boolean isLocal(long from, long to) {
            return LocalSource.isLocal(source, from, to);
        }

        @Override
        public void close() {
            source.close();
        }
    }

    /**
     * A watched source that reads its input once.
     */
    private static final class ForwardSource extends Source implements ForwardOnlySource {
        private ForwardSource(MediaSource source, Cancellation cancellation) {
            super(source, cancellation);
        }

        private ForwardOnlySource forward() {
            return (ForwardOnlySource) source;
        }

        @Override
        public void release(long position) {
            forward().release(position);
        }

        @Override
        public int readOnce(long position, byte[] buffer, int offset, int length)
                throws IOException, InterruptedException {
            return watch(cancellation, () -> forward().readOnce(position, buffer, offset, length));
        }

        @Override
        public boolean fitsInMemory(long end) {
            return forward().fitsInMemory(end);
        }

        @Override
        public boolean keeps(long from, long to) {
            return forward().keeps(from, to);
        }
    }

    /**
     * A watched sink.
     */
    private static final class Sink implements MediaSink {
        private final MediaSink sink;
        private final Cancellation cancellation;

        private Sink(MediaSink sink, Cancellation cancellation) {
            this.sink = sink;
            this.cancellation = cancellation;
        }

        @Override
        public long position() throws IOException {
            return sink.position();
        }

        @Override
        public void position(long position) throws IOException, InterruptedException {
            watch(cancellation, () -> {
                sink.position(position);
                return null;
            });
        }

        @Override
        public boolean isSeekable() {
            return sink.isSeekable();
        }

        @Override
        public void write(ByteBuffer data) throws IOException, InterruptedException {
            watch(cancellation, () -> {
                sink.write(data);
                return null;
            });
        }

        @Override
        public void write(byte[] data, int offset, int length) throws IOException, InterruptedException {
            watch(cancellation, () -> {
                sink.write(data, offset, length);
                return null;
            });
        }

        @Override
        public void write(byte[] data) throws IOException, InterruptedException {
            watch(cancellation, () -> {
                sink.write(data);
                return null;
            });
        }

        @Override
        public void truncate(long size) throws IOException, InterruptedException {
            watch(cancellation, () -> {
                sink.truncate(size);
                return null;
            });
        }

        @Override
        public void finish() throws IOException, InterruptedException {
            watch(cancellation, () -> {
                sink.finish();
                return null;
            });
        }

        @Override
        public void close() throws IOException {
            sink.close();
        }
    }
}
