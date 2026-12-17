package com.github.auties00.smalt.transcode;

import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.testkit.Throwing;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests how {@link TranscodeJob#cancel()} reaches the thread that runs the job: the codec calls answer it as they answer
 * an interrupt, the interrupt status is left alone, and the outcome tells the request from an interrupt.
 */
@DisplayName("canceling a transcode job")
@Timeout(60)
class TranscodeCancelTest {
    @AfterEach
    void clear() {
        Thread.interrupted();
    }

    /**
     * A source whose reads from the middle of the file on wait until they are interrupted.
     */
    private static final class StalledSource implements MediaSource {
        private final MediaSource delegate;
        private final CountDownLatch stalled = new CountDownLatch(1);

        private StalledSource(byte[] data) {
            this.delegate = MediaSource.of(data);
        }

        @Override
        public long size() {
            return delegate.size();
        }

        @Override
        public int read(long position, byte[] buffer, int offset, int length) throws IOException, InterruptedException {
            if (position < delegate.size() / 2) {
                return delegate.read(position, buffer, offset, length);
            }
            stalled.countDown();
            new CountDownLatch(1).await();
            throw new AssertionError();
        }

        @Override
        public void close() {
            delegate.close();
        }
    }

    private static void whenStalled(StalledSource source, Throwing.Runnable action) {
        Thread.ofVirtual().start(() -> {
            try {
                source.stalled.await();
                action.run();
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        });
    }

    private static TranscodeJob job(MediaSource source) {
        return Transcoder.job(source, MediaSink.memory(), TranscodeOptions.of(OutputContainer.AIFF));
    }

    @Test
    @DisplayName("an interrupt ends a wait for the source, also after a request the wait did not see")
    void waiting() throws Exception {
        for (var request : new boolean[]{false, true}) {
            var source = new StalledSource(PcmTranscodeTest.wav());
            var job = job(source);
            var runner = Thread.currentThread();
            whenStalled(source, () -> {
                if (request) {
                    job.cancel();
                }
                runner.interrupt();
            });
            assertThrows(InterruptedException.class, job::run);
            assertFalse(Thread.currentThread().isInterrupted());
            assertEquals(request, job.isCanceled());
        }
    }

    @Test
    @DisplayName("a codec call that sees the request ends the run as canceled")
    void delivered() throws Exception {
        var cancellation = new Cancellation();
        try (var _ = cancellation.heed()) {
            ParallelBands.checkStop();
            Thread.ofPlatform().start(cancellation::cancel).join();
            assertFalse(Thread.currentThread().isInterrupted(), "a request is no interrupt");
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
