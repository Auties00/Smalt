package com.github.auties00.smalt.audio.pcm;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioDecoder;
import com.github.auties00.smalt.audio.AudioDecoderOptions;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.DoubleAudioBuffer;
import com.github.auties00.smalt.audio.IntegerAudioBuffer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.check.Checks;
import com.github.auties00.smalt.internal.codec.DecoderRestarts;
import com.github.auties00.smalt.internal.codec.PendingOutput;
import com.github.auties00.smalt.internal.codec.WaveformConcealer;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;

import java.util.Objects;

/**
 * Decodes uncompressed PCM packets into planar float samples.
 *
 * <p>Every {@code PCM_*} {@link Codec} is supported: unsigned and signed 8-bit, signed 16, 24
 * (three packed bytes), 32 and 64-bit integers, 32 and 64-bit IEEE floats, each in the byte order
 * the codec names; G.711 A-law and mu-law are not decoded. A packet holds whole interleaved frames of
 * {@code channels * bytesPerSample} bytes, which decode to a single block; trailing bytes that do not
 * complete a frame are ignored, and a packet shorter than a frame yields no block. Nothing is held back
 * between packets, and packets may follow {@link #finish()}.
 *
 * <p>Integers of {@code n} bits are scaled by {@code 2^-(n-1)}, so the most negative value maps
 * to exactly {@code -1.0}; unsigned 8-bit samples are first offset by 128, and 64-bit samples are
 * rounded to the nearest float before they are scaled. Finite
 * float samples pass through unchanged; NaN decodes to zero and infinities to {@code +-1}, so a
 * hostile file cannot poison later processing.
 *
 * <p>Integer formats of up to 32 bits also decode to their integers bit for bit
 * ({@link #pollIntegers()}): unsigned 8-bit samples offset by 128 as 8-bit
 * samples. Every format also decodes to 64-bit
 * floats ({@link #pollDoubles()}), scaled as above but at double precision: exact
 * for 64-bit floats and every integer format but 64-bit integers, which are rounded to the nearest
 * double.
 *
 * <p>The track must declare its sample rate and channel layout (or at least a channel count
 * through its layout), because raw PCM carries neither.
 *
 * <p>A lost span ({@link #conceal(int)}) is produced exactly, its concealment unit being one sample: it
 * repeats the last pitch period of the decoded signal, from 10 ms on the last two and from 20 ms the last three,
 * fading linearly to silence between 10 and 60 ms, and the blocks that follow it are overlapped with the
 * repetition over 4 to 10 ms, as ITU-T G.711 Appendix I conceals G.711 frames. Concealment continues the float
 * output of {@link #poll()} only: a decoder driven through its integer or double output keeps no
 * history, so it conceals with silence and does not overlap the blocks after the loss.
 *
 * <p>Instances are not thread-safe.
 */
public final class PcmDecoder implements AudioDecoder {
    static {
        // a restart reproduces the state after the packets a seek decodes before its point
        DecoderRestarts.register(PcmDecoder.class, decoder -> true);
    }

    /**
     * The scale applied to 8-bit integers.
     */
    private static final float SCALE_8 = 0x1p-7f;

    /**
     * The scale applied to 16-bit integers.
     */
    private static final float SCALE_16 = 0x1p-15f;

    /**
     * The scale applied to 24-bit integers.
     */
    private static final float SCALE_24 = 0x1p-23f;

    /**
     * The scale applied to 32-bit integers.
     */
    private static final float SCALE_32 = 0x1p-31f;

    /**
     * The scale applied to 64-bit integers.
     */
    private static final float SCALE_64 = 0x1p-63f;

    /**
     * The coding format decoded.
     */
    private final Codec codec;

    /**
     * The channel layout of the output.
     */
    private final ChannelLayout layout;

    /**
     * The sampling rate of the output.
     */
    private final int sampleRate;

    /**
     * The number of bytes of one coded sample.
     */
    private final int bytesPerSample;

    /**
     * The number of bytes of one interleaved frame.
     */
    private final int frameSize;

    /**
     * The float block, reallocated when a packet exceeds its capacity.
     */
    private AudioBuffer buffer;

    /**
     * The sample size of the integer output, or 0 for formats without one.
     */
    private final int integerBits;

    /**
     * The integer block, or {@code null} before the first integer decode.
     */
    private IntegerAudioBuffer integers;

    /**
     * The double block, or {@code null} before the first double decode.
     */
    private DoubleAudioBuffer doubles;

    /**
     * The concealment of lost spans, fed with every float block.
     */
    private final WaveformConcealer concealer;

