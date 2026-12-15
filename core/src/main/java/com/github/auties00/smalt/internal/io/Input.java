package com.github.auties00.smalt.internal.io;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.DataReference;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.MemoryMediaSource;

import java.io.EOFException;
import java.io.IOException;
import java.util.Objects;

/**
 * Reads a media input positionally, failing with the exceptions of the input it reads, so that a parser written once
 * declares {@link IOException} and {@link InterruptedException} when it reads a {@link MediaSource} and neither when
 * it reads a {@link MemoryMediaSource}.
 *
 * <p>A parser generic over the input takes an {@code Input<X, Y, ?>} and declares {@code throws X, Y} beside its
 * media categories, or an {@code Input<X, Y, E>} and {@code throws X, Y, E} when it reads exact ranges with
 * {@link #readFully}. The input of a source ({@link #of(MediaSource)}) fails as the source does: {@code X} is
 * {@link IOException}, {@code Y} is {@link InterruptedException} and {@code E}, an exact read past the end, is
 * {@link EOFException}. The input of memory ({@link #of(MemoryMediaSource)}) never fails a read: {@code X} and
 * {@code Y} are {@link RuntimeException}, that is none, and {@code E} is {@link MediaException.Malformed}, since bytes
 * the structure needs past the end of an input in memory make the input itself wrong.
 *
 * @param <X> the exception of a failed read, or {@link RuntimeException} for none
 * @param <Y> the exception of an interrupted wait, or {@link RuntimeException} for none
 * @param <E> the exception of an exact read past the end
 */
public sealed interface Input<X extends Exception, Y extends Exception, E extends Exception> {
    /**
     * Returns the input of a source.
     *
     * @param source the source to read
     * @return the input, failing as the source fails
     */
    static Input<IOException, InterruptedException, EOFException> of(MediaSource source) {
        return new Source(Objects.requireNonNull(source, "source"));
    }

    /**
     * Returns the input of bytes in memory.
     *
     * @param source the source over the bytes
     * @return the input, which fails only an exact read past the end, with {@link MediaException.Malformed}
     */
    static Input<RuntimeException, RuntimeException, MediaException.Malformed> of(MemoryMediaSource source) {
        return new Memory(Objects.requireNonNull(source, "source"));
    }

    /**
     * {@return the source this input reads}
     */
    MediaSource source();

    /**
     * {@return the number of bytes of the input, or {@code -1} when it is not known in advance}
     */
    default long size() {
        return source().size();
    }

    /**
     * Reads up to {@code length} bytes at an absolute offset, as {@link MediaSource#read} does.
     *
     * @param position the absolute offset of the first byte; non-negative
     * @param buffer the destination
     * @param offset the index in {@code buffer} of the first byte stored
     * @param length the maximum number of bytes; non-negative
     * @return the number of bytes stored, at least 1 when {@code length} is positive, or {@code -1} when
     * {@code length} is positive and {@code position} is at or past the end
     * @throws IndexOutOfBoundsException if the {@code buffer} range is invalid or {@code position} is negative
     * @throws X if reading fails
     * @throws Y if the thread is interrupted while it waits for the input
     */
    int read(long position, byte[] buffer, int offset, int length) throws X, Y;

    /**
     * Reads exactly {@code length} bytes at an absolute offset.
     *
     * @param position the absolute offset of the first byte; non-negative
     * @param buffer the destination
     * @param offset the index in {@code buffer} of the first byte stored
     * @param length the exact number of bytes; non-negative
     * @throws IndexOutOfBoundsException if the {@code buffer} range is invalid or {@code position} is negative
     * @throws X if reading fails
     * @throws Y if the thread is interrupted while it waits for the input
     * @throws E if the input ends first
     */
    void readFully(long position, byte[] buffer, int offset, int length) throws X, Y, E;

