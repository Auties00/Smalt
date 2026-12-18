package com.github.auties00.smalt.internal.io;

import com.github.auties00.smalt.testkit.Scratch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The scratch file of a writer, on the platform the test runs on: its name is removed at once on POSIX and kept until
 * closed on Windows, and neither an interrupt pending before a transfer nor one that arrives during it loses a byte.
 */
@DisplayName("ScratchFile")
class ScratchFileTest {
    private static final int CHUNK = 1 << 20;

    // enough writes for many interrupts to arrive inside one
    private static final int CHUNKS = 48;

    // nanoseconds between two interrupts, shorter than one write
    private static final long INTERVAL = 50_000;

    @AfterEach
    void clearStatus() {
        Thread.interrupted();
    }

    private static Path directory() throws IOException {
        return Files.createTempDirectory(Scratch.directory("scratch-file"), "case-");
    }

    private static boolean posix() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }

    private static void assertEmpty(Path directory) throws IOException {
        try (var files = Files.list(directory)) {
            assertEquals(0, files.count(), "no file is left in " + directory);
        }
    }

    @Test
    @DisplayName("loses its name at once on POSIX, keeps it until closed elsewhere, and is gone once closed")
    void name() throws IOException {
        var directory = directory();
        var scratch = ScratchFile.create(directory, "smalt-test-", ".scratch");
        try {
            assertTrue(scratch.path().startsWith(directory), scratch.path().toString());
            assertEquals(!posix(), Files.exists(scratch.path()),
                    posix() ? "the name is removed as the file is opened" : "the name is kept while the file is open");
            var data = new byte[]{1, 2, 3, 4, 5};
            scratch.write(10, data, 1, 3);
            var back = new byte[8];
            assertEquals(3, scratch.read(10, back, 2, 6), "a read stops at the end of the file");
            assertArrayEquals(new byte[]{0, 0, 2, 3, 4, 0, 0, 0}, back);
            assertEquals(4, scratch.read(9, back, 0, 4));
            assertArrayEquals(new byte[]{0, 2, 3, 4}, Arrays.copyOf(back, 4));
            assertEquals(0, scratch.read(13, back, 0, 8));
        } finally {
            scratch.close();
        }
        assertFalse(Files.exists(scratch.path()));
        assertEmpty(directory);
    }

    @Test
    @DisplayName("is created in the default temporary directory when given none")
    void defaultDirectory() throws IOException {
        Path path;
        try (var scratch = ScratchFile.create(null, "smalt-test-", ".scratch")) {
            path = scratch.path();
            assertEquals(Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize(),
                    path.getParent().toAbsolutePath().normalize());
            scratch.write(0, new byte[]{7}, 0, 1);
            var back = new byte[1];
            assertEquals(1, scratch.read(0, back, 0, 1));
            assertEquals(7, back[0]);
        }
        assertFalse(Files.exists(path));
    }

    @Test
    @DisplayName("writes and reads every byte while another thread interrupts it, and keeps the status set")
    void interruptedDuringTransfers() throws IOException {
        var directory = directory();
        var data = new byte[CHUNKS * CHUNK];
        new SplittableRandom(29).nextBytes(data);
        var target = Thread.currentThread();
        var interrupting = new AtomicBoolean(true);
        var interrupts = new AtomicLong();
        var interrupter = Thread.ofPlatform().name("scratch-interrupter").start(() -> {
            while (interrupting.get()) {
                target.interrupt();
                interrupts.incrementAndGet();
                // a pause, so that a transfer the interrupt ended completes when it is made again
                LockSupport.parkNanos(INTERVAL);
            }
        });
        var scratch = ScratchFile.create(directory, "smalt-test-", ".scratch");
        try {
            // the status is set before the first transfer, so that it must still be set after the last
            while (interrupts.get() == 0) {
                Thread.onSpinWait();
            }
            // backwards, so that every write but the first lands before bytes already written
            for (var chunk = CHUNKS - 1; chunk >= 0; chunk--) {
                scratch.write((long) chunk * CHUNK, data, chunk * CHUNK, CHUNK);
            }
            var back = new byte[data.length];
            for (var at = 0; at < back.length; ) {
                var read = scratch.read(at, back, at, Math.min(3 * CHUNK + 17, back.length - at));
                assertTrue(read > 0, "a read before the end of the file returns bytes");
                at += read;
            }
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt status stays set");
            stop(interrupting, interrupter);
            assertTrue(interrupts.get() > 1, "the transfers ran while the thread was interrupted");
            assertArrayEquals(data, back);
        } finally {
            stop(interrupting, interrupter);
            scratch.close();
        }
        assertFalse(Files.exists(scratch.path()));
        assertEmpty(directory);
    }

    // stops the interrupter and waits for it, the interrupts it may still make cleared
    private static void stop(AtomicBoolean interrupting, Thread interrupter) {
        interrupting.set(false);
        while (interrupter.isAlive()) {
            Thread.interrupted();
            LockSupport.parkNanos(INTERVAL);
        }
        Thread.interrupted();
    }

    @Test
    @DisplayName("writes and reads every byte with an interrupt pending, and keeps it pending")
    void interruptPending() throws IOException {
        var directory = directory();
        var data = new byte[3 * CHUNK + 5];
        new SplittableRandom(31).nextBytes(data);
        try (var scratch = ScratchFile.create(directory, "smalt-test-", ".scratch")) {
            Thread.currentThread().interrupt();
            scratch.write(0, data, 0, data.length);
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt status stays set");
            var back = new byte[data.length + 10];
            assertEquals(data.length, scratch.read(0, back, 0, back.length));
            assertTrue(Thread.interrupted(), "the interrupt status stays set");
            assertArrayEquals(data, Arrays.copyOf(back, data.length));
        }
        assertEmpty(directory);
    }
}
