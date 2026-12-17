package com.github.auties00.smalt.io;

import com.github.auties00.smalt.testkit.Throwing;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The sinks of {@link MediaSink} under interrupts: a write that throws {@link InterruptedException} took nothing, every other
 * one took everything, and the output ends up with every byte once.
 */
@Timeout(60)
class SinkInterruptTest {
    @AfterEach
    void clear() {
        Thread.interrupted();
    }

    private static byte[] random(int length) {
        var data = new byte[length];
        new Random(length).nextBytes(data);
        return data;
    }

    /**
     * Writes data in pieces, each again until the sink took it, as a caller does that goes on after interrupts.
     *
     * @return how many writes were interrupted
     */
    private static int insist(MediaSink sink, byte[] data, int piece) throws Exception {
        var interrupts = 0;
        for (var offset = 0; offset < data.length; offset += piece) {
            var buffer = ByteBuffer.wrap(data, offset, Math.min(piece, data.length - offset));
            interrupts += insist(() -> {
                var position = sink.position();
                var start = buffer.position();
                try {
                    sink.write(buffer);
                    assertFalse(buffer.hasRemaining());
                } catch (InterruptedException exception) {
                    assertEquals(start, buffer.position(), "the buffer after an interrupted write");
                    assertEquals(position, sink.position(), "the position after an interrupted write");
                    throw exception;
                }
            });
        }
        return interrupts;
    }

    private static int insist(Throwing.Runnable call) throws Exception {
        for (var interrupts = 0; ; interrupts++) {
            try {
                call.run();
                return interrupts + (Thread.interrupted() ? 1 : 0);
            } catch (InterruptedException _) {
                // again
            }
        }
    }

    /**
     * Interrupts this thread again and again while it makes a call.
     */
    private static void underFire(Throwing.Runnable call) throws Exception {
        var target = Thread.currentThread();
        var stop = new AtomicBoolean();
        var gun = Thread.ofPlatform().daemon().start(() -> {
            var random = new Random(3);
            while (!stop.get()) {
                target.interrupt();
                for (var end = System.nanoTime() + random.nextInt(200_000); System.nanoTime() < end; ) {
                    Thread.onSpinWait();
                }
            }
        });
        try {
            call.run();
        } finally {
            stop.set(true);
            while (gun.isAlive()) {
                try {
                    gun.join();
                } catch (InterruptedException _) {
                    // one of its own
                }
            }
            Thread.interrupted();
        }
    }

    @Nested
    @DisplayName("of(Path)")
    class OfPath {
        @Test
        @DisplayName("a file is complete after interrupts at any moment")
        void underFireComplete(@TempDir Path directory) throws Exception {
            var data = random(24 << 20);
            var file = directory.resolve("out");
            try (var sink = MediaSink.of(file)) {
                underFire(() -> {
                    insist(sink, data, 700_001);
                    insist(() -> sink.position(1000));
                    insist(sink, Arrays.copyOfRange(data, 1000, 5000), 100);
                    insist(() -> sink.position(data.length));
                    insist(sink, data, 5_000_000);
                    insist(() -> sink.truncate(data.length + 10L));
                    assertEquals(data.length + 10L, sink.position());
                });
                sink.finish();
            }
            var written = Files.readAllBytes(file);
            assertEquals(data.length + 10, written.length);
            assertArrayEquals(data, Arrays.copyOf(written, data.length));
            assertArrayEquals(Arrays.copyOf(data, 10), Arrays.copyOfRange(written, data.length, written.length));
        }

