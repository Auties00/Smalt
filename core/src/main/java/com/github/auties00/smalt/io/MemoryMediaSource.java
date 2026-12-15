package com.github.auties00.smalt.io;

import java.io.EOFException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;

/**
 * Provides the random-access reads of a {@link MediaSource} over bytes that are already in memory: a byte array, the
 * remaining bytes of a {@link ByteBuffer}, or a {@link MemorySegment}.
 *
 * <p>A read never waits and never fails, so {@link #read(long, byte[], int, int)} declares no exception and
 * {@link #readFully(long, byte[], int, int)} only the {@link EOFException} of a read past the end. The sources of
 * {@link MediaSource#of(byte[])}, {@link MediaSource#of(byte[], int, int)}, {@link MediaSource#of(ByteBuffer)} and
 * {@link MediaSource#of(MemorySegment)} are the only implementations: the bytes are shared with the caller, not
 * copied, and must not change while the source is in use.
 *
 * <p>The {@code byte[]} overloads of the registries ({@code Images}, {@code Containers}, {@code TagEditor} and
 * {@code Media}) read their input through a source of this type: they never declare {@link java.io.IOException},
 * those that decode or otherwise compute declare {@link InterruptedException}, since an interrupt of their thread
 * stops the work, and an input that ends before its structure says it does is a
 * {@link com.github.auties00.smalt.exception.MediaException.Malformed MediaException.Malformed}, since no transport
 * could deliver the missing bytes later.
 *
 * <p>Instances are immutable and thread-safe.
 */
public sealed interface MemoryMediaSource extends MediaSource permits ByteArrayMediaSource, SegmentMediaSource {
    /**
     * {@inheritDoc}
     *
     * <p>The read copies from memory: it never waits and never fails.
     *
     * @throws IndexOutOfBoundsException if the {@code buffer} range is invalid or {@code position} is negative
     */
    @Override
    int read(long position, byte[] buffer, int offset, int length);

    /**
     * {@inheritDoc}
     *
     * @implSpec The default implementation reads once: a read of memory stores every byte up to the end of the
     * source.
     *
     * @throws IndexOutOfBoundsException if the {@code buffer} range is invalid or {@code position} is negative
     * @throws EOFException if the source ends before {@code length} bytes were read
     */
    @Override
    default void readFully(long position, byte[] buffer, int offset, int length) throws EOFException {
        var read = read(position, buffer, offset, length);
        if (read < length) {
            throw new EOFException("the source ends at offset " + (position + Math.max(read, 0))
                    + ", inside a read of " + length + " bytes at offset " + position);
        }
    }

    /**
     * Releases nothing: the bytes belong to the caller, and an arena of a {@link MemorySegment} stays open.
     */
    @Override
    void close();
}
