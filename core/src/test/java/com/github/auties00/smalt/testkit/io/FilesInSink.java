package com.github.auties00.smalt.testkit.io;

import com.github.auties00.smalt.container.packaging.PackageOutput;
import com.github.auties00.smalt.io.MediaSink;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Lays the files of a package end to end in one seekable sink, each after a line that names it, in the order of their
 * names, so that the whole output can be compared as one file, as a directory listing would be. The files are kept
 * apart, as in a directory: several may be open at once and each is written at its own position; after every operation
 * the sink holds the files as they are, rewritten from the first byte that changed. A file opened again is replaced by
 * an empty one; a file deleted leaves the layout. The sink of a file is seekable when asked for, so that a writer can
 * cut back a file it keeps open, such as the single file of a byte-range stream.
 *
 * <p>An operation whose call of the sink is interrupted before the sink took its bytes has no effect and throws
 * {@link InterruptedException}; one whose bytes were taken has its effect, its cut of the sink included, and returns
 * with the interrupt status set.
 */
public final class FilesInSink implements PackageOutput {
    /**
     * The sink the files lie in.
     */
    private final MediaSink sink;

    /**
     * Whether the sinks of the files can seek.
     */
    private final boolean seekable;

    /**
     * Where the first file starts in the sink.
     */
    private final long base;

    /**
     * The files, in the order they lie in the sink.
     */
    private List<File> files = new ArrayList<>();

    /**
     * The end of what the sink holds.
     */
    private long end;

    /**
     * The identity of the next file opened.
     */
    private long next;

    /**
     * Lays files in a sink, from its position on.
     *
     * @param sink the sink, which must be seekable
     * @param seekable whether the sinks of the files can seek
     * @throws IOException if the position of the sink cannot be read
     */
    public FilesInSink(MediaSink sink, boolean seekable) throws IOException {
        this.sink = sink;
        this.seekable = seekable;
        this.base = sink.position();
        this.end = base;
    }

    @Override
    public void delete(String name) throws IOException, InterruptedException {
        var index = indexOf(name);
        if (index < 0) {
            return;
        }
        var before = files;
        var start = offsetOf(index);
        var after = new ArrayList<>(files);
        after.remove(index);
        commit(before, after, start);
    }

    @Override
    public MediaSink open(String name) throws IOException, InterruptedException {
        var before = files;
        var after = new ArrayList<>(files);
        var known = indexOf(name);
        // an interrupted open takes no identity
        var file = new File(next, name, new byte[0]);
        int index;
        if (known >= 0) {
            index = known;
            after.set(index, file);
        } else {
            index = 0;
            while (index < after.size() && after.get(index).name().compareTo(name) < 0) {
                index++;
            }
            after.add(index, file);
        }
        commit(before, after, offsetOf(index));
        next++;
        return new FileSink(file.id());
    }

