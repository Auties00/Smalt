package com.github.auties00.smalt.desktop.sound;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.audio.AudioReaderOptions;
import com.github.auties00.smalt.audio.SampleFormat;
import com.github.auties00.smalt.desktop.internal.Interruptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Rational;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * Streams the samples an {@link AudioReader} decodes as interleaved PCM bytes of one
 * {@link AudioFormat}.
 *
 * <p>Bytes are produced one decoded block at a time and always in whole frames. A decoding failure
 * surfaces as an {@link IOException} whose cause is the {@link MediaException}. The samples of a reader of
 * {@link SampleFormat#INTEGER} are written as integers, every bit kept ({@link #exact}).
 */
final class DecodingInputStream extends InputStream {
    /**
     * The codecs whose integer samples can have more bits than a float holds exactly.
     */
    private static final Set<Codec> WIDE_INTEGER_CODECS = EnumSet.of(Codec.FLAC, Codec.ALAC, Codec.PCM_S24LE,
            Codec.PCM_S24BE, Codec.PCM_S32LE, Codec.PCM_S32BE);

    /**
     * Opens the reader on the first read, or {@code null} once it is open.
     */
    private Opener opener;

    /**
     * The reader, or {@code null} before the first read of a stream made with an opener.
     */
    private AudioReader reader;

    /**
     * The format of the bytes.
     */
    private final AudioFormat format;

    /**
     * Closed with this stream, after the reader, or {@code null}.
     */
    private final Closeable owner;

    /**
     * The bytes of the current block.
     */
    private byte[] block = new byte[0];

    /**
     * The index in {@link #block} of the next byte.
     */
    private int position;

    /**
     * The number of valid bytes in {@link #block}.
     */
    private int limit;

    /**
     * Whether the reader reached its end.
     */
    private boolean ended;

    /**
     * Whether the stream is closed.
     */
    private boolean closed;

    /**
     * The source of the reader to replace through {@link #exact} on the first read, or {@code null}.
     */
    private MediaSource exactSource;

    /**
     * The options the reader to replace was opened with.
     */
    private AudioReaderOptions exactOptions;

    /**
     * Constructs the stream.
     *
     * @param reader the reader; closed with this stream
     * @param format the PCM format of the bytes, with the reader's channel count
     * @param owner closed with this stream, after the reader, or {@code null}
     */
    DecodingInputStream(AudioReader reader, AudioFormat format, Closeable owner) {
        this.reader = Objects.requireNonNull(reader, "reader");
        this.format = Objects.requireNonNull(format, "format");
        this.owner = owner;
    }

    /**
     * Constructs a stream whose reader is opened by its first read, so that reading the source, which may fail,
     * happens in a method that can report the failure.
     *
     * @param opener opens the reader; the reader is closed with this stream
     * @param format the PCM format of the bytes, with the reader's channel count
     * @param owner closed with this stream, after the reader, or {@code null}
     */
    DecodingInputStream(Opener opener, AudioFormat format, Closeable owner) {
        this.opener = Objects.requireNonNull(opener, "opener");
        this.format = Objects.requireNonNull(format, "format");
        this.owner = owner;
    }

    /**
     * Opens the reader of a stream.
     */
    @FunctionalInterface
    interface Opener {
        /**
         * Opens the reader.
         *
         * @return the reader
         * @throws IOException if reading the source fails
         * @throws MediaException if the source cannot be decoded
         * @throws InterruptedException if the thread is interrupted while it waits for the source
         */
        AudioReader open() throws IOException, MediaException, InterruptedException;
    }

    /**
     * Returns the number of frames a reader outputs when the track declares it exactly: the declared duration of a
     * PCM or FLAC track whose time base is its sample period, read at its own rate.
     *
     * @param reader the reader, positioned at the start
     * @return the number of frames, or {@link AudioSystem#NOT_SPECIFIED} when it is not known exactly
     */
    static long frameLength(AudioReader reader) {
        var track = reader.track();
        var codec = track.codec();
        var rate = track.sampleRate();
        if (!codec.isPcm() && codec != Codec.FLAC || track.duration() < 0 || track.skipSamples() != 0 || rate <= 0
                || reader.sampleRate() != rate
                || !track.timeBase().reduce().equals(Rational.timeBaseOf(rate).reduce())) {
            return AudioSystem.NOT_SPECIFIED;
        }
        return track.duration();
    }

    /**
     * Makes the first read replace the reader through {@link #exact}.
     *
     * @param source the source the reader reads
     * @param options the options the reader was opened with
     * @return this stream
     */
    DecodingInputStream exactly(MediaSource source, AudioReaderOptions options) {
        this.exactSource = Objects.requireNonNull(source, "source");
        this.exactOptions = Objects.requireNonNull(options, "options");
        return this;
    }

    /**
     * Returns the reader a stream of integer PCM bytes reads: a reader of the codec's integer samples in place of
     * a float reader when the bytes hold more bits than a float does, so that the samples keep their low bits.
     *
     * @param reader the float reader, positioned at the start; closed when replaced, and left open when this method
     * fails
     * @param source the source the reader reads
     * @param options the options the reader was opened with
     * @param format the format of the bytes
     * @return {@code reader}, or an integer reader of the same track
     * @throws IOException if reading the source fails
     * @throws MediaException if the source cannot be decoded
     * @throws InterruptedException if the thread is interrupted
     */
    static AudioReader exact(AudioReader reader, MediaSource source, AudioReaderOptions options, AudioFormat format)
            throws IOException, MediaException, InterruptedException {
        var encoding = format.getEncoding();
        if (format.getSampleSizeInBits() <= 24 || options.sampleRate().isPresent() || options.layout().isPresent()
                || !(AudioFormat.Encoding.PCM_SIGNED.equals(encoding)
                || AudioFormat.Encoding.PCM_UNSIGNED.equals(encoding))
                || !WIDE_INTEGER_CODECS.contains(reader.track().codec())) {
            return reader;
        }
        var integers = AudioReader.open(source, options.toBuilder().sampleFormat(SampleFormat.INTEGER).build());
        reader.close();
        return integers;
    }

    @Override
    public int read() throws IOException {
        if (!fill()) {
            return -1;
        }
        return block[position++] & 0xFF;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, buffer.length);
        if (length == 0) {
            return 0;
        }
        var done = 0;
        while (done < length) {
            try {
                if (!fill()) {
                    break;
                }
            } catch (InterruptedIOException exception) {
                if (done == 0) {
                    throw exception;
                }
                // the interrupt status is set: the bytes read so far are returned, and the next read reports it
                return done;
            }
            var count = Math.min(length - done, limit - position);
            System.arraycopy(block, position, buffer, offset + done, count);
            position += count;
            done += count;
        }
        return done == 0 ? -1 : done;
    }

    @Override
    public int available() {
        return limit - position;
    }

    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (reader != null) {
                reader.close();
            }
        } finally {
            if (owner != null) {
                owner.close();
            }
        }
    }

    /**
     * Decodes the next block when the current one is consumed.
     *
     * @return {@code true} when bytes are available, {@code false} at the end
     * @throws IOException if the stream is closed or decoding fails
     */
    private boolean fill() throws IOException {
        try {
            if (closed) {
                throw new IOException("the stream is closed");
            }
            while (position == limit) {
                if (ended) {
                    return false;
                }
                try {
                    if (reader == null) {
                        reader = opener.open();
                        opener = null;
                    }
                    if (exactSource != null) {
                        reader = exact(reader, exactSource, exactOptions, format);
                        exactSource = null;
                        exactOptions = null;
                    }
                    if (reader.sampleFormat() == SampleFormat.INTEGER) {
                        var decoded = reader.readIntegers();
                        if (decoded == null) {
                            ended = true;
                            return false;
                        }
                        reserve(decoded.frames());
                        limit = SampledAudio.writeIntegers(decoded, format, block);
                    } else {
                        var decoded = reader.read();
                        if (decoded == null) {
                            ended = true;
                            return false;
                        }
                        reserve(decoded.frames());
                        limit = SampledAudio.write(decoded, format, block, 0);
                    }
                    position = 0;
                } catch (MediaException exception) {
                    throw new IOException("cannot decode the audio: " + exception.getMessage(), exception);
                }
            }
            return true;
        } catch (InterruptedException exception) {
            // the reader is where it was: the next read goes on
            throw Interruptions.restore(exception);
        }
    }

    /**
     * Grows {@link #block} to hold a number of frames.
     *
     * @param frames the number of frames
     */
    private void reserve(int frames) {
        var size = frames * SampledAudio.frameSize(format);
        if (block.length < size) {
            block = new byte[size];
        }
    }
}
