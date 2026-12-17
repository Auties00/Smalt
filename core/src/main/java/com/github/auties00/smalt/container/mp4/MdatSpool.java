package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.internal.io.CallOutput;
import com.github.auties00.smalt.internal.io.ScratchFile;
import com.github.auties00.smalt.io.MediaSink;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * Buffers the media data of a fast-start file until its {@code moov} is written.
 *
 * <p>Data accumulates in memory up to {@value #MEMORY_LIMIT} bytes and then moves to a temporary
 * file that is deleted when the spool is closed (and by the operating system if the process dies
 * first, where it supports delete-on-close). Appends are sequential; {@link #read} gives the bytes
 * back for {@link CallOutput#copy}. Neither appends nor reads answer an interrupt, which a muxer
 * answers itself, so the file never loses what was spooled. {@link #undo} takes appends back.
 *
 * <p>In memory the data is a sequence of segments: ranges of blocks that {@link #write} copies
 * into, and whole arrays that {@link #hold} keeps by reference because they are immutable packet
 * payloads.
 *
 * @implNote This implementation copies into blocks that double from {@value #FIRST_BLOCK} bytes
 * up to {@value #MAX_BLOCK} bytes and then stay at that size, so growing never copies what is
 * already buffered. Held payloads cost no copy until {@link #transferTo} or a spill gathers them,
 * {@value #STAGING} bytes at a time, into one staging buffer per output write, which keeps the
 * number of writes as low as with copied blocks.
 */
final class MdatSpool implements AutoCloseable, CallOutput.Stored {
    /**
     * The largest amount of data kept in memory.
     */
    static final int MEMORY_LIMIT = 16 << 20;

    /**
     * The size of the first copy block.
     */
    private static final int FIRST_BLOCK = 64 * 1024;

    /**
     * The size of every copy block after the growing ones.
     */
    private static final int MAX_BLOCK = 1 << 20;

    /**
     * The size of the buffer that gathers segments into one output write.
     */
    private static final int STAGING = 256 * 1024;

    /**
     * The directory of the temporary file, or {@code null} for the default.
     */
    private final Path directory;

    /**
     * The arrays of the in-memory segments, or {@code null} once the data moved to
     * {@link #file}.
     */
    private byte[][] segments;

    /**
     * The index of each segment's first byte in its array.
     */
    private int[] segmentOffsets;

    /**
     * The size of each segment.
     */
    private int[] segmentLengths;

    /**
     * The number of segments.
     */
    private int segmentCount;

    /**
     * The block that {@link #write} copies into, or {@code null} before the first copy.
     */
    private byte[] block;

    /**
     * The number of bytes used in {@link #block}.
     */
    private int blockUsed;

    /**
     * The temporary file, or {@code null} while the data is in memory.
     */
    private ScratchFile file;

    /**
     * The number of bytes appended.
     */
    private long size;

    /**
     * Constructs an empty spool.
     *
     * @param directory the directory of the temporary file, or {@code null} for the default
     */
    MdatSpool(Path directory) {
        this.directory = directory;
        this.segments = new byte[64][];
        this.segmentOffsets = new int[64];
        this.segmentLengths = new int[64];
    }

    /**
     * Returns the number of bytes appended.
     *
     * @return the spooled size
     */
    long size() {
        return size;
    }

    /**
     * Appends a copy of bytes.
     *
     * @param data the source array
     * @param offset the index of the first byte
     * @param length the number of bytes
     * @throws IOException if the temporary file cannot be created or written
     */
    void write(byte[] data, int offset, int length) throws IOException {
        if (segments != null && size + length <= MEMORY_LIMIT) {
            var from = offset;
            var left = length;
            while (left > 0) {
                if (block == null || blockUsed == block.length) {
                    block = new byte[block == null ? FIRST_BLOCK : Math.min(MAX_BLOCK, 2 * block.length)];
                    blockUsed = 0;
                }
                var count = Math.min(left, block.length - blockUsed);
                System.arraycopy(data, from, block, blockUsed, count);
                var last = segmentCount - 1;
                if (last >= 0 && segments[last] == block && segmentOffsets[last] + segmentLengths[last] == blockUsed) {
                    segmentLengths[last] += count;
                } else {
                    addSegment(block, blockUsed, count);
                }
                blockUsed += count;
                from += count;
                left -= count;
            }
            size += length;
            return;
        }
        writeToFile(data, offset, length);
    }

    /**
     * Appends a whole array by reference.
     *
     * <p>The array must never change afterwards, as a {@link com.github.auties00.smalt.track.Packet}
     * payload never does.
     *
     * @param data the bytes
     * @throws IOException if the temporary file cannot be created or written
     */
    void hold(byte[] data) throws IOException {
        if (segments != null && size + data.length <= MEMORY_LIMIT) {
            if (data.length > 0) {
                addSegment(data, 0, data.length);
            }
            size += data.length;
            return;
        }
        writeToFile(data, 0, data.length);
    }

    /**
     * Records an in-memory segment.
     *
     * @param data the array
     * @param offset the index of the segment's first byte
     * @param length the segment size
     */
    private void addSegment(byte[] data, int offset, int length) {
        if (segmentCount == segments.length) {
            var capacity = segmentCount * 2;
            segments = Arrays.copyOf(segments, capacity);
            segmentOffsets = Arrays.copyOf(segmentOffsets, capacity);
            segmentLengths = Arrays.copyOf(segmentLengths, capacity);
        }
        segments[segmentCount] = data;
        segmentOffsets[segmentCount] = offset;
        segmentLengths[segmentCount] = length;
        segmentCount++;
    }

    /**
     * Appends bytes to the temporary file, spilling the in-memory data first.
     *
     * @param data the source array
     * @param offset the index of the first byte
     * @param length the number of bytes
     * @throws IOException if the temporary file cannot be created or written
     */
    private void writeToFile(byte[] data, int offset, int length) throws IOException {
        if (file == null) {
            spill();
        }
        file.write(size, data, offset, length);
        size += length;
    }

    /**
     * Moves the in-memory data to a new temporary file.
     *
     * @throws IOException if the file cannot be created or written
         */
    private void spill() throws IOException {
        var spilled = ScratchFile.create(directory, "smalt-mp4-", ".mdat");
        try {
            var position = new long[1];
            drain((data, offset, length) -> {
                spilled.write(position[0], data, offset, length);
                position[0] += length;
            });
        } catch (Throwable exception) {
            try {
                spilled.close();
            } catch (IOException closeFailure) {
                exception.addSuppressed(closeFailure);
            }
            throw exception;
        }
        file = spilled;
        release();
    }

    /**
     * Writes every in-memory segment, in order, at the channel's current position.
     *
     * <p>Segments smaller than the staging buffer are gathered into it, so each output write
     * carries up to {@value #STAGING} bytes.
     *
     * @param <X> the exception of the destination
     * @param output the destination
     * @throws IOException if writing fails
     * @throws X if the destination fails otherwise
     */
    private <X extends Exception> void drain(Output<X> output) throws IOException, X {
        byte[] staging = null;
        var staged = 0;
        for (var index = 0; index < segmentCount; index++) {
            var data = segments[index];
            var offset = segmentOffsets[index];
            var length = segmentLengths[index];
            if (length >= STAGING) {
                if (staged > 0) {
                    writeFully(output, staging, 0, staged);
                    staged = 0;
                }
                writeFully(output, data, offset, length);
                continue;
            }
            if (staging == null) {
                staging = new byte[STAGING];
            }
            if (staged + length > STAGING) {
                writeFully(output, staging, 0, staged);
                staged = 0;
            }
            System.arraycopy(data, offset, staging, staged, length);
            staged += length;
        }
        if (staged > 0) {
            writeFully(output, staging, 0, staged);
        }
    }

    /**
     * Writes a range of bytes completely.
     *
     * @param <X> the exception of the destination
     * @param output the destination
     * @param data the bytes
     * @param offset the index of the first byte
     * @param length the number of bytes
     * @throws IOException if writing fails
     * @throws X if the destination fails otherwise
     */
    private static <X extends Exception> void writeFully(Output<X> output, byte[] data, int offset, int length)
            throws IOException, X {
        output.write(data, offset, length);
    }

    /**
     * Drops every reference to in-memory data.
     */
    private void release() {
        segments = null;
        segmentOffsets = null;
        segmentLengths = null;
        segmentCount = 0;
        block = null;
    }

    /**
     * Copies every appended byte to a sink at its current position.
     *
     * @param sink the destination
     * @throws IOException if reading the spool or writing the output fails
     * @throws InterruptedException if the thread is interrupted while it waits for the output
     */
    void transferTo(MediaSink sink) throws IOException, InterruptedException {
        if (segments != null) {
            drain((data, offset, length) -> sink.write(ByteBuffer.wrap(data, offset, length)));
            return;
        }
        transferTo(sink, 0, size);
    }

    /**
     * Copies a range of the appended bytes to a sink at its current position.
     *
     * @param sink the destination
     * @param from the index of the first byte copied
     * @param length the number of bytes copied
     * @throws IndexOutOfBoundsException if the range is not within the appended bytes
     * @throws IOException if reading the spool or writing the output fails
     * @throws InterruptedException if the thread is interrupted while it waits for the output
     */
    void transferTo(MediaSink sink, long from, long length) throws IOException, InterruptedException {
        if (from < 0 || length < 0 || from > size - length) {
            throw new IndexOutOfBoundsException("range " + from + " + " + length + " outside " + size + " bytes");
        }
        Output<InterruptedException> output = (data, start, count) -> sink.write(ByteBuffer.wrap(data, start, count));
        if (segments != null) {
            var start = 0L;
            for (var index = 0; index < segmentCount && length > 0; index++) {
                var segmentLength = segmentLengths[index];
                if (start + segmentLength > from) {
                    var skip = (int) Math.max(0, from - start);
                    var count = (int) Math.min(segmentLength - skip, length);
                    writeFully(output, segments[index], segmentOffsets[index] + skip, count);
                    from += count;
                    length -= count;
                }
                start += segmentLength;
            }
            return;
        }
        var position = from;
        var end = from + length;
        var chunk = new byte[(int) Math.min(1 << 20, end - position)];
        while (position < end) {
            var read = read(position, chunk, (int) Math.min(chunk.length, end - position));
            sink.write(ByteBuffer.wrap(chunk, 0, read));
            position += read;
        }
    }

    /**
     * Reads appended bytes, whatever interrupts the thread.
     *
     * @param from the index of the first byte
     * @param target the array to fill from its start
     * @param length the most bytes to read, positive
     * @return the number of bytes read, positive
     * @throws IOException if the temporary file cannot be read or the range starts past the appended bytes
     */
    @Override
    public int read(long from, byte[] target, int length) throws IOException {
        if (from < 0 || from >= size) {
            throw new EOFException("media data spool ended at " + from + " of " + size + " bytes");
        }
        length = (int) Math.min(length, size - from);
        if (segments == null) {
            var read = file.read(from, target, 0, length);
            if (read <= 0) {
                throw new EOFException("media data spool ended at " + from + " of " + size + " bytes");
            }
            return read;
        }
        var start = 0L;
        var done = 0;
        for (var index = 0; index < segmentCount && done < length; index++) {
            var segmentLength = segmentLengths[index];
            if (start + segmentLength > from) {
                var skip = (int) (from - start);
                var count = Math.min(segmentLength - skip, length - done);
                System.arraycopy(segments[index], segmentOffsets[index] + skip, target, done, count);
                done += count;
                from += count;
            }
            start += segmentLength;
        }
        return done;
    }

    /**
     * Saves what later appends change, for a call of a muxer that may be taken back.
     *
     * @return puts the spool back to its state at the time of this call, its file too if it was created since
     */
    Runnable undo() {
        var segments = this.segments;
        var segmentOffsets = this.segmentOffsets;
        var segmentLengths = this.segmentLengths;
        var segmentCount = this.segmentCount;
        var lastLength = segments != null && segmentCount > 0 ? segmentLengths[segmentCount - 1] : 0;
        var block = this.block;
        var blockUsed = this.blockUsed;
        var file = this.file;
        var size = this.size;
        return () -> {
            if (this.file != file) {
                try {
                    this.file.close();
                } catch (IOException _) {
                    // a copy of data the spool still holds in memory
                }
            }
            if (segments != null) {
                // what appends added past the saved count was zero before
                Arrays.fill(segments, segmentCount, segments.length, null);
                Arrays.fill(segmentOffsets, segmentCount, segmentOffsets.length, 0);
                Arrays.fill(segmentLengths, segmentCount, segmentLengths.length, 0);
                if (segmentCount > 0) {
                    segmentLengths[segmentCount - 1] = lastLength;
                }
            }
            if (block != null) {
                Arrays.fill(block, blockUsed, block.length, (byte) 0);
            }
            this.segments = segments;
            this.segmentOffsets = segmentOffsets;
            this.segmentLengths = segmentLengths;
            this.segmentCount = segmentCount;
            this.block = block;
            this.blockUsed = blockUsed;
            this.file = file;
            this.size = size;
        };
    }

    /**
     * Releases the memory and deletes the temporary file.
     *
     * <p>The temporary file is deleted when its handle closes; a failure to close the handle leaves the file to the
     * system, since nothing written depends on it any more.
     */
    @Override
    public void close() {
        release();
        if (file != null) {
            try {
                file.close();
            } catch (IOException _) {
                // the spool holds a copy of data already written, or of an output being abandoned
            } finally {
                file = null;
            }
        }
    }

    /**
     * The destination of {@link #drain}.
     *
     * @param <X> the exception of the destination
     */
    @FunctionalInterface
    private interface Output<X extends Exception> {
        /**
         * Writes bytes.
         *
         * @param data the bytes
         * @param offset the index of the first byte
         * @param length the number of bytes
         * @throws IOException if writing fails
         * @throws X if the destination fails otherwise
         */
        void write(byte[] data, int offset, int length) throws IOException, X;
    }
}