    /**
     * Puts the files in their new state into the sink from a byte on; an interrupt before the sink took the bytes
     * leaves the files as they were.
     *
     * @param before the files before the operation
     * @param after the files after it
     * @param start the first byte of the sink that changes
     * @throws IOException if the sink fails
     * @throws InterruptedException if the sink is interrupted before it took the bytes
     */
    private void commit(List<File> before, List<File> after, long start) throws IOException, InterruptedException {
        files = after;
        byte[] tail;
        try {
            tail = layoutFrom(start);
            if (sink.position() != start) {
                sink.position(start);
            }
            sink.write(ByteBuffer.wrap(tail));
        } catch (InterruptedException | IOException | RuntimeException failure) {
            files = before;
            throw failure;
        }
        var last = start + tail.length;
        if (last < end) {
            // the files took the operation: its cut of the sink is made whatever interrupts the thread, which finds
            // its status set, so that the sink holds exactly the files after every operation
            var interrupted = false;
            while (true) {
                try {
                    sink.truncate(last);
                    break;
                } catch (InterruptedException _) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        end = last;
    }

    /**
     * {@return the bytes of the layout from a byte of the sink on}
     *
     * @param start the byte of the sink
     */
    private byte[] layoutFrom(long start) {
        var out = new ByteArrayOutputStream();
        var offset = base;
        for (var file : files) {
            var header = file.header();
            var size = header.length + file.bytes().length;
            if (offset + size > start) {
                var whole = new byte[size];
                System.arraycopy(header, 0, whole, 0, header.length);
                System.arraycopy(file.bytes(), 0, whole, header.length, file.bytes().length);
                var skip = (int) Math.max(0, start - offset);
                out.write(whole, skip, size - skip);
            }
            offset += size;
        }
        return out.toByteArray();
    }

    /**
     * {@return where a file starts in the sink, at its header}
     *
     * @param index the index of the file
     */
    private long offsetOf(int index) {
        var offset = base;
        for (var position = 0; position < index; position++) {
            offset += files.get(position).header().length + files.get(position).bytes().length;
        }
        return offset;
    }

    /**
     * {@return the index of the file with a name, or -1}
     *
     * @param name the name
     */
    private int indexOf(String name) {
        for (var index = 0; index < files.size(); index++) {
            if (files.get(index).name().equals(name)) {
                return index;
            }
        }
        return -1;
    }

    /**
     * {@return the index of the file opened with an identity}
     *
     * @param id the identity
     * @throws IllegalStateException if the file was replaced or deleted since
     */
    private int indexOf(long id) {
        for (var index = 0; index < files.size(); index++) {
            if (files.get(index).id() == id) {
                return index;
            }
        }
        throw new IllegalStateException("the file was replaced or deleted");
    }

    /**
     * A file in the layout.
     *
     * @param id the identity of the opening that created it
     * @param name its name
     * @param bytes its content
     */
    private record File(long id, String name, byte[] bytes) {
        /**
         * {@return the line that names the file}
         */
        byte[] header() {
            return (name + "\n").getBytes(StandardCharsets.UTF_8);
        }
    }

    /**
     * The sink of an open file.
     */
    private final class FileSink implements MediaSink {
        /**
         * The identity of the file.
         */
        private final long id;

        /**
         * The position in the file.
         */
        private long position;

        /**
         * Creates the sink of a file.
         *
         * @param id the identity of the file
         */
        private FileSink(long id) {
            this.id = id;
        }

        @Override
        public long position() {
            return position;
        }

        @Override
        public void position(long position) {
            if (position != this.position && !seekable) {
                throw new UnsupportedOperationException("the file is written in order");
            }
            this.position = position;
        }

        @Override
        public boolean isSeekable() {
            return seekable;
        }

        @Override
        public void write(ByteBuffer data) throws IOException, InterruptedException {
            var index = indexOf(id);
            var file = files.get(index);
            var added = new byte[data.remaining()];
            data.duplicate().get(added);
            var at = (int) position;
            var bytes = Arrays.copyOf(file.bytes(), Math.max(file.bytes().length, at + added.length));
            System.arraycopy(added, 0, bytes, at, added.length);
            change(index, bytes, at);
            data.position(data.limit());
            position += added.length;
        }

        @Override
        public void truncate(long size) throws IOException, InterruptedException {
            if (!seekable) {
                return;
            }
            var index = indexOf(id);
            var file = files.get(index);
            if (size < file.bytes().length) {
                change(index, Arrays.copyOf(file.bytes(), (int) size), (int) size);
            }
            position = Math.min(position, size);
        }

        /**
         * Gives the file new content.
         *
         * @param index its index
         * @param bytes the content
         * @param from the first byte of the file that changes
         * @throws IOException if the sink fails
         * @throws InterruptedException if the sink is interrupted before it took the bytes
         */
        private void change(int index, byte[] bytes, int from) throws IOException, InterruptedException {
            var before = files;
            var file = before.get(index);
            var after = new ArrayList<>(before);
            after.set(index, new File(file.id(), file.name(), bytes));
            commit(before, after, offsetOf(index) + file.header().length + from);
        }

        @Override
        public void close() {
            // the sink stays open for the next file
        }
    }
}
