package com.github.auties00.smalt.internal.io;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * A temporary file of this module's own that a writer keeps bytes in until it writes them out, such as the media data
 * of a fast-start MP4 file. It is read and written whatever interrupts the thread, so that an interrupt can never lose
 * what a writer stored: the interrupt status stays set for the writer to answer when it is ready. The file is deleted
 * when it is closed, and by the operating system if the process ends first on Windows.
 *
 * <p>Reads and writes state their position.
 */
public final class ScratchFile implements AutoCloseable {
    private final Path path;

    /**
     * A handle that is never read or written, so that no interrupt closes it: closing it deletes the file on Windows.
     */
    private final FileChannel anchor;

    private final ReopeningChannel channel;

    private ScratchFile(Path path, FileChannel anchor, ReopeningChannel channel) {
        this.path = path;
        this.anchor = anchor;
        this.channel = channel;
    }

    /**
     * Creates an empty file.
     *
     * @param directory the directory of the file, or {@code null} for the default temporary directory
     * @param prefix the start of the file name
     * @param suffix the end of the file name
     * @return the file
     * @throws IOException if the file cannot be created
     */
    public static ScratchFile create(Path directory, String prefix, String suffix) throws IOException {
        var path = directory == null ? Files.createTempFile(prefix, suffix)
                : Files.createTempFile(directory, prefix, suffix);
        FileChannel anchor = null;
        try {
            anchor = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE,
                    StandardOpenOption.DELETE_ON_CLOSE);
            ReopeningChannel.Opener opener = () -> FileChannel.open(path, StandardOpenOption.READ,
                    StandardOpenOption.WRITE);
            return new ScratchFile(path, anchor, new ReopeningChannel(opener.open(), opener));
        } catch (Throwable exception) {
            if (anchor != null) {
                try {
                    anchor.close();
                } catch (IOException closeFailure) {
                    exception.addSuppressed(closeFailure);
                }
            }
            try {
                Files.deleteIfExists(path);
            } catch (IOException deleteFailure) {
                exception.addSuppressed(deleteFailure);
            }
            throw exception;
        }
    }

    /**
     * Writes bytes at a position, whatever interrupts the thread.
     *
     * @param position the position in the file
     * @param data the bytes
     * @param offset the index of the first byte in {@code data}
     * @param length the number of bytes
     * @throws IOException if the file cannot be written
     */
    public void write(long position, byte[] data, int offset, int length) throws IOException {
        channel.writeUninterruptibly(ByteBuffer.wrap(data, offset, length), position);
    }

    /**
     * Reads bytes at a position until the array range is full or the file ends, whatever interrupts the thread.
     *
     * @param position the position in the file
     * @param target the array to fill
     * @param offset the index of the first byte to fill
     * @param length the most bytes to read
     * @return the number of bytes read, less than {@code length} only at the end of the file
     * @throws IOException if the file cannot be read
     */
    public int read(long position, byte[] target, int offset, int length) throws IOException {
        var buffer = ByteBuffer.wrap(target, offset, length);
        channel.readUninterruptibly(buffer, position);
        return buffer.position() - offset;
    }

    /**
     * Closes and deletes the file.
     *
     * @throws IOException if closing or deleting fails
     */
    @Override
    public void close() throws IOException {
        try (anchor; channel) {
            // closes the channel first, then the handle that deletes the file on Windows
        } finally {
            Files.deleteIfExists(path);
        }
    }
}
