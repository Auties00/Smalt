package com.github.auties00.smalt.testkit;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.concurrent.locks.LockSupport;

/**
 * Scratch directories under {@code target} that one surefire fork owns.
 *
 * <p>A module's suite may run in several forks at once ({@code -Dsmalt.test.forks}), all with the module
 * directory as their working directory. A helper that several test classes share writes its files under
 * {@link #directory(String)}, which adds the fork's directory ({@code smalt.test.fork}, {@code fork-<number>},
 * set by the surefire configuration of the parent pom), so that two forks never write, or read back, the same
 * file. Outside surefire, for example in an IDE, the directory is {@code target/<name>} itself. Files shared
 * across forks on purpose, such as the content-keyed {@code target/media-fixtures} of {@link Fixtures}, are
 * written to a temporary file and moved into place instead: {@link #share(Path, byte[])} for contents in memory,
 * {@link #place(Path, Path)} for a file or directory a tool wrote.
 */
public final class Scratch {
    /** The fork's directory name, {@code fork-<number>}, or an empty string outside surefire. */
    private static final String FORK = fork();

    /** The times a move into place is tried: a virus scanner may hold a file just written open for a moment. */
    private static final int ATTEMPTS = 10;

    private Scratch() {
        throw new AssertionError();
    }

    /**
     * Returns {@code target/<name>} of this fork, creating it.
     *
     * @param name the directory name under {@code target}
     * @return the directory
     */
    public static Path directory(String name) throws IOException {
        var directory = FORK.isEmpty() ? Path.of("target", name) : Path.of("target", name, FORK);
        return Files.createDirectories(directory);
    }

    /**
     * Writes a file that several forks may write at once with the same contents: a file that already holds
     * them is left alone, and otherwise they go through a temporary file moved into place, so that a reader
     * never sees the file half written.
     *
     * @param file the file
     * @param data the contents
     * @return the file
     */
    public static Path share(Path file, byte[] data) throws IOException {
        if (holds(file, data)) {
            return file;
        }
        var parent = file.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        var temporary = Files.createTempFile(parent, "scratch-", ".tmp");
        try {
            Files.write(temporary, data);
            for (var attempt = 1; ; attempt++) {
                try {
                    // replaces only other contents: while a file is replaced, Windows lets nobody open it
                    return Files.exists(file) ? Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE)
                            : Files.move(temporary, file);
                } catch (IOException exception) {
                    // another fork wrote it first
                    if (holds(file, data)) {
                        return file;
                    }
                    retry(attempt, exception);
                }
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * Moves a complete file or directory to the name under which several forks share it. The name stands for the
     * contents, as the hash of the command that makes them does, so when another fork was first its file stays, which
     * a test may have open, and this one is deleted. A shared name only ever appears by such a move: a fork that sees
     * it sees it complete.
     *
     * @param temporary the file or directory, in the directory {@code target} is in, under a name of its own
     * @param target the shared name
     * @return {@code target}
     */
    public static Path place(Path temporary, Path target) throws IOException {
        for (var attempt = 1; ; attempt++) {
            if (Files.exists(target)) {
                delete(temporary);
                return target;
            }
            try {
                // a rename, as both names are in one directory; it replaces nothing on Windows, where a fork could not
                // open the file while it is replaced, and elsewhere an open file outlives its name
                return Files.move(temporary, target);
            } catch (IOException exception) {
                if (!Files.exists(target)) {
                    retry(attempt, exception);
                }
            }
        }
    }

    /**
     * Waits a little before another try of a move, or gives up.
     *
     * @param attempt the number of tries made
     * @param exception the failure of the last one, thrown after {@link #ATTEMPTS} tries
     */
    private static void retry(int attempt, IOException exception) throws IOException {
        if (attempt >= ATTEMPTS) {
            throw exception;
        }
        LockSupport.parkNanos(attempt * 20_000_000L);
    }

    private static void delete(Path path) throws IOException {
        if (Files.isDirectory(path)) {
            try (var files = Files.list(path)) {
                for (var file : files.toList()) {
                    delete(file);
                }
            }
        }
        Files.deleteIfExists(path);
    }

    private static boolean holds(Path file, byte[] data) throws IOException {
        return Files.isRegularFile(file) && Files.size(file) == data.length
                && Arrays.equals(Files.readAllBytes(file), data);
    }

    private static String fork() {
        var value = System.getProperty("smalt.test.fork", "");
        return value.matches("fork-[0-9]+") ? value : "";
    }
}
