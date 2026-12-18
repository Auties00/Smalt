package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.testkit.Scratch;
import java.io.EOFException;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The media data spool: copied and held segments, in memory and spilled past the memory limit,
 * come out in append order.
 */
@DisplayName("MP4 media data spool")
class MdatSpoolTest {
    private static Path directory() throws IOException {
        return Files.createTempDirectory(Scratch.directory("mdat-spool"), "case-");
    }

    private static long files(Path directory) throws IOException {
        try (var files = Files.list(directory)) {
            return files.count();
        }
    }

    // the spool holds its data in a file exactly when it went past the memory limit, which a directory that cannot
    // hold a file shows on every platform, since on POSIX the file has no name to look for
    private static void assertSpilled(MdatSpool spool, Path directory) throws IOException {
        var spilled = spool.size() > MdatSpool.MEMORY_LIMIT;
        var posix = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
        assertEquals(spilled && !posix ? 1 : 0, files(directory), "the spool file, named only on Windows");
        try (var probe = new MdatSpool(directory.resolve("missing"))) {
            var data = new byte[Math.toIntExact(spool.size())];
            if (spilled) {
                assertThrows(NoSuchFileException.class, () -> probe.write(data, 0, data.length));
            } else {
                probe.write(data, 0, data.length);
            }
        }
    }

    @ParameterizedTest(name = "{0} bytes")
    @ValueSource(ints = {0, 1, 70_000, 3 << 20, MdatSpool.MEMORY_LIMIT, MdatSpool.MEMORY_LIMIT + 1, (MdatSpool.MEMORY_LIMIT * 3) / 2})
    @DisplayName("transfers exactly the appended bytes, or any range of them, whether written, held or spilled")
    void roundTrip(int total) throws IOException, InterruptedException {
        var random = new SplittableRandom(total);
        var expected = new ByteArrayOutputStream();
        var directory = directory();
        try (var spool = new MdatSpool(directory)) {
            var appended = 0;
            while (appended < total) {
                var length = Math.min(total - appended, random.nextInt(4) == 0 ? random.nextInt(2 << 20) : random.nextInt(9000));
                var data = new byte[length + 8];
                random.nextBytes(data);
                if (random.nextBoolean()) {
                    var held = Arrays.copyOf(data, length);
                    spool.hold(held);
                    expected.writeBytes(held);
                } else {
                    spool.write(data, 5, length);
                    expected.write(data, 5, length);
                    // a writer may reuse its array after write returns
                    Arrays.fill(data, (byte) 0x5A);
                }
                appended += length;
            }
            assertEquals(total, spool.size());
            assertSpilled(spool, directory);
            assertArrayEquals(expected.toByteArray(), readAll(spool));
            var bytes = expected.toByteArray();
            for (var round = 0; round < 12 && total > 0; round++) {
                var from = random.nextInt(total);
                var length = random.nextInt(total - from + 1);
                assertArrayEquals(Arrays.copyOfRange(bytes, from, from + length), read(spool, from, length),
                        "range " + from + " + " + length);
            }
            assertThrows(EOFException.class, () -> spool.read(total, new byte[1], 1));
        }
        assertEquals(0, files(directory), "the spool file is deleted");
    }

    @ParameterizedTest(name = "{0} bytes first")
    @ValueSource(ints = {0, 70_000, MdatSpool.MEMORY_LIMIT - 1000, MdatSpool.MEMORY_LIMIT + 1})
    @DisplayName("an interrupted thread reads and appends all, and appends are taken back, across a spill too")
    void undoAndInterrupt(int first) throws IOException {
        var random = new SplittableRandom(first);
        var bytes = new byte[first + 3 * 70_000];
        random.nextBytes(bytes);
        var directory = directory();
        try (var spool = new MdatSpool(directory)) {
            spool.write(bytes, 0, first);
            var undo = spool.undo();
            Thread.currentThread().interrupt();
            try {
                spool.hold(Arrays.copyOfRange(bytes, first, first + 70_000));
                spool.write(bytes, first + 70_000, 140_000);
                assertTrue(Thread.currentThread().isInterrupted(), "the interrupt status stays set");
                assertSpilled(spool, directory);
                assertArrayEquals(bytes, readAll(spool));
                assertTrue(Thread.currentThread().isInterrupted(), "the interrupt status stays set");
            } finally {
                Thread.interrupted();
            }
            undo.run();
            assertEquals(first, spool.size());
            assertArrayEquals(Arrays.copyOf(bytes, first), readAll(spool));
            spool.write(bytes, first, 70_000);
            assertArrayEquals(Arrays.copyOf(bytes, first + 70_000), readAll(spool));
            assertSpilled(spool, directory);
        }
        assertEquals(0, files(directory), "the spool file is deleted");
    }

    private static byte[] readAll(MdatSpool spool) throws IOException {
        return read(spool, 0, Math.toIntExact(spool.size()));
    }

    private static byte[] read(MdatSpool spool, long from, int length) throws IOException {
        var result = new byte[length];
        var chunk = new byte[100_000];
        for (var at = 0; at < result.length; ) {
            var count = spool.read(from + at, chunk, Math.min(chunk.length, result.length - at));
            System.arraycopy(chunk, 0, result, at, count);
            at += count;
        }
        return result;
    }
}