    private final PendingOutput output = new PendingOutput();

    /**
     * The data of the packet whose block is due, or {@code null}.
     */
    private byte[] coded;

    /**
     * The number of concealed samples per channel still due.
     */
    private int concealing;

    /**
     * Constructs a decoder for a PCM track under the default limits.
     *
     * @param track the track to decode
     * @throws IllegalArgumentException if the track's codec is not a PCM codec
     * @throws MediaException.Malformed if the track declares no sample rate or no layout
     * @throws MediaException.Unsupported if the track's codec is G.711 A-law or mu-law
     * @throws MediaException.LimitExceeded if the channel count or the buffers its sampling rate needs exceed the
     * default limits
     * @throws MediaException if the content cannot be handled for another reason
     */
    public PcmDecoder(AudioTrack track) throws MediaException {
        this(track, AudioDecoderOptions.defaults());
    }

    /**
     * Constructs a decoder for a PCM track.
     *
     * @param track the track to decode
     * @param options the decoding options, whose limits bound the channel count and the buffers the sampling rate
     * needs
     * @throws IllegalArgumentException if the track's codec is not a PCM codec
     * @throws MediaException.Malformed if the track declares no sample rate or no layout
     * @throws MediaException.Unsupported if the track's codec is G.711 A-law or mu-law
     * @throws MediaException.LimitExceeded if the channel count or the buffers its sampling rate needs exceed the
     * options' limits
     * @throws MediaException if the content cannot be handled for another reason
     */
    public PcmDecoder(AudioTrack track, AudioDecoderOptions options) throws MediaException {
        Objects.requireNonNull(track, "track");
        Objects.requireNonNull(options, "options");
        this.codec = track.codec();
        if (!codec.isPcm()) {
            throw new IllegalArgumentException(codec + " is not a PCM codec");
        }
        if (codec == Codec.PCM_ALAW || codec == Codec.PCM_MULAW) {
            throw new MediaException.Unsupported.MissingProvider(codec, "G.711 is not decoded", null);
        }
        if (track.sampleRate() <= 0) {
            throw new MediaException.Malformed("PCM track without a sample rate");
        }
        this.sampleRate = track.sampleRate();
        this.layout = track.layout().orElseThrow(() -> new MediaException.Malformed("PCM track without a channel layout"));
        LimitChecks.checkChannels(options.limits(), layout.channels());
        LimitChecks.checkAllocation(options.limits(), WaveformConcealer.footprint(layout.channels(), sampleRate));
        this.bytesPerSample = bytesPerSample(codec);
        this.frameSize = bytesPerSample * layout.channels();
        this.buffer = new AudioBuffer(layout, sampleRate, 0);
        this.concealer = new WaveformConcealer(layout.channels(), sampleRate);
        this.integerBits = switch (codec) {
            case PCM_U8, PCM_S8 -> 8;
            case PCM_S16LE, PCM_S16BE -> 16;
            case PCM_S24LE, PCM_S24BE -> 24;
            case PCM_S32LE, PCM_S32BE -> 32;
            default -> 0;
        };
    }

    /**
     * Returns the size of one coded sample of a PCM codec.
     *
     * @param codec the PCM codec
     * @return the size in bytes
     * @throws IllegalArgumentException if {@code codec} is not a PCM codec
     */
    static int bytesPerSample(Codec codec) {
        return codec.pcmBitsPerSample()
                .orElseThrow(() -> new IllegalArgumentException(codec + " is not a PCM codec")) / 8;
    }

    @Override
    public int sampleRate() {
        return sampleRate;
    }

    @Override
    public ChannelLayout layout() {
        return layout;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Integer formats of up to 32 bits have integer output; 64-bit integers and floats
     * do not.
     */
    @Override
    public boolean supportsIntegerOutput() {
        return integerBits != 0;
    }

    @Override
    public int bitsPerSample() {
        return integerBits;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Every PCM format has double output.
     */
    @Override
    public boolean supportsDoubleOutput() {
        return true;
    }

    @Override
    public void decode(Packet packet) throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        Objects.requireNonNull(packet, "packet");
        output.requireDrained();
        coded = packet.data();
        output.open();
    }

    @Override
    public AudioBuffer poll() throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        if (!output.take()) {
            return null;
        }
        var planes = buffer.planes();
        int frames;
        if (concealing > 0) {
            frames = Math.min(concealing, buffer.capacity());
            concealer.synthesize(planes, 0, frames);
            concealing -= frames;
        } else {
            var data = takeCoded();
            if (data == null) {
                return null;
            }
            frames = data.length / frameSize;
            if (buffer.capacity() < frames) {
                buffer = new AudioBuffer(layout, sampleRate, frames);
                planes = buffer.planes();
            }
            for (var c = 0; c < planes.length; c++) {
                convert(data, c * bytesPerSample, frameSize, planes[c], frames);
            }
            concealer.recover(planes, frames);
            concealer.record(planes, frames);
        }
        buffer.setFrames(frames);
        output.open();
        return buffer;
    }