    /**
     * Reads up to {@code length} bytes at an absolute offset, stopping early only where the input ends.
     *
     * <p>A short input is not an error: the count tells how many bytes were stored. A negative position reads
     * nothing.
     *
     * @param position the absolute offset of the first byte
     * @param buffer the destination
     * @param offset the index in {@code buffer} of the first byte stored
     * @param length the number of bytes wanted; non-negative
     * @return the number of bytes stored, from 0 to {@code length}
     * @throws IndexOutOfBoundsException if the {@code buffer} range is invalid
     * @throws X if reading fails
     * @throws Y if the thread is interrupted while it waits for the input
     */
    int readAvailable(long position, byte[] buffer, int offset, int length) throws X, Y;

    /**
     * Reads the whole input into a new array.
     *
     * <p>The input of a source reads it as {@link SourceBytes#readAll(MediaSource, MediaLimits, boolean)} does; the
     * input of memory copies its bytes and ignores {@code once}.
     *
     * @param limits the bound on the input size
     * @param once whether this is the last read of a source that reads its input once
     * @return the bytes, which the caller owns
     * @throws X if reading fails
     * @throws MediaException.Malformed if a source ends before its declared size
     * @throws MediaException.LimitExceeded if the input is larger than {@link MediaLimits#maxBytes()}
     * @throws Y if the thread is interrupted while it waits for the input
     */
    byte[] readAll(MediaLimits limits, boolean once) throws X, MediaException.Malformed, MediaException.LimitExceeded,
            Y;

    /**
     * Returns the input of a range of this input, which reads and fails as this input does.
     *
     * @param start the offset of the first byte of the range; non-negative, and at most the size when it is known
     * @param length the number of bytes of the range, or {@code -1} for every byte after {@code start}; at most the
     * bytes after {@code start} when the size is known
     * @return the input of the range, whose offset zero is {@code start}
     * @throws IllegalArgumentException if the range does not lie inside an input of known size
     */
    Input<X, Y, E> slice(long start, long length);

    /**
     * Returns the input of the file a data reference names, as a resolver opens it, which reads and fails as this
     * input does.
     *
     * <p>The input of memory resolves nothing and never asks the resolver: a decode in memory reads only the memory
     * it is given.
     *
     * @param resolver the resolver of the files data references name
     * @param reference the data reference that names the file
     * @return the input of the file, which the caller releases by closing its {@link #source()}, or {@code null}
     * when the reference is not resolved
     * @throws X if opening the file fails
     * @throws Y if the thread is interrupted while it waits for the resolver
     */
    Input<X, Y, E> resolve(DataReferenceResolver resolver, DataReference reference) throws X, Y;

    /**
     * Runs an operation that reads the source of this input through a component that reads only a
     * {@link MediaSource}, failing as this input does.
     *
     * <p>The input of a source passes its source and lets the operation's failures through. The input of memory
     * passes its source in memory: an exact read past its end ({@link EOFException}) is
     * {@link MediaException.Malformed}, as an exact read of this input past its end is, and any other
     * {@link IOException}, which reads of memory cannot cause, is an {@link AssertionError}, at the boundary of
     * {@link InMemory}: the operation must do no I/O but reads of the source it is given. Either way an
     * {@link InterruptedException} of the operation passes through, since the operation may compute.
     *
     * @param <T> the result type
     * @param operation reads the source
     * @return the result of the operation
     * @throws X if reading the input fails
     * @throws MediaException if the operation fails with one
     * @throws InterruptedException if the thread is interrupted while it waits for the input or while the operation
     * computes
     */
    <T> T throughSource(IoFunction<MediaSource, T, MediaException> operation)
            throws X, MediaException, InterruptedException;

    /**
     * Reads a {@link MediaSource}.
     *
     * @param source the source to read
     */
    record Source(MediaSource source) implements Input<IOException, InterruptedException, EOFException> {
        @Override
        public int read(long position, byte[] buffer, int offset, int length) throws IOException, InterruptedException {
            return source.read(position, buffer, offset, length);
        }

        @Override
        public void readFully(long position, byte[] buffer, int offset, int length)
                throws IOException, InterruptedException {
            source.readFully(position, buffer, offset, length);
        }