        @Test
        @DisplayName("an interrupt before the write leaves the file as it was")
        void before(@TempDir Path directory) throws Exception {
            var file = directory.resolve("out");
            try (var sink = MediaSink.of(file)) {
                sink.write(new byte[]{1, 2, 3});
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, () -> sink.write(new byte[]{9, 9, 9}));
                assertFalse(Thread.currentThread().isInterrupted());
                assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(file));
                assertEquals(3, sink.position());
                sink.write(new byte[]{4});
            }
            assertArrayEquals(new byte[]{1, 2, 3, 4}, Files.readAllBytes(file));
        }

        @Test
        @DisplayName("a closed sink writes nothing")
        void closed(@TempDir Path directory) throws Exception {
            var sink = MediaSink.of(directory.resolve("out"));
            sink.close();
            sink.close();
            assertThrows(ClosedChannelException.class, () -> sink.write(new byte[1]));
        }
    }

    @Nested
    @DisplayName("of(SeekableByteChannel)")
    class OfChannel {
        @Test
        @DisplayName("an interrupt before a call does not close the channel of the caller")
        void before(@TempDir Path directory) throws Exception {
            try (var channel = FileChannel.open(directory.resolve("out"), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.READ)) {
                var sink = MediaSink.of(channel);
                sink.write(new byte[]{1, 2, 3});
                Thread.currentThread().interrupt();
                assertEquals(3, sink.position());
                sink.position(1);
                sink.truncate(2);
                assertTrue(Thread.currentThread().isInterrupted());
                assertThrows(InterruptedException.class, () -> sink.write(new byte[]{9}));
                sink.write(new byte[]{4});
                assertEquals(2, channel.size());
            }
        }

        @Test
        @DisplayName("the size the channel had before the first write is never cut")
        void truncates(@TempDir Path directory) throws Exception {
            try (var channel = FileChannel.open(directory.resolve("out"), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.READ)) {
                channel.write(ByteBuffer.allocate(10));
                channel.position(4);
                var sink = MediaSink.of(channel);
                sink.write(new byte[20]);
                sink.truncate(4);
                assertEquals(4, sink.position());
                assertEquals(10, channel.size());
            }
        }
    }

    @Nested
    @DisplayName("of(OutputStream)")
    class OfStream {
        @Test
        @DisplayName("a pipe receives every byte once, in order")
        void pipe() throws Exception {
            var data = random(300_000);
            var received = new ByteArrayOutputStream();
            try (var in = new PipedInputStream(512); var out = new PipedOutputStream(in)) {
                var reader = Thread.ofPlatform().start(() -> {
                    try {
                        in.transferTo(received);
                    } catch (IOException _) {
                        // the comparison fails
                    }
                });
                var sink = MediaSink.of(out);
                underFire(() -> {
                    insist(sink, data, 1777);
                    assertEquals(data.length, sink.position());
                    insist(sink::finish);
                });
                out.close();
                reader.join();
            }
            assertArrayEquals(data, received.toByteArray());
        }

        /**
         * A stream that is interrupted in the middle of some writes and says how much it took.
         */
        private static final class Reporting extends OutputStream {
            private final ByteArrayOutputStream target = new ByteArrayOutputStream();

            private final Random random = new Random(5);

            @Override
            public void write(int value) {
                throw new AssertionError("written byte by byte");
            }

            @Override
            public void write(byte[] data, int offset, int length) throws IOException {
                var count = random.nextBoolean() ? length : random.nextInt(length + 1);
                target.write(data, offset, count);
                if (count < length) {
                    var interrupt = new InterruptedIOException("interrupted");
                    interrupt.bytesTransferred = count;
                    Thread.currentThread().interrupt();
                    throw interrupt;
                }
            }

            @Override
            public void flush() throws IOException {
                if (random.nextBoolean()) {
                    throw new InterruptedIOException();
                }
            }
        }

        @Test
        @DisplayName("the rest of an interrupted write goes first")
        void rest() throws Exception {
            var data = random(100_000);
            var stream = new Reporting();
            var sink = MediaSink.of(stream);
            assertTrue(insist(sink, data, 999) > 20);
            var direct = ByteBuffer.allocateDirect(data.length).put(data).flip();
            insist(() -> sink.write(direct));
            insist(sink::finish);
            assertEquals(2L * data.length, sink.position());
            var written = stream.target.toByteArray();
            assertEquals(2 * data.length, written.length);
            assertArrayEquals(data, Arrays.copyOf(written, data.length));
            assertArrayEquals(data, Arrays.copyOfRange(written, data.length, written.length));
        }

        @Test
        @DisplayName("a timeout is no interrupt")
        void timeout() {
            var sink = MediaSink.of(new OutputStream() {
                @Override
                public void write(int value) throws IOException {
                    throw new SocketTimeoutException("timeout");
                }
            });
            assertThrows(SocketTimeoutException.class, () -> sink.write(new byte[3]));
        }
    }

    @Test
    @DisplayName("memory: cut bytes read as zeros when the position moves past them")
    void memory() {
        var sink = MediaSink.memory();
        sink.write(new byte[]{1, 2, 3, 4});
        sink.truncate(9);
        assertEquals(4, sink.position());
        sink.truncate(1);
        assertEquals(1, sink.position());
        sink.position(3);
        sink.write(new byte[]{5});
        assertArrayEquals(new byte[]{1, 0, 0, 5}, sink.toByteArray());
    }
}
