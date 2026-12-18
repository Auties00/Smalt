package com.github.auties00.smalt.internal.io;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * A temporary file of this module's own that a writer keeps bytes in until it writes them out, such as the media data
 * of a fast-start MP4 file. It is read and written whatever interrupts the thread, so that an interrupt can never lose
 * what a writer stored: the interrupt status stays set for the writer to answer when it is ready. The file does not
 * outlive the process, however it ends: on the default file system of a POSIX system its name is removed as soon as it
 * is opened, and on Windows it is held by a handle opened with {@link StandardOpenOption#DELETE_ON_CLOSE}, which the
 * operating system honors when the process ends. On any other file system it is deleted when it is closed.
 *
 * <p>Reads and writes state their position and are safe for concurrent calls.
 *
 * @implNote This implementation reads and writes a file whose name is removed through a {@link RandomAccessFile},
 * which an interrupt does not close, since a channel could not be opened again without the name (a {@link FileChannel}
 * opened with {@code DELETE_ON_CLOSE} on POSIX loses its name at once, and an interrupt closes it). On Windows the
 * file keeps its name, and a channel an interrupt closes is opened again by it beside the handle that deletes the
 * file.
 */
public final class ScratchFile implements AutoCloseable {
    /**
     * The path the file was created at; the name no longer exists once {@link #content} is {@link Unlinked}.
     */
    private final Path path;

    /**
     * A handle that is never read or written, so that no interrupt closes it, or {@code null} for none: on Windows
     * closing it deletes the file.
     */
    private final FileChannel anchor;

    /**
     * Reads and writes the file.
     */
    private final Content content;

    private ScratchFile(Path path, FileChannel anchor, Content content) {
        this.path = path;
        this.anchor = anchor;
        this.content = content;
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
        try (var deleting = Undo.of(() -> Files.deleteIfExists(path))) {
            var anchor = deletesOnClose(path) ? FileChannel.open(path, StandardOpenOption.READ,
                    StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE) : null;
            try (var closing = Undo.of(() -> {
                if (anchor != null) {
                    anchor.close();
                }
            })) {
                var scratch = adopt(path, anchor, true);
                closing.cancel();
                deleting.cancel();
                return scratch;
            }
        }
    }

    /**
     * Takes over a file just created, which the caller has protected as it needs.
     *
     * <p>On Windows the caller opens {@code anchor} with {@link StandardOpenOption#DELETE_ON_CLOSE}, so that the file
     * does not outlive the process; elsewhere {@code anchor} only keeps the file open, and may be {@code null}. On
     * failure neither the file nor {@code anchor} is touched.
     *
     * @param path the path of the file
     * @param anchor the channel the file was created through, never read or written, or {@code null} for none; this
     * file closes it
     * @param unlink whether the name is removed as soon as the file is opened, where the file system lets an open file
     * outlive its name (the default file system of a POSIX system); {@code false} only for a test that inspects the
     * file
     * @return the file
     * @throws IOException if the file cannot be opened or its name removed
     */
    public static ScratchFile adopt(Path path, FileChannel anchor, boolean unlink) throws IOException {
        if (unlink && unlinks(path)) {
            var file = new RandomAccessFile(path.toFile(), "rw");
            try (var closing = Undo.of(file::close)) {
                Files.delete(path);
                closing.cancel();
                return new ScratchFile(path, anchor, new Unlinked(file));
            }
        }
        ReopeningChannel.Opener opener = () -> FileChannel.open(path, StandardOpenOption.READ,
                StandardOpenOption.WRITE);
        return new ScratchFile(path, anchor, new Named(new ReopeningChannel(opener.open(), opener)));
    }

    /**
     * Tells whether a file on the path keeps its bytes once its name is removed, so that it can be opened once and
     * unlinked: the default file system of a POSIX system, which {@link RandomAccessFile} reaches.
     *
     * @param path the path of the file
     * @return whether the name of an open file can be removed
     */
    private static boolean unlinks(Path path) {
        return path.getFileSystem() == FileSystems.getDefault()
                && path.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    /**
     * Tells whether a file on the path is created through a handle opened with
     * {@link StandardOpenOption#DELETE_ON_CLOSE}, which keeps its name while open and deletes it when the process
     * ends: the default file system of Windows.
     *
     * @param path the path of the file
     * @return whether the file is anchored by a handle that deletes it on close
     */
    private static boolean deletesOnClose(Path path) {
        return path.getFileSystem() == FileSystems.getDefault()
                && !path.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    /**
     * {@return the path the file was created at; the name no longer exists where it was removed}
     */
    public Path path() {
        return path;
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
        content.write(position, data, offset, length);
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
        return content.read(position, target, offset, length);
    }

    /**
     * Closes and deletes the file.
     *
     * @throws IOException if closing or deleting fails
     */
    @Override
    public void close() throws IOException {
        try (anchor; content) {
            // closes the content first, then the handle that deletes the file on Windows; a null anchor is skipped
        } finally {
            Files.deleteIfExists(path);
        }
    }

    /**
     * Reads and writes ranges of the file at a position; an interrupt does not end a transfer, and leaves the status
     * set.
     */
    private sealed interface Content extends AutoCloseable {
        void write(long position, byte[] data, int offset, int length) throws IOException;

        int read(long position, byte[] target, int offset, int length) throws IOException;

        @Override
        void close() throws IOException;
    }

    /**
     * A file that has a name, opened again by it after an interrupt.
     *
     * @param channel the channel over the named file
     */
    private record Named(ReopeningChannel channel) implements Content {
        @Override
        public void write(long position, byte[] data, int offset, int length) throws IOException {
            channel.writeUninterruptibly(ByteBuffer.wrap(data, offset, length), position);
        }

        @Override
        public int read(long position, byte[] target, int offset, int length) throws IOException {
            var buffer = ByteBuffer.wrap(target, offset, length);
            channel.readUninterruptibly(buffer, position);
            return buffer.position() - offset;
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }

    /**
     * A file whose name is gone, so that it cannot be opened again: the JDK does not close a {@link RandomAccessFile}
     * when a thread is interrupted in it. Its position is shared, so the transfers are serialized.
     *
     * @param file the open file, the only way to its bytes
     */
    private record Unlinked(RandomAccessFile file) implements Content {
        @Override
        public void write(long position, byte[] data, int offset, int length) throws IOException {
            synchronized (file) {
                file.seek(position);
                file.write(data, offset, length);
            }
        }

        @Override
        public int read(long position, byte[] target, int offset, int length) throws IOException {
            var done = 0;
            synchronized (file) {
                file.seek(position);
                while (done < length) {
                    var read = file.read(target, offset + done, length - done);
                    if (read < 0) {
                        break;
                    }
                    done += read;
                }
            }
            return done;
        }

        @Override
        public void close() throws IOException {
            file.close();
        }
    }
}