        /**
         * {@inheritDoc}
         *
         * @throws IOException if reading fails, or a read returns no byte before the end of the source
         * @throws InterruptedException if the thread is interrupted
         */
        @Override
        public int readAvailable(long position, byte[] buffer, int offset, int length)
                throws IOException, InterruptedException {
            Objects.checkFromIndexSize(offset, length, buffer.length);
            if (position < 0) {
                return 0;
            }
            var done = 0;
            while (done < length) {
                var read = source.read(position + done, buffer, offset + done, length - done);
                if (read < 0) {
                    break;
                }
                if (read == 0) {
                    throw new IOException("the source returned no bytes at offset " + (position + done)
                            + " before its end");
                }
                done += read;
            }
            return done;
        }

        @Override
        public byte[] readAll(MediaLimits limits, boolean once)
                throws IOException, MediaException.Malformed, MediaException.LimitExceeded, InterruptedException {
            return SourceBytes.readAll(source, limits, once);
        }

        @Override
        public Input<IOException, InterruptedException, EOFException> slice(long start, long length) {
            var size = source.size();
            if (start < 0 || length < -1 || size >= 0 && (start > size || length > size - start)) {
                throw new IllegalArgumentException("range " + start + "+" + length + " outside a source of size "
                        + size);
            }
            return new Source(new SlicedSource(source, start, length));
        }

        @Override
        public Input<IOException, InterruptedException, EOFException> resolve(DataReferenceResolver resolver,
                                                                              DataReference reference)
                throws IOException, InterruptedException {
            var resolved = resolver.resolve(reference);
            var file = resolved == null ? null : resolved.orElse(null);
            return file == null ? null : new Source(file);
        }

        @Override
        public <T> T throughSource(IoFunction<MediaSource, T, MediaException> operation)
                throws IOException, MediaException, InterruptedException {
            return operation.apply(source);
        }
    }

    /**
     * Reads bytes in memory.
     *
     * @param source the source over the bytes
     */
    record Memory(MemoryMediaSource source)
            implements Input<RuntimeException, RuntimeException, MediaException.Malformed> {
        @Override
        public int read(long position, byte[] buffer, int offset, int length) {
            return source.read(position, buffer, offset, length);
        }

        /**
         * {@inheritDoc}
         *
         * @throws MediaException.Malformed if the input ends first, at the offset of its end
         */
        @Override
        public void readFully(long position, byte[] buffer, int offset, int length) throws MediaException.Malformed {
            var read = source.read(position, buffer, offset, length);
            if (read < length) {
                var end = position + Math.max(read, 0);
                throw new MediaException.Malformed("the data ends at offset " + end + ", inside a read of " + length
                        + " bytes at offset " + position, end);
            }
        }

        @Override
        public int readAvailable(long position, byte[] buffer, int offset, int length) {
            Objects.checkFromIndexSize(offset, length, buffer.length);
            if (position < 0) {
                return 0;
            }
            return Math.max(0, source.read(position, buffer, offset, length));
        }

        @Override
        public byte[] readAll(MediaLimits limits, boolean once) throws MediaException.LimitExceeded {
            return SourceBytes.readAll(source, limits);
        }

        @Override
        public Input<RuntimeException, RuntimeException, MediaException.Malformed> slice(long start, long length) {
            var size = source.size();
            if (start < 0 || length < -1 || start > size || length > size - start) {
                throw new IllegalArgumentException("range " + start + "+" + length + " outside a source of size "
                        + size);
            }
            var count = length < 0 ? size - start : length;
            return switch (source) {
                case ArrayBacked array -> new Memory(MediaSource.of(array.array(),
                        array.arrayOffset() + (int) start, (int) count));
                case SegmentBacked segment -> new Memory(MediaSource.of(segment.segment().asSlice(start, count)));
                default -> throw new AssertionError("a source in memory is backed by an array or a segment");
            };
        }

        @Override
        public Input<RuntimeException, RuntimeException, MediaException.Malformed> resolve(
                DataReferenceResolver resolver, DataReference reference) {
            return null;
        }

        @Override
        public <T> T throughSource(IoFunction<MediaSource, T, MediaException> operation)
                throws MediaException, InterruptedException {
            return InMemory.run(() -> operation.apply(source));
        }
    }
}
