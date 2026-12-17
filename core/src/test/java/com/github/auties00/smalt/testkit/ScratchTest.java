package com.github.auties00.smalt.testkit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Checks the files that several test JVMs share: one that another fork placed first, and may hold open, is used as it is.
 */
@DisplayName("shared scratch files")
class ScratchTest {
    private static final byte[] DATA = {1, 2, 3, 4};

    @TempDir
    private Path directory;

    private Path temporary() throws IOException {
        return Files.write(Files.createTempFile(directory, "fixture-", ".bin"), DATA);
    }

    @Test
    @DisplayName("a file another fork placed and has open is kept, and the second copy deleted")
    void heldOpen() throws Exception {
        var target = Scratch.place(temporary(), directory.resolve("target.bin"));
        // java.io opens without the delete sharing mode, so Windows refuses to replace or delete the file meanwhile
        try (var _ = new RandomAccessFile(target.toFile(), "r")) {
            var second = temporary();
            assertEquals(target, Scratch.place(second, target));
            assertFalse(Files.exists(second));
            assertEquals(target, Scratch.share(target, DATA));
        }
        assertArrayEquals(DATA, Files.readAllBytes(target));
    }

    @Test
    @DisplayName("a directory another fork placed first is kept")
    void directories() throws Exception {
        var target = directory.resolve("vectors");
        for (var round = 0; round < 2; round++) {
            var made = Files.createTempDirectory(directory, "vectors-");
            Files.write(Files.createDirectories(made.resolve("nested")).resolve("vector.bin"), DATA);
            Scratch.place(made, target);
            assertFalse(Files.exists(made));
        }
        assertArrayEquals(DATA, Files.readAllBytes(target.resolve("nested").resolve("vector.bin")));
    }

    @Test
    @DisplayName("writers that place and read one file at the same moment all find it complete")
    void together() throws Exception {
        var writers = 4;
        var barrier = new CyclicBarrier(writers);
        try (var executor = Executors.newFixedThreadPool(writers)) {
            for (var round = 0; round < 200; round++) {
                var target = directory.resolve("round-" + round + ".bin");
                Callable<byte[]> writer = () -> {
                    var temporary = temporary();
                    barrier.await();
                    return Files.readAllBytes(Scratch.place(temporary, target));
                };
                for (var read : executor.invokeAll(Collections.nCopies(writers, writer))) {
                    assertArrayEquals(DATA, read.get());
                }
            }
        }
    }
}
