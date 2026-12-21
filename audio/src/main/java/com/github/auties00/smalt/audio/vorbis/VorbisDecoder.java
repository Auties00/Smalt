package com.github.auties00.smalt.audio.vorbis;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioDecoder;
import com.github.auties00.smalt.audio.AudioDecoderOptions;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.check.Checks;
import com.github.auties00.smalt.internal.codec.DecoderRestarts;
import com.github.auties00.smalt.internal.codec.PendingOutput;
import com.github.auties00.smalt.internal.header.VorbisChannelOrder;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;

import java.util.Arrays;
import java.util.Objects;

/**
 * Decodes a Vorbis I audio stream into planar float samples.
 *
 * <p>The decoder is configured from the three Vorbis header packets (identification, comment and
 * setup) that {@link AudioTrack#codecConfig()} carries Xiph-laced, exactly as Matroska stores
 * them in {@code CodecPrivate}; Ogg demuxers lace the first three packets of the logical stream
 * the same way. Every audio packet is then passed to {@link #decode(Packet)} in stream
 * order and yields at most one {@link AudioBuffer}, holding
 * {@code previousBlocksize / 4 + currentBlocksize / 4} samples per channel: the span from the
 * center of the previous block to the center of the current one. The first packet only primes
 * the overlap and yields no audio. Empty packets and packets whose type bit marks a header are
 * ignored, as the specification requires.
 *
 * <p>Output channels are in WAVE order. For one to eight channels the Vorbis I channel order
 * (section 4.3.9) is mapped to {@link ChannelLayout#defaultFor(int)}: for example 5.1 is coded
 * as FL, FC, FR, BL, BR, LFE and returned as FL, FR, FC, LFE, BL, BR. Streams with more than eight
 * channels have no defined order; their channels are returned in stream order as
 * {@link com.github.auties00.smalt.audio.Speaker#UNKNOWN} speakers.
 *
 * <p>Trimming is the caller's job: the decoder returns every sample the packets code. The
 * container signals how much to discard, through the granule position of the last Ogg page (or
 * the Matroska block duration) for the end, and through a negative starting granule (or
 * {@link AudioTrack#skipSamples()}) for the beginning; the caller drops those samples from the
 * decoded output.
 *
 * <p>A packet rejected with {@link MediaException.Malformed} leaves the decoder usable: the next
 * packet laps with the last one decoded successfully. The output does not depend on whether the
 * Vector API is enabled, nor on the vector width.
 *
 * <p>Instances are not thread-safe.
 *
 * @implNote This implementation follows libvorbis where the specification leaves behavior open.
 * Floor 1, residue decoding and the window arithmetic follow the specification's algorithms exactly;
 * the inverse MDCT is a quarter-size complex FFT in one fixed operation order, vectorized when the
 * Vector API is enabled.
 */
public final class VorbisDecoder implements AudioDecoder {
    static {
        // a restart reproduces the state after the packets a seek decodes before its point
        DecoderRestarts.register(VorbisDecoder.class, decoder -> true);
    }

    /**
     * The stream configuration.
     */
    private final VorbisSetup setup;

    /**
     * The packet decoder holding the lapping state.
     */
    private final PacketDecoder decoder;

    /**
     * The output channel layout.
     */
    private final ChannelLayout layout;

    /**
     * The output block, reused for every packet.
     */
    private final AudioBuffer buffer;

    /**
     * The output plane of each stream channel.
     */
    private final float[][] streamPlanes;

    private final PendingOutput output = new PendingOutput();

    /**
     * The payload of the packet not decoded yet, or {@code null}.
     */
    private byte[] coded;

    /**
     * The number of concealed blocks still due.
     */
    private int concealing;

    /**
     * Constructs a decoder for a Vorbis track with the default {@link MediaLimits}.
     *
     * @param track the track, whose codec configuration holds the three Xiph-laced header packets
     * @throws IllegalArgumentException if the track's codec is not {@link Codec#VORBIS}
     * @throws MediaException.Malformed if the configuration is missing or a header is invalid
     * @throws MediaException.Unsupported if a header uses a reserved type value
     * @throws MediaException.LimitExceeded if the stream exceeds the default limits
     * @throws MediaException if the content cannot be handled for another reason
     */
    public VorbisDecoder(AudioTrack track) throws MediaException {
        this(track, AudioDecoderOptions.defaults());
    }

    /**
     * Constructs a decoder for a Vorbis track under the limits of codec-independent options.
     *
     * <p>Only {@link AudioDecoderOptions#limits()} applies: the decoder always outputs the
     * stream's own sampling rate, whatever {@link AudioDecoderOptions#preferredSampleRate()}
     * asks for. The channel count is checked against {@link MediaLimits#maxChannels()}, and the
     * combined size of every table and buffer the setup header makes the decoder allocate against
     * {@link MediaLimits#maxBytes()}, before allocating.
     *
     * @param track the track, whose codec configuration holds the three Xiph-laced header packets
     * @param options the codec-independent options, of which only the limits apply
     * @throws IllegalArgumentException if the track's codec is not {@link Codec#VORBIS}
     * @throws MediaException.Malformed if the configuration is missing or a header is invalid
     * @throws MediaException.Unsupported if a header uses a reserved type value
     * @throws MediaException.LimitExceeded if the stream exceeds the options' limits
     * @throws MediaException if the content cannot be handled for another reason
     */
    public VorbisDecoder(AudioTrack track, AudioDecoderOptions options) throws MediaException {
        this(track, options.limits(), VorbisKernel.INSTANCE);
    }