    /**
     * {@return the data of the packet whose block is due, which is then no longer due, or {@code null} when no block
     * is}
     */
    private byte[] takeCoded() {
        var data = coded;
        coded = null;
        return data == null || data.length < frameSize ? null : data;
    }

    /**
     * Starts a poll of an exact form.
     *
     * @return the data of the packet to decode, or {@code null} when no block is due
     * @throws IllegalStateException if concealed blocks are due
     */
    private byte[] takeExact() {
        if (concealing > 0) {
            throw new IllegalStateException("concealed blocks are due, which only poll() returns");
        }
        return output.take() ? takeCoded() : null;
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code true}
     */
    @Override
    public boolean supportsConcealment() {
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code samples}, the span being produced exactly
     * @throws IllegalArgumentException {@inheritDoc}
     * @throws InterruptedException {@inheritDoc}
     */
    @Override
    public int conceal(int samples) throws InterruptedException {
        ParallelBands.checkStop();
        Checks.positive("samples", samples);
        output.requireDrained();
        var block = Math.max(1, sampleRate / 50);
        if (buffer.capacity() < block) {
            buffer = new AudioBuffer(layout, sampleRate, block);
        }
        concealing = samples;
        output.open();
        return samples;
    }

    /**
     * @throws UnsupportedOperationException if the format has no integer output
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public IntegerAudioBuffer pollIntegers() throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        if (integerBits == 0) {
            throw new UnsupportedOperationException(codec + " has no integer output");
        }
        var data = takeExact();
        if (data == null) {
            return null;
        }
        var frames = data.length / frameSize;
        if (integers == null || integers.capacity() < frames) {
            integers = new IntegerAudioBuffer(layout, sampleRate, integerBits, frames);
        }
        var planes = integers.planes();
        for (var c = 0; c < planes.length; c++) {
            var target = planes[c];
            var position = c * bytesPerSample;
            for (var i = 0; i < frames; i++, position += frameSize) {
                target[i] = integerAt(data, position);
            }
        }
        integers.setFrames(frames);
        output.open();
        return integers;
    }

    @Override
    public DoubleAudioBuffer pollDoubles() throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        var data = takeExact();
        if (data == null) {
            return null;
        }
        var frames = data.length / frameSize;
        if (doubles == null || doubles.capacity() < frames) {
            doubles = new DoubleAudioBuffer(layout, sampleRate, frames);
        }
        var planes = doubles.planes();
        for (var c = 0; c < planes.length; c++) {
            convertDoubles(data, c * bytesPerSample, frameSize, planes[c], frames);
        }
        doubles.setFrames(frames);
        output.open();
        return doubles;
    }

    /**
     * {@inheritDoc}
     *
     * <p>No block is ever held back, so this makes none due.
     *
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void finish() throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        output.requireDrained();
        output.open();
    }

    /**
     * Returns the integer sample of an integer format.
     *
     * @param data the packet
     * @param position the index of the sample's first byte
     * @return the signed sample, unsigned 8-bit samples offset by 128
     */
    private int integerAt(byte[] data, int position) {
        return switch (codec) {
            case PCM_U8 -> (data[position] & 0xFF) - 128;
            case PCM_S8 -> data[position];
            case PCM_S16LE -> (short) ByteArrays.u16le(data, position);
            case PCM_S16BE -> (short) ByteArrays.u16be(data, position);
            case PCM_S24LE -> (data[position] & 0xFF) | (data[position + 1] & 0xFF) << 8 | data[position + 2] << 16;
            case PCM_S24BE -> data[position] << 16 | (data[position + 1] & 0xFF) << 8 | (data[position + 2] & 0xFF);
            case PCM_S32LE -> ByteArrays.i32le(data, position);
            case PCM_S32BE -> ByteArrays.i32be(data, position);
            default -> throw new IllegalStateException(codec + " has no integer output");
        };
    }

