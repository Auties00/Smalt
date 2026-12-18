package com.github.auties00.smalt.internal.io;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Writes a whole output file through a file of its own beside it, which replaces the output only once it is
 * complete: a write that fails or is interrupted leaves the output as it was, so a one-shot write to a file named by a
 * path has no effect when it ends with an exception.
 */
public final class FileReplacement {
    /**
     * Prevents instantiation.
     */
    private FileReplacement() {
        throw new AssertionError();
    }

    /**
     * Writes the content of an output file.
     *
     * @param <T> the result
     */
    @FunctionalInterface
    public interface Body<T> {
        /**
         * Writes the output.
         *
         * @param sink the sink, which the caller finishes and closes
         * @return the result
         * @throws IOException if writing fails
         * @throws MediaException if the content cannot be handled
         * @throws InterruptedException if the thread is interrupted
         */
        T write(MediaSink sink) throws IOException, MediaException, InterruptedException;
    }

    /**
     * Writes an output file through a file beside it, which is finished, closed and then moved over the output (by an
     * atomic move where the file system has one); the file beside it is deleted when anything fails before the move.
     *
     * <p>The file beside it is created with the default permissions, which the output gets.
     *
     * @param <T> the result of the body
     * @param output the output file
     * @param body writes the output to the sink of the file beside it
     * @return the result of the body
     * @throws IOException if the body fails, or the files cannot be written or moved
     * @throws MediaException if the body throws it
     * @throws InterruptedException if the body is interrupted
     */
    public static <T> T write(Path output, Body<T> body) throws IOException, MediaException, InterruptedException {
        var absolute = output.toAbsolutePath();
        Path temporary;
        while (true) {
            temporary = absolute.resolveSibling("." + absolute.getFileName() + "."
                    + Long.toHexString(ThreadLocalRandom.current().nextLong()) + ".tmp");
            try {
                Files.createFile(temporary);
                break;
            } catch (FileAlreadyExistsException _) {
                // another name
            }
        }
        var moved = false;
        try {
            T result;
            try (var sink = MediaSink.of(temporary)) {
                result = body.write(sink);
                sink.finish();
            }
            try {
                Files.move(temporary, absolute, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException _) {
                Files.move(temporary, absolute, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
            return result;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                    // the failure that got here is the one worth reporting
                }
            }
        }
    }
}