    /**
     * Constructs a decoder for a Vorbis track that runs a specific DSP kernel.
     *
     * @param track the track, whose codec configuration holds the three Xiph-laced header
     * packets
     * @param limits the resource limits
     * @param kernel the DSP kernel
     * @throws IllegalArgumentException if the track's codec is not {@link Codec#VORBIS}
     * @throws MediaException.Malformed if the configuration is missing or a header is invalid
     * @throws MediaException.Unsupported.Feature if a header uses a reserved type value
     * @throws MediaException.LimitExceeded if the stream exceeds {@code limits}
     */
    VorbisDecoder(AudioTrack track, MediaLimits limits, VorbisKernel kernel) throws MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        Objects.requireNonNull(track, "track");
        Objects.requireNonNull(kernel, "kernel");
        Objects.requireNonNull(limits, "limits");
        if (track.codec() != Codec.VORBIS) {
            throw new IllegalArgumentException(track.codec() + " is not Vorbis");
        }
        var config = track.codecConfig()
                .orElseThrow(() -> new MediaException.Malformed("Vorbis track without header packets"));
        var budget = new AllocationBudget(limits);
        this.setup = VorbisSetup.parse(config, budget);
        this.decoder = new PacketDecoder(setup, kernel, budget);
        var channels = setup.channels;
        this.layout = ChannelLayout.defaultFor(channels);
        this.buffer = new AudioBuffer(layout, setup.sampleRate, decoder.maxSamples());
        var order = VorbisChannelOrder.toWave(channels);
        this.streamPlanes = new float[channels][];
        for (var i = 0; i < channels; i++) {
            streamPlanes[i] = buffer.plane(order != null ? order[i] : i);
        }
    }

    /**
     * {@inheritDoc}
     *
     * @return the rate declared by the identification header, in hertz
     */
    @Override
    public int sampleRate() {
        return setup.sampleRate;
    }

    /**
     * {@inheritDoc}
     *
     * @return the WAVE-ordered layout for the stream's channel count
     */
    @Override
    public ChannelLayout layout() {
        return layout;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The coded order is the Vorbis I channel order for three to eight channels (5.1 is coded as front left,
     * center, front right, back left, back right, LFE) and the WAVE order for any other count.
     */
    @Override
    public int[] codedChannelOrder() {
        var channels = layout.channels();
        var order = VorbisChannelOrder.toWave(channels);
        var coded = new int[channels];
        for (var channel = 0; channel < channels; channel++) {
            coded[order != null ? order[channel] : channel] = channel;
        }
        return coded;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The first packet after construction or {@link #finish()} yields nothing; every
     * later audio packet yields one block.
     *
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void decode(Packet packet) throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        Objects.requireNonNull(packet, "packet");
        output.requireDrained();
        coded = packet.data();
        output.open();
    }

    /**
     * @throws MediaException.Malformed if the packet is corrupt; the decoder stays usable
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public AudioBuffer poll() throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        if (!output.take()) {
            return null;
        }
        int samples;
        if (concealing > 0) {
            concealing--;
            samples = concealBlock();
        } else if (coded != null) {
            var data = coded;
            coded = null;
            samples = decoder.decode(data, streamPlanes);
        } else {
            return null;
        }
        if (samples <= 0) {
            return null;
        }
        buffer.setFrames(samples);
        output.open();
        return buffer;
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
     * <p>The concealment unit is half the block size of the last decoded packet, the samples one more packet of
     * that size returns, or half the short block size before the first packet. Each unit is a block of that size
     * whose spectrum repeats the last decoded one with random signs, at full amplitude for the first block lost in
     * a row, halved for each further one, and silent from the fifth on; its overlap with the blocks around it
     * smooths the joins. Before the first packet the span is silence and the next packet still only primes the
     * decoder.
     *
     * @throws IllegalArgumentException if {@code samples} is not positive
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public int conceal(int samples) throws InterruptedException {
        ParallelBands.checkStop();
        Checks.positive("samples", samples);
        output.requireDrained();
        var unit = decoder.concealmentUnit();
        var units = Math.min(Math.max(1, (samples + unit / 2) / unit), Integer.MAX_VALUE / unit);
        concealing = units;
        output.open();
        return units * unit;
    }

    /**
     * Synthesizes one concealment unit into the output planes.
     *
     * @return the number of samples per channel
     */
    private int concealBlock() {
        var produced = decoder.conceal(streamPlanes);
        if (produced != PacketDecoder.IGNORED) {
            return produced;
        }
        var unit = decoder.concealmentUnit();
        for (var plane : buffer.planes()) {
            Arrays.fill(plane, 0, unit, 0);
        }
        return unit;
    }

    /**
     * Ends the stream and resets the lapping state.
     *
     * <p>Vorbis buffers no complete samples: the right half of the last block lies past the end
     * of the stream, so this makes no block due. A packet may follow: it starts a new stream
     * position (after a seek, for example) and only primes the decoder.
     *
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void finish() throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        output.requireDrained();
        decoder.reset();
        output.open();
    }
}