    /**
     * Converts the samples of one channel to doubles.
     *
     * @param data the interleaved packet
     * @param offset the index of the channel's first sample
     * @param stride the distance between consecutive samples of the channel, one frame
     * @param target the channel's plane
     * @param frames the number of samples
     */
    private void convertDoubles(byte[] data, int offset, int stride, double[] target, int frames) {
        var position = offset;
        switch (codec) {
            case PCM_S64LE -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    target[i] = ByteArrays.i64le(data, position) * 0x1p-63;
                }
            }
            case PCM_S64BE -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    target[i] = ByteArrays.i64be(data, position) * 0x1p-63;
                }
            }
            case PCM_F32LE -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    target[i] = sanitize(Float.intBitsToFloat(ByteArrays.i32le(data, position)));
                }
            }
            case PCM_F32BE -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    target[i] = sanitize(Float.intBitsToFloat(ByteArrays.i32be(data, position)));
                }
            }
            case PCM_F64LE -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    target[i] = sanitize(Double.longBitsToDouble(ByteArrays.i64le(data, position)));
                }
            }
            case PCM_F64BE -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    target[i] = sanitize(Double.longBitsToDouble(ByteArrays.i64be(data, position)));
                }
            }
            default -> {
                var scale = Math.scalb(1.0, 1 - integerBits);
                for (var i = 0; i < frames; i++, position += stride) {
                    target[i] = integerAt(data, position) * scale;
                }
            }
        }
    }

    /**
     * Converts the samples of one channel.
     *
     * @param data the interleaved packet
     * @param offset the index of the channel's first sample
     * @param stride the distance between consecutive samples of the channel, one frame
     * @param target the channel's plane
     * @param frames the number of samples
     */
    private void convert(byte[] data, int offset, int stride, float[] target, int frames) {
        var position = offset;
        switch (codec) {
            case PCM_U8 -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    target[i] = ((data[position] & 0xFF) - 128) * SCALE_8;
                }
            }
            case PCM_S8 -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    target[i] = data[position] * SCALE_8;
                }
            }
            case PCM_S16LE -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    target[i] = (short) ByteArrays.u16le(data, position) * SCALE_16;
                }
            }
            case PCM_S16BE -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    target[i] = (short) ByteArrays.u16be(data, position) * SCALE_16;
                }
            }
            case PCM_S24LE -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    var value = (data[position] & 0xFF) | (data[position + 1] & 0xFF) << 8 | data[position + 2] << 16;
                    target[i] = value * SCALE_24;
                }
            }
            case PCM_S24BE -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    var value = data[position] << 16 | (data[position + 1] & 0xFF) << 8 | (data[position + 2] & 0xFF);
                    target[i] = value * SCALE_24;
                }
            }
            case PCM_S32LE -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    target[i] = ByteArrays.i32le(data, position) * SCALE_32;
                }
            }
            case PCM_S32BE -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    target[i] = ByteArrays.i32be(data, position) * SCALE_32;
                }
            }
            case PCM_S64LE -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    target[i] = ByteArrays.i64le(data, position) * SCALE_64;
                }
            }
            case PCM_S64BE -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    target[i] = ByteArrays.i64be(data, position) * SCALE_64;
                }
            }
            case PCM_F32LE -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    target[i] = sanitize(Float.intBitsToFloat(ByteArrays.i32le(data, position)));
                }
            }
            case PCM_F32BE -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    target[i] = sanitize(Float.intBitsToFloat(ByteArrays.i32be(data, position)));
                }
            }
            case PCM_F64LE -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    target[i] = sanitize((float) Double.longBitsToDouble(ByteArrays.i64le(data, position)));
                }
            }
            case PCM_F64BE -> {
                for (var i = 0; i < frames; i++, position += stride) {
                    target[i] = sanitize((float) Double.longBitsToDouble(ByteArrays.i64be(data, position)));
                }
            }
            default -> throw new IllegalStateException(codec + " is not a PCM codec");
        }
    }

    /**
     * Replaces non-finite float samples.
     *
     * @param value the decoded sample
     * @return {@code value} when finite, {@code 0} for NaN, and {@code +-1} for infinities
     */
    private static float sanitize(float value) {
        if (Float.isFinite(value)) {
            return value;
        }
        return Float.isNaN(value) ? 0 : Math.copySign(1.0f, value);
    }

    /**
     * Replaces non-finite double samples.
     *
     * @param value the decoded sample
     * @return {@code value} when finite, {@code 0} for NaN, and {@code +-1} for infinities
     */
    private static double sanitize(double value) {
        if (Double.isFinite(value)) {
            return value;
        }
        return Double.isNaN(value) ? 0 : Math.copySign(1.0, value);
    }
}
