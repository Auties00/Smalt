package com.github.auties00.smalt.io;

import com.github.auties00.smalt.internal.io.ForwardOnlySource;
import com.github.auties00.smalt.testkit.io.SimulatedStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.SocketTimeoutException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Interrupts reads of every source and makes them again.
 */
@DisplayName("a source read that was interrupted")
class SourceInterruptTest {
    @AfterEach
    void clearStatus() {
        Thread.interrupted();
    }

    private static byte[] random(int seed, int length) {
        var data = new byte[length];
        new Random(seed).nextBytes(data);
        return data;
    }

    private static void interruptOnce(MediaSource source, long position, int length) {
        Thread.currentThread().interrupt();
        assertThrows(InterruptedException.class, () -> source.read(position, new byte[length], 0, length));
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    @DisplayName("is made again on a file the source opened itself")
    void path(@TempDir Path directory) throws IOException, InterruptedException {
        var data = random(1, 100_000);
        var file = Files.write(directory.resolve("data"), data);
        try (var source = MediaSource.of(file)) {
            var back = new byte[data.length];
            source.readFully(0, back, 0, 1000);
            interruptOnce(source, 1000, 1000);
            interruptOnce(source, 1000, 1000);
            source.readFully(1000, back, 1000, back.length - 1000);
            assertArrayEquals(data, back);
            source.close();
            assertThrows(ClosedChannelException.class, () -> source.read(0, back, 0, 1));
        }
    }

    @Test
    @DisplayName("does not end the reads other threads make of the same file")
    void concurrent(@TempDir Path directory) throws IOException, InterruptedException {
        var data = random(2, 1 << 20);
        var file = Files.write(directory.resolve("data"), data);
        try (var source = MediaSource.of(file)) {
            var done = new AtomicBoolean();
            var failure = new Throwable[1];
            var other = Thread.ofPlatform().start(() -> {
                try {
                    var back = new byte[4096];
                    while (!done.get()) {
                        source.readFully(8192, back, 0, back.length);
                        assertTrue(Arrays.equals(data, 8192, 8192 + 4096, back, 0, 4096));
                    }
                } catch (Throwable exception) {
                    failure[0] = exception;
                }
            });
            for (var index = 0; index < 300; index++) {
                interruptOnce(source, index, 4096);
            }
            done.set(true);
            other.join();
            assertEquals(null, failure[0]);
        }
    }

    @Test
    @DisplayName("fails on a file that was replaced by one of another size")
    void replaced(@TempDir Path directory) throws IOException {
        var file = Files.write(directory.resolve("data"), random(3, 5000));
        try (var source = MediaSource.of(file)) {
            interruptOnce(source, 0, 10);
            Files.move(Files.write(directory.resolve("other"), random(4, 6000)), file,
                    StandardCopyOption.REPLACE_EXISTING);
            assertThrows(IOException.class, () -> source.read(0, new byte[10], 0, 10));
        }
    }

    @Test
    @DisplayName("finds the channel of the caller closed")
    void channel(@TempDir Path directory) throws IOException {
        var file = Files.write(directory.resolve("data"), random(5, 5000));
        try (var channel = FileChannel.open(file); var source = MediaSource.of(channel)) {
            interruptOnce(source, 0, 10);
            assertThrows(ClosedChannelException.class, () -> source.read(0, new byte[10], 0, 10));
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {8 << 10, 1 << 20})
    @DisplayName("goes on with a stream, whatever was kept in memory or on disk")
    void stream(long budget, @TempDir Path directory) throws IOException, InterruptedException {
        var data = random(6, 300_000);
        var stream = SimulatedStream.of(data);
        stream.interruptReads();
        var options = StreamSourceOptions.builder().memoryBudget(budget).spillDirectory(directory).build();
        try (var source = MediaSource.of(stream, -1, options)) {
            var back = new byte[data.length];
            for (var at = 0; at < data.length; ) {
                try {
                    at += source.read(at, back, at, Math.min(5000, data.length - at));
                } catch (InterruptedException _) {
                    assertFalse(Thread.currentThread().isInterrupted());
                }
            }
            assertArrayEquals(data, back);
            // the spill file outlives an interrupt too
            Thread.currentThread().interrupt();
            assertEquals(4096, source.read(0, back, 0, 4096));
            assertTrue(Thread.interrupted());
            source.readFully(0, back, 0, back.length);
            assertArrayEquals(data, back);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 4096, 5000})
    @DisplayName("gives back the bytes of a range that is read once")
    void readOnce(int start, @TempDir Path directory) throws IOException, InterruptedException {
        var data = random(7, 200_000);
        var stream = SimulatedStream.of(data);
        var options = StreamSourceOptions.builder().memoryBudget(8 << 10).spillDirectory(directory).build();
        try (var source = MediaSource.of(stream, data.length, options)) {
            source.readFully(0, new byte[start], 0, start);
            stream.interruptReads();
            var length = data.length - start - 1000;
            for (var attempts = 1; ; attempts++) {
                // the buffer of a retry knows nothing of the attempt before
                var back = new byte[length];
                try {
                    assertEquals(length, ForwardOnlySource.readOnce(source, start, back, 0, length));
                } catch (InterruptedException _) {
                    continue;
                }
                assertTrue(attempts > 5);
                assertArrayEquals(Arrays.copyOfRange(data, start, start + length), back);
                break;
            }
            assertFalse(((ForwardOnlySource) source).keeps(start + 8192, start + 8193));
        }
    }

    @Test
    @DisplayName("is told from a timeout of the stream")
    void timeout() {
        var source = MediaSource.of(new InputStream() {
            @Override
            public int read() throws IOException {
                throw new SocketTimeoutException("timeout");
            }
        }, -1, StreamSourceOptions.defaults());
        assertThrows(InterruptedIOException.class, () -> source.read(0, new byte[1], 0, 1));
    }

    @Test
    @DisplayName("goes on with a pipe")
    void pipe() throws IOException, InterruptedException {
        try (var output = new PipedOutputStream(); var input = new PipedInputStream(output);
             var source = MediaSource.of(input, -1, StreamSourceOptions.defaults())) {
            output.write(1);
            assertEquals(1, source.read(0, new byte[1], 0, 1));
            interruptOnce(source, 1, 1);
            output.write(2);
            var next = new byte[1];
            assertEquals(1, source.read(1, next, 0, 1));
            assertEquals(2, next[0]);
        }
    }

    @Test
    @DisplayName("goes on inside every part of a compressed body")
    void inflated() throws IOException {
        var data = new byte[30_000];
        for (var index = 0; index < data.length; index++) {
            data[index] = (byte) (index * index >> 7);
        }
        var plain = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(plain)) {
            gzip.write(data);
        }
        assertArrayEquals(data, inflate(plain.toByteArray(), true));
        // two members, the second with every optional field of a header, and bytes that start no member
        var members = new ByteArrayOutputStream();
        members.writeBytes(plain.toByteArray());
        var header = new byte[]{0x1F, (byte) 0x8B, 8, 2 | 4 | 8 | 16, 0, 0, 0, 0, 0, 0, 3, 0, 9, 9, 9, 'n', 0, 'c', 0};
        members.writeBytes(header);
        var crc = new CRC32();
        crc.update(header);
        members.write((int) crc.getValue());
        members.write((int) crc.getValue() >> 8);
        members.write(plain.toByteArray(), 10, plain.size() - 10);
        members.writeBytes(new byte[]{1, 2, 3});
        var twice = new byte[2 * data.length];
        System.arraycopy(data, 0, twice, 0, data.length);
        System.arraycopy(data, 0, twice, data.length, data.length);
        assertArrayEquals(twice, inflate(members.toByteArray(), true));
        var zlib = new ByteArrayOutputStream();
        try (var deflater = new DeflaterOutputStream(zlib)) {
            deflater.write(data);
        }
        assertArrayEquals(data, inflate(zlib.toByteArray(), false));
        var cut = Arrays.copyOf(plain.toByteArray(), plain.size() - 3);
        assertThrows(EOFException.class, () -> inflate(cut, true));
        var damaged = plain.toByteArray();
        damaged[damaged.length - 6] ^= 1;
        assertThrows(ZipException.class, () -> inflate(damaged, true));
        assertThrows(ZipException.class, () -> inflate(data, true));
    }

    /**
     * Decodes a body that gives one byte at a time and is interrupted before each.
     */
    private static byte[] inflate(byte[] compressed, boolean gzip) throws IOException {
        var input = new ByteArrayInputStream(compressed);
        var body = new InflatedBody(new InputStream() {
            private boolean interrupt;

            @Override
            public int read() {
                throw new AssertionError();
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                interrupt = !interrupt;
                if (interrupt) {
                    throw new InterruptedIOException();
                }
                return input.read(buffer, offset, 1);
            }
        }, gzip);
        var output = new ByteArrayOutputStream();
        var buffer = new byte[777];
        while (true) {
            try {
                var count = body.read(buffer, 0, buffer.length);
                if (count < 0) {
                    return output.toByteArray();
                }
                output.write(buffer, 0, count);
            } catch (InterruptedIOException _) {
                // read again
            }
        }
    }
}
