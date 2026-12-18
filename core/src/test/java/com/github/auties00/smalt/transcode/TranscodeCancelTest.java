package com.github.auties00.smalt.transcode;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.PcmPackets;
import com.github.auties00.smalt.container.wav.WavMuxer;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.ByteArrayMediaSink;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.track.Codec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.Pipe;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Tests how {@link TranscodeJob#cancel()} reaches the thread that runs the job: the codec calls answer it as they answer
 * an interrupt, a wait for a source or sink ends through an interrupt that the run takes back, and the outcome and the
 * interrupt status tell the request from an interrupt of another caller.
 */
@DisplayName("canceling a transcode job")
@Timeout(120)
class TranscodeCancelTest {
    @AfterEach
    void clear() {
        Thread.interrupted();
    }

    /**
     * Counts the reads and writes of a job, and stalls the one with a given number until an interrupt ends it, as a
     * read from a network that stops sending, or a write into a pipe nobody reads, does.
     */
    private static final class Gate {
        private final int stallAt;
        private final AtomicInteger calls = new AtomicInteger();
        private final CountDownLatch stalled = new CountDownLatch(1);

        private Gate(int stallAt) {
            this.stallAt = stallAt;
        }

        private void pass() throws InterruptedException {
            if (calls.incrementAndGet() == stallAt) {
                stalled.countDown();
                new CountDownLatch(1).await();
                throw new AssertionError("the stall ended without an interrupt");
            }
        }
    }

    /**
     * A source over bytes in memory whose calls go through a gate; not a memory source, so the job watches it.
     */
    private static final class GatedSource implements MediaSource {
        private final MediaSource delegate;
        private final Gate gate;

        private GatedSource(byte[] data, Gate gate) {
            this.delegate = MediaSource.of(data);
            this.gate = gate;
        }

        @Override
        public long size() {
            return delegate.size();
        }

        @Override
        public int read(long position, byte[] buffer, int offset, int length) throws IOException, InterruptedException {
            gate.pass();
            return delegate.read(position, buffer, offset, length);
        }

        @Override
        public void close() {
            delegate.close();
        }
    }

    /**
     * A seekable sink in memory whose calls that can wait go through a gate.
     */
    private static final class GatedSink implements MediaSink {
        private final ByteArrayMediaSink delegate = MediaSink.memory();
        private final Gate gate;

        private GatedSink(Gate gate) {
            this.gate = gate;
        }

        @Override
        public long position() {
            return delegate.position();
        }

        @Override
        public void position(long position) throws IOException, InterruptedException {
            gate.pass();
            delegate.position(position);
        }

        @Override
        public boolean isSeekable() {
            return true;
        }

        @Override
        public void write(ByteBuffer data) throws IOException, InterruptedException {
            gate.pass();
            delegate.write(data);
        }

        @Override
        public void truncate(long size) throws IOException, InterruptedException {
            gate.pass();
            delegate.truncate(size);
        }

        @Override
        public void finish() throws IOException, InterruptedException {
            gate.pass();
            delegate.finish();
        }

        @Override
        public void close() {
        }
    }

    /**
     * A job and the way it runs.
     */
    private record Started(TranscodeJob job, Throwing.Supplier<TranscodeOutcome<?>> run, List<GatedSink> sinks) {
        private byte[][] written() {
            var written = new byte[sinks.size()][];
            for (var index = 0; index < written.length; index++) {
                written[index] = sinks.get(index).delegate.toByteArray();
            }
            return written;
        }
    }

    /**
     * The forms of a job.
     */
    private enum Form {
        RUN {
            @Override
            Started start(Gate gate) throws Exception {
                var sink = new GatedSink(gate);
                var job = Transcoder.job(new GatedSource(wav(), gate), sink, TranscodeOptions.of(OutputContainer.AIFF));
                return new Started(job, job::run, List.of(sink));
            }
        },
        RUN_ALL {
            @Override
            Started start(Gate gate) throws Exception {
                var first = new GatedSink(gate);
                var second = new GatedSink(gate);
                var job = Transcoder.job(List.of(TranscodeInput.of(new GatedSource(wav(), gate))),
                        List.of(new TranscodeOutput(first, TranscodeOptions.of(OutputContainer.AIFF)),
                                new TranscodeOutput(second, TranscodeOptions.of(OutputContainer.WAV))));
                return new Started(job, job::runAll, List.of(first, second));
            }
        },
        CONCATENATION {
            @Override
            Started start(Gate gate) throws Exception {
                var sink = new GatedSink(gate);
                var job = Transcoder.job(List.of(TranscodeInput.concat(List.of(new GatedSource(wav(), gate),
                                new GatedSource(wav(), gate)))),
                        List.of(new TranscodeOutput(sink, TranscodeOptions.of(OutputContainer.WAV))));
                return new Started(job, job::runAll, List.of(sink));
            }
        },
        REMUX {
            @Override
            Started start(Gate gate) throws Exception {
                var sink = new GatedSink(gate);
                var job = Transcoder.job(new GatedSource(movie(), gate), sink,
                        TranscodeOptions.remux(OutputContainer.MOV));
                return new Started(job, job::run, List.of(sink));
            }
        };

        abstract Started start(Gate gate) throws Exception;
    }

    private static byte[] wav;
    private static byte[] movie;

    /**
     * {@return a quarter of a second of 8 kHz mono 16-bit WAV}
     */
    private static synchronized byte[] wav() throws Exception {
        if (wav == null) {
            var tone = PcmPackets.tone(Codec.PCM_S16LE, 8_000, ChannelLayout.MONO, 2_000);
            var sink = MediaSink.memory();
            try (var muxer = new WavMuxer(sink)) {
                muxer.addTrack(tone.track());
                for (var element : tone.packets()) {
                    muxer.writePacket(element);
                }
                muxer.finish();
            }
            wav = sink.toByteArray();
        }
        return wav;
    }

    /**
     * {@return the tone of {@link #wav()} in a QuickTime movie, which a remux copies whole}
     */
    private static synchronized byte[] movie() throws Exception {
        if (movie == null) {
            var sink = MediaSink.memory();
            Transcoder.transcode(MediaSource.of(wav()), sink, TranscodeOptions.of(OutputContainer.MOV));
            movie = sink.toByteArray();
        }
        return movie;
    }

    /**
     * Starts a thread that waits for the stall of a gate, then acts.
     */
    private static Thread whenStalled(Gate gate, Throwing.Runnable action) {
        return Thread.ofPlatform().daemon().start(() -> {
            try {
                gate.stalled.await();
                action.run();
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        });
    }

    @ParameterizedTest
    @EnumSource(Form.class)
    @DisplayName("a request ends a wait for any read or write of the job, and leaves the interrupt status clear")
    void everyStage(Form form) throws Exception {
        var probe = new Gate(0);
        var reference = form.start(probe);
        assertInstanceOf(TranscodeOutcome.Completed.class, reference.run().get());
        var expected = reference.written();
        var total = probe.calls.get();
        assertTrue(total > 2, "the job reads and writes");
        for (var stage = 1; stage <= total; stage++) {
            var gate = new Gate(stage);
            var started = form.start(gate);
            var helper = whenStalled(gate, started.job()::cancel);
            var outcome = started.run().get();
            helper.join();
            assertFalse(Thread.interrupted(), "stage " + stage + ": the interrupt of cancel() was taken back");
            if (outcome instanceof TranscodeOutcome.Completed<?>) {
                // the stall was in a part of the run that completes the output once it started
                assertArrayEquals(expected, started.written(), "stage " + stage);
            } else {
                assertInstanceOf(TranscodeOutcome.Canceled.class, outcome, "stage " + stage);
            }
            assertTrue(started.job().isCanceled());
        }
    }

    @ParameterizedTest
    @EnumSource(Form.class)
    @DisplayName("an interrupt ends a wait for any read or write of the job as an interrupt")
    void everyStageInterrupted(Form form) throws Exception {
        var probe = new Gate(0);
        form.start(probe).run().get();
        var total = probe.calls.get();
        var runner = Thread.currentThread();
        for (var stage = 1; stage <= total; stage++) {
            var gate = new Gate(stage);
            var started = form.start(gate);
            var helper = whenStalled(gate, runner::interrupt);
            try {
                var outcome = started.run().get();
                helper.join();
                // a part of the run that cannot stop keeps the interrupt for later
                assertInstanceOf(TranscodeOutcome.Completed.class, outcome, "stage " + stage);
                assertTrue(Thread.interrupted(), "stage " + stage + ": the interrupt stays reported");
            } catch (InterruptedException expected) {
                helper.join();
                assertFalse(Thread.interrupted(), "stage " + stage);
            }
            assertFalse(started.job().isCanceled());
        }
    }

    @Test
    @DisplayName("a request ends a read from a pipe that stops sending")
    void pipeSource() throws Exception {
        var data = PcmTranscodeTest.wav();
        var pipe = Pipe.open();
        var writer = Thread.ofPlatform().daemon().start(() -> {
            try {
                pipe.sink().write(ByteBuffer.wrap(data, 0, data.length / 2));
            } catch (IOException failure) {
                // the reader is gone
            }
        });
        try (var source = MediaSource.of(Channels.newInputStream(pipe.source()), data.length)) {
            var job = Transcoder.job(source, MediaSink.memory(), TranscodeOptions.of(OutputContainer.AIFF));
            var canceler = Thread.ofPlatform().daemon().start(() -> {
                try {
                    writer.join();
                    Thread.sleep(50);
                } catch (InterruptedException failure) {
                    throw new AssertionError(failure);
                }
                job.cancel();
            });
            assertInstanceOf(TranscodeOutcome.Canceled.class, job.run());
            canceler.join();
            assertFalse(Thread.interrupted());
        } finally {
            pipe.sink().close();
            pipe.source().close();
        }
    }

    @Test
    @DisplayName("a request ends a write into a pipe nobody reads")
    void pipeSink() throws Exception {
        // the pipe holds 1 KiB; a write past it waits for a reader that never comes
        var pipe = new PipedOutputStream(new PipedInputStream(1_024));
        var job = Transcoder.job(MediaSource.of(PcmTranscodeTest.wav()), MediaSink.of(pipe),
                TranscodeOptions.of(OutputContainer.WAV));
        var canceler = Thread.ofPlatform().daemon().start(() -> {
            try {
                Thread.sleep(100);
            } catch (InterruptedException failure) {
                throw new AssertionError(failure);
            }
            job.cancel();
        });
        assertInstanceOf(TranscodeOutcome.Canceled.class, job.run());
        canceler.join();
        assertFalse(Thread.interrupted());
    }

    @Test
    @DisplayName("a request before the run stops it before it reads; one after it changes nothing")
    void beforeAndAfter() throws Exception {
        var gate = new Gate(0);
        var started = Form.RUN.start(gate);
        started.job().cancel();
        assertInstanceOf(TranscodeOutcome.Canceled.class, started.run().get());
        assertEquals(0, gate.calls.get());
        assertFalse(Thread.interrupted());

        var later = Form.RUN.start(new Gate(0));
        assertInstanceOf(TranscodeOutcome.Completed.class, later.run().get());
        var runner = Thread.currentThread();
        Thread.ofPlatform().daemon().start(later.job()::cancel).join();
        assertFalse(runner.isInterrupted());
        assertTrue(later.job().isCanceled());
    }

    @Test
    @DisplayName("two requests during a wait interrupt the thread once")
    void twice() throws Exception {
        var gate = new Gate(3);
        var started = Form.RUN.start(gate);
        var helper = whenStalled(gate, () -> {
            started.job().cancel();
            started.job().cancel();
        });
        assertInstanceOf(TranscodeOutcome.Canceled.class, started.run().get());
        helper.join();
        assertFalse(Thread.interrupted());
    }

    @Test
    @DisplayName("a request from the job's own progress listener stops it without an interrupt")
    void fromListener() throws Exception {
        for (var interruptToo : new boolean[]{false, true}) {
            var job = new AtomicReference<TranscodeJob>();
            var options = TranscodeOptions.of(OutputContainer.AIFF).toBuilder().listener(_ -> {
                if (interruptToo) {
                    Thread.currentThread().interrupt();
                }
                job.get().cancel();
            }).build();
            job.set(Transcoder.job(new GatedSource(wav(), new Gate(0)), new GatedSink(new Gate(0)), options));
            assertInstanceOf(TranscodeOutcome.Canceled.class, job.get().run());
            assertEquals(interruptToo, Thread.interrupted(), "an interrupt of another caller stays reported");
        }
    }

    @Test
    @DisplayName("an interrupt before the run is reported, also with a request")
    void interruptedBefore() throws Exception {
        Thread.currentThread().interrupt();
        assertThrows(InterruptedException.class, Form.RUN.start(new Gate(0)).run()::get);
        assertFalse(Thread.interrupted());

        var started = Form.RUN.start(new Gate(0));
        started.job().cancel();
        Thread.currentThread().interrupt();
        assertInstanceOf(TranscodeOutcome.Canceled.class, started.run().get());
        assertTrue(Thread.interrupted(), "the interrupt stays set");
    }

    @Test
    @DisplayName("an interrupt that ended a wait before the request's interrupt arrived stays reported")
    void interruptThenRequest() throws Exception {
        var waiting = new CountDownLatch(1);
        var woken = new AtomicBoolean();
        var requested = new AtomicBoolean();
        wav();
        var source = new MediaSource() {
            private final MediaSource delegate = MediaSource.of(wav);
            private int reads;

            @Override
            public long size() {
                return delegate.size();
            }

            @Override
            public int read(long position, byte[] buffer, int offset, int length)
                    throws IOException, InterruptedException {
                if (++reads < 3) {
                    return delegate.read(position, buffer, offset, length);
                }
                waiting.countDown();
                try {
                    new CountDownLatch(1).await();
                    throw new AssertionError();
                } catch (InterruptedException interrupt) {
                    // the interrupt of another caller ended the wait; the request comes before the call returns
                    woken.set(true);
                    while (!requested.get()) {
                        Thread.onSpinWait();
                    }
                    throw interrupt;
                }
            }

            @Override
            public void close() {
            }
        };
        var job = Transcoder.job(source, MediaSink.memory(), TranscodeOptions.of(OutputContainer.AIFF));
        var runner = Thread.currentThread();
        var helper = Thread.ofPlatform().daemon().start(() -> {
            try {
                waiting.await();
            } catch (InterruptedException failure) {
                throw new AssertionError(failure);
            }
            runner.interrupt();
            while (!woken.get()) {
                Thread.onSpinWait();
            }
            job.cancel();
            requested.set(true);
        });
        assertInstanceOf(TranscodeOutcome.Canceled.class, job.run());
        helper.join();
        assertTrue(Thread.interrupted(), "the interrupt of another caller stays reported");
    }

    @Test
    @DisplayName("a request racing with the end of the run never leaves an interrupt behind")
    void raceWithEnd() throws Exception {
        // a source whose reads take a little time, some waiting interruptibly, some parking
        final class SlowSource implements MediaSource {
            private final MediaSource delegate = MediaSource.of(wav);
            private int reads;

            @Override
            public long size() {
                return delegate.size();
            }

            @Override
            public int read(long position, byte[] buffer, int offset, int length)
                    throws IOException, InterruptedException {
                if (++reads % 2 == 0) {
                    Thread.sleep(0, 20_000);
                } else {
                    LockSupport.parkNanos(20_000);
                }
                return delegate.read(position, buffer, offset, length);
            }

            @Override
            public void close() {
            }
        }
        wav();
        var timing = Transcoder.job(new SlowSource(), MediaSink.memory(), TranscodeOptions.of(OutputContainer.AIFF));
        var begin = System.nanoTime();
        assertInstanceOf(TranscodeOutcome.Completed.class, timing.run());
        var length = Math.max(System.nanoTime() - begin, 100_000);
        var deadline = System.nanoTime() + 1_000_000_000L;
        var outcomes = new int[2];
        for (var round = 0; round < 2_000 && System.nanoTime() < deadline; round++) {
            var job = Transcoder.job(new SlowSource(), MediaSink.memory(), TranscodeOptions.of(OutputContainer.AIFF));
            var delay = ThreadLocalRandom.current().nextLong(length / 2, length * 3 / 2);
            var go = new CountDownLatch(1);
            var canceler = Thread.ofPlatform().daemon().start(() -> {
                try {
                    go.await();
                } catch (InterruptedException failure) {
                    throw new AssertionError(failure);
                }
                var at = System.nanoTime() + delay;
                while (System.nanoTime() < at) {
                    Thread.onSpinWait();
                }
                job.cancel();
            });
            go.countDown();
            var outcome = job.run();
            outcomes[outcome instanceof TranscodeOutcome.Completed<?> ? 0 : 1]++;
            assertFalse(Thread.currentThread().isInterrupted(), "round " + round + ": interrupted when run() returned");
            canceler.join();
            if (Thread.interrupted()) {
                fail("round " + round + ": cancel() interrupted the thread after run() returned (" + outcome + ")");
            }
        }
        assertTrue(outcomes[0] + outcomes[1] > 0);
    }

    @Test
    @DisplayName("a codec call that sees the request ends the run as canceled")
    void delivered() throws Exception {
        var cancellation = new Cancellation();
        try (var _ = cancellation.heed()) {
            ParallelBands.checkStop();
            Thread.ofPlatform().daemon().start(cancellation::cancel).join();
            assertFalse(Thread.currentThread().isInterrupted(), "a request is no interrupt outside a wait");
            assertFalse(cancellation.delivered());
            assertThrows(InterruptedException.class, ParallelBands::checkStop);
            assertTrue(cancellation.delivered());
            ParallelBands.checkStop();
            assertThrows(Cancellation.Canceled.class, cancellation::check);
        }
    }

    @Test
    @DisplayName("an interrupt that comes before the request is an interrupt")
    void interruptFirst() throws Exception {
        var cancellation = new Cancellation();
        try (var _ = cancellation.heed()) {
            cancellation.cancel();
            Thread.currentThread().interrupt();
            assertThrows(InterruptedException.class, ParallelBands::checkStop);
            assertFalse(cancellation.delivered());
        }
    }

    @Test
    @DisplayName("a request after the run stops nothing")
    void late() throws Exception {
        var cancellation = new Cancellation();
        cancellation.heed().close();
        cancellation.cancel();
        ParallelBands.checkStop();
        assertFalse(Thread.currentThread().isInterrupted());
    }
}
