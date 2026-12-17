package com.github.auties00.smalt.io;

import com.github.auties00.smalt.internal.io.LocalSource;
import com.github.auties00.smalt.internal.io.ReopeningChannel;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;

/**
 * Implements {@link MediaSource} over a file this source opens itself, and opens again after an interrupt closed its
 * channel, provided that the path still names the same file.
 */
final class PathMediaSource implements MediaSource, LocalSource {
    /**
     * The path of the file.
     */
    private final Path path;

    /**
     * The size of the file when it was first opened.
     */
    private final long size;

    /**
     * What identifies the file in its file system, or {@code null} where the file system has no such key.
     */
    private final Object key;

    /**
     * The open file.
     */
    private final ReopeningChannel channel;

    /**
     * Opens a file.
     *
     * @param path the path of the file
     * @throws IOException if the file cannot be opened or sized
     */
    PathMediaSource(Path path) throws IOException {
        this.path = Objects.requireNonNull(path, "path");
        var first = FileChannel.open(path, StandardOpenOption.READ);
        try {
            this.size = first.size();
            this.key = Files.readAttributes(path, BasicFileAttributes.class).fileKey();
            this.channel = new ReopeningChannel(first, this::reopen);
        } catch (Throwable exception) {
            try {
                first.close();
            } catch (IOException closeFailure) {
                exception.addSuppressed(closeFailure);
            }
            throw exception;
        }
    }

    private FileChannel reopen() throws IOException {
        var again = FileChannel.open(path, StandardOpenOption.READ);
        try {
            var attributes = Files.readAttributes(path, BasicFileAttributes.class);
            if (attributes.size() != size || !Objects.equals(attributes.fileKey(), key)) {
                throw new IOException(path + " is no longer the file it was when its source was opened, so it cannot be"
                        + " read on after an interrupt");
            }
            return again;
        } catch (Throwable exception) {
            try {
                again.close();
            } catch (IOException closeFailure) {
                exception.addSuppressed(closeFailure);
            }
            throw exception;
        }
    }

    @Override
    public long size() {
        return size;
    }

    @Override
    public int read(long position, byte[] buffer, int offset, int length) throws IOException, InterruptedException {
        Objects.checkFromIndexSize(offset, length, buffer.length);
        if (position < 0) {
            throw new IndexOutOfBoundsException("negative position " + position);
        }
        if (length == 0) {
            return 0;
        }
        if (position >= size) {
            return -1;
        }
        return channel.read(ByteBuffer.wrap(buffer, offset, (int) Math.min(length, size - position)), position);
    }

    @Override
    public boolean isLocal() {
        return true;
    }

    @Override
    public void close() {
        try {
            channel.close();
        } catch (IOException _) {
            // nothing read depends on a handle opened for reading, so its release cannot fail the caller
        }
    }
}
