package com.github.auties00.smalt.audio.aac;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioDecoder;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.aac.internal.AudioSpecificConfig;
import com.github.auties00.smalt.audio.aac.internal.Downmixer;
import com.github.auties00.smalt.audio.aac.internal.DynamicRangeControl;
import com.github.auties00.smalt.audio.aac.internal.FrameDecoder;
import com.github.auties00.smalt.audio.aac.internal.OutputStage;
import com.github.auties00.smalt.audio.aac.internal.SamplingTables;
import com.github.auties00.smalt.audio.aac.internal.usac.UsacConfig;
import com.github.auties00.smalt.audio.aac.internal.usac.UsacDecoder;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.check.Checks;
import com.github.auties00.smalt.internal.codec.DecoderRestarts;
import com.github.auties00.smalt.internal.codec.PendingOutput;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;

import java.util.Objects;

/**
 * Decodes MPEG-4 and MPEG-2 AAC Low Complexity audio and USAC (MPEG-D Unified Speech and Audio Coding, the core of
 * xHE-AAC), with the HE-AAC extensions: spectral band replication (HE-AAC) and parametric stereo (HE-AAC v2).
 *
 * <p>The track's {@link AudioTrack#codecConfig()} must hold the {@code AudioSpecificConfig};
 * each {@link Packet} holds one {@code raw_data_block} (for ADTS streams, the frame without its
 * header), or several back to back for a CRC-less multi-block ADTS frame. Every raw data block
 * decodes to one block of 1024 samples per channel, or 960 for streams whose configuration sets
 * the frame length flag, twice that when spectral band replication doubles the rate. The first block is output too: it
 * holds the priming of the transform and the filterbanks, which the container removes through the track's
 * {@link AudioTrack#skipSamples()} rather than the decoder.
 *
 * <p>Output channels follow the WAVE order of {@link ChannelLayout} (the 5.1 configuration, coded
 * center, left, right, surrounds, LFE, is output front left, front right, center, LFE, back
 * left, back right). A program configuration element, in the {@code AudioSpecificConfig} or in
 * band, positions its channels by element position and by the height extension of its comment
 * field; channels it cannot position are output last with an unknown speaker. Samples are floats
 * scaled so that a full-scale 16-bit decoder output spans {@code [-1, 1]}.
 *
 * <p>Supported: every window sequence and shape, section and scalefactor coding, pulses, TNS,
 * all eleven spectrum codebooks with escapes, M/S and intensity stereo, perceptual noise
 * substitution (with a fixed-seed generator, so decoding is deterministic), coupling channel
 * elements (dependently switched before or after TNS, and independently switched), 1024- and
 * 960-sample frames, sampling frequencies from 7350 Hz to 96 kHz as well as explicit
 * frequencies, channel configurations 1 to 7 and 11 to 14, and program configurations in the
 * {@code AudioSpecificConfig} or in band. A block whose elements do not match the configured
 * layout is decoded with a layout inferred from its elements, which the returned
 * {@link AudioBuffer} reports.
 *
 * <p>USAC (object type 42, ISO/IEC 23003-3) decodes with its frequency domain coder (arithmetic coded spectra,
 * noise filling, complex prediction stereo, the time-warped transform, 768- and 1024-sample frames) and its linear
 * prediction domain coder (ACELP and TCX with forward aliasing cancellation, after the plain or the time-warped
 * transform), enhanced spectral band replication
 * (the QMF based harmonic transposer, predictive vector coding and inter-TES, at the 2:1, 8:3 and 4:1 ratios),
 * MPEG Surround 2-1-2 with residual coding, {@code AudioPreRoll} (also one that switches to another configuration,
 * as the representations of an adaptive stream switched at a segment boundary do: the sampling rate, layout and
 * frame length then follow the new configuration) and the MPEG-D DRC decoder of ISO/IEC 23003-4,
 * whose loudness normalization and DRC set selection follow {@link AacDecoderOptions#targetLevel()} and
 * {@link AacDecoderOptions#drcEffect()}. A USAC access unit whose data is corrupt is
 * concealed from the first element that fails to decode, as a lost one is ({@link #conceal}), and so are the access
 * units after a lost or corrupt one until one is independent ({@code usacIndependencyFlag}), since they depend on
 * the state the lost data carried; an empty access unit counts as lost.
 *
 * <p>Spectral band replication is decoded in the high quality (complex) mode, from 1024- and
 * 960-sample frames, on every channel element that carries it; parametric stereo is decoded in
 * full (ISO/IEC 14496-3 subclause 8.6.4: 10, 20 and 34 stereo bands with their hybrid analysis,
 * the IPD and OPD phase parameters, mixing procedures A and B) and turns a mono core into two
 * channels. The output rate and
 * layout are fixed when the decoder is created, from the configuration and the track:
 * <ul>
 *   <li>Explicit signaling (object types 5 and 29, or the backward-compatible sync extension)
 *   decides. An extension rate above the core rate (normally twice it) gives dual-rate output at
 *   twice the core rate; an extension rate equal to the core rate gives the downsampled mode,
 *   which decodes the extension at the core rate. An explicit absence decodes the core only.</li>
 *   <li>Without signaling (implicit signaling, the usual case for ADTS), a track that declares
 *   twice the core rate is decoded at dual rate. A track that declares no rate (0) is decided on
 *   the first packet, as players do: extension data in the first raw data block gives dual-rate
 *   output, otherwise the core is decoded; {@link #sampleRate()} and {@link #layout()} report the
 *   core format until then. A track that declares the core rate is decided on the first packet
 *   too, but keeps the core rate: extension data in the first block is decoded in the
 *   downsampled mode.</li>
 *   <li>Dual-rate output is used only when twice the core rate is at most 96 kHz; a higher core
 *   rate decodes the extension in the downsampled mode.</li>
 *   <li>A mono core with spectral band replication is decoded to two channels, which stay equal
 *   until parametric stereo data arrives, unless the configuration signals that no parametric
 *   stereo is present, or the core rate is kept for a track that declares it without
 *   signaling.</li>
 * </ul>
 * {@link AacDecoderOptions.Builder#spectralBandReplication(boolean)} turns the extensions off. Once
 * spectral band replication is on, every packet runs through the QMF filterbanks, with or
 * without extension data, so the output delay never changes within a stream; corrupt extension
 * data is ignored until the next valid payload. Dynamic range control applies as
 * {@link AacDecoderOptions#compression()}, {@link AacDecoderOptions#cutScale()},
 * {@link AacDecoderOptions#boostScale()} and {@link AacDecoderOptions#targetLevel()} set it; by
 * default the full dynamic range is reproduced at the stream's own level. The MPEG-D DRC of the {@code uniDrc()}
 * payloads an AAC stream carries in its fill elements (ISO/IEC 14496-3 as amended for ISO/IEC 23003-4) applies as
 * {@link AacDecoderOptions#drcEffect()} and {@link AacDecoderOptions#targetLevel()} request it, normalizing the
 * loudness in place of the program reference level, and {@link AacDecoderOptions#downmix()} mixes the output down
 * to stereo or mono with the downmix metadata of the stream ({@link AacDownmix}). Every channel
 * configuration decodes, the 22.2 configuration 13 into the 24 speakers of
 * {@link #layout()}. Other object types raise {@link MediaException.Unsupported}
 * naming them ({@code "mpeg-4 audio object type 1"}).
 *
 * <p>Instances are not thread-safe.
 */
public final class AacDecoder implements AudioDecoder {
    static {
        DecoderRestarts.register(AacDecoder.class, decoder -> ((AacDecoder) decoder).reproducible(),
                decoder -> ((AacDecoder) decoder).converges());
    }

    /**
     * The frame decoder, or {@code null} for USAC.
     */
    private final FrameDecoder decoder;

    /**
     * The stage every decoded block passes through: the MPEG-D DRC of the {@code uniDrc()} payloads of an AAC
     * stream and the downmix.
     */
    private final OutputStage stage;

    /**
     * The USAC decoder, or {@code null} for the other object types; replaced when an {@code AudioPreRoll()} brings
     * another configuration.
     */
    private UsacDecoder usac;

    private final PendingOutput output = new PendingOutput();

    /**
     * The decoder that replaces {@link #usac} once the samples that one still delays are polled, or {@code null}.
     */
    private UsacDecoder replacement;

    /**
     * The USAC access unit not decoded yet, or {@code null}.
     */
    private byte[] accessUnit;

    /**
     * The number of lost blocks still to conceal.
     */
    private int concealing;

    /**
     * Whether the stream ended and the samples still delayed are due.
     */
    private boolean finishing;

    /**
     * The parsed stream configuration, or {@code null} for USAC.
     */
    private final AudioSpecificConfig config;

    /**
     * Constructs a decoder for a track under {@link AacDecoderOptions#defaults()}.
     *
     * <p>When the track carries no configuration, a plain Low Complexity stream is assumed at the
     * track's declared sampling rate and layout.
     *
     * @param track the AAC track
     * @throws IllegalArgumentException if the track is not an AAC track
     * @throws MediaException.Malformed if the {@code AudioSpecificConfig} is invalid, or absent while
     * the track declares no sampling rate
     * @throws MediaException.Unsupported if the configuration uses an unsupported object type or
     * channel configuration
     * @throws MediaException.LimitExceeded if the configuration declares more channels than the
     * default limits allow
     * @throws MediaException if the content cannot be handled for another reason
     */
    public AacDecoder(AudioTrack track) throws MediaException {
        this(track, AacDecoderOptions.defaults());
    }

    /**
     * Constructs a decoder for a track under explicit options.
     *
     * <p>When the track carries no configuration, a plain Low Complexity stream is assumed at the
     * track's declared sampling rate and layout.
     *
     * @param track the AAC track
     * @param options the resource limits and the extensions to decode
     * @throws IllegalArgumentException if the track is not an AAC track
     * @throws MediaException.Malformed if the {@code AudioSpecificConfig} is invalid, or absent while
     * the track declares no sampling rate
     * @throws MediaException.Unsupported if the configuration uses an unsupported feature
     * @throws MediaException.LimitExceeded if the configuration declares more channels than the
     * options' limits allow
     * @throws MediaException if the content cannot be handled for another reason
     */
    public AacDecoder(AudioTrack track, AacDecoderOptions options) throws MediaException {
        Objects.requireNonNull(track, "track");
        Objects.requireNonNull(options, "options");
        if (track.codec() != Codec.AAC) {
            throw new IllegalArgumentException(track.codec() + " is not AAC");
        }
        var limits = options.limits();
        var target = options.targetLevel();
        var request = new UsacDecoder.DrcRequest(target.isPresent() ? -target.getAsInt() / 4.0f : Float.NaN,
                effectRequest(options.drcEffect()), options.boostScale(), options.cutScale());
        this.stage = new OutputStage(options.downmix() == AacDownmix.NONE ? null : new Downmixer(options.downmix()),
                request);
        if (track.codecConfig().isPresent() && AudioSpecificConfig.objectTypeOf(track.codecConfig().get())
                == AudioSpecificConfig.AOT_USAC) {
            this.config = null;
            this.decoder = null;
            this.usac = new UsacDecoder(UsacConfig.parseAudioSpecificConfig(track.codecConfig().get()), limits,
                    request);
            return;
        }
        this.usac = null;
        this.config = track.codecConfig().isPresent()
                ? AudioSpecificConfig.parse(track.codecConfig().get())
                : implicitConfig(track);
        var fallback = track.layout().orElse(ChannelLayout.STEREO);
        var mode = sbrMode(config, track.sampleRate(), options.spectralBandReplication());
        var stereo = mode != FrameDecoder.SbrMode.OFF && mode != FrameDecoder.SbrMode.DETECT_DOWNSAMPLED
                && !(config.psSignaled() && !config.ps());
        var compression = options.compression();
        var dynamicRange = new DynamicRangeControl(compression != AacCompression.NONE,
                compression == AacCompression.HEAVY, options.cutScale(), options.boostScale(),
                options.targetLevel().orElse(-1), config.frameLength());
        this.decoder = new FrameDecoder(config, limits, fallback, mode, stereo, dynamicRange);
        decoder.setOutputStage(stage);
    }

    /**
     * Packs the effect request of the MPEG-D DRC decoder: the requested effect type, followed by the fall-backs of
     * ISO/IEC 23003-4 Annex E.2.2 for the first six types, one per 4 bits from the least significant.
     *
     * @param effect the requested effect
     * @return the packed effect types
     */
    static long effectRequest(AacDrcEffect effect) {
        int[] types = switch (effect) {
            case NONE -> new int[]{0};
            case NIGHT -> new int[]{1, 6, 2, 3, 4, 5};
            case NOISY -> new int[]{2, 6, 1, 3, 4, 5};
            case LIMITED -> new int[]{3, 6, 1, 2, 4, 5};
            case LOW_LEVEL -> new int[]{4, 6, 2, 1, 3, 5};
            case DIALOG -> new int[]{5, 6, 1, 2, 3, 4};
            case GENERAL_COMPRESSION -> new int[]{6, 1, 2, 3, 4, 5};
            case EXPANDED -> new int[]{7};
            case ARTISTIC -> new int[]{8};
        };
        var packed = 0L;
        for (var i = 0; i < types.length; i++) {
            packed |= (long) types[i] << (4 * i);
        }
        return packed;
    }

    /**
     * Chooses how the frame decoder treats spectral band replication.
     *
     * @param config the stream configuration
     * @param declaredRate the sampling rate the track declares, or 0
     * @param enabled whether the options enable the extensions
     * @return the mode
     */
    private static FrameDecoder.SbrMode sbrMode(AudioSpecificConfig config, int declaredRate, boolean enabled) {
        var core = config.sampleRate();
        var dual = 2L * core <= 96000;
        if (!enabled || (config.sbrSignaled() && !config.sbr())) {
            return FrameDecoder.SbrMode.OFF;
        }
        if (config.sbr()) {
            return config.extensionSampleRate() > core && dual ? FrameDecoder.SbrMode.DUAL_RATE
                    : FrameDecoder.SbrMode.DOWNSAMPLED;
        }
        if (declaredRate == 2L * core && dual) {
            return FrameDecoder.SbrMode.DUAL_RATE;
        }
        if (declaredRate == 0) {
            return dual ? FrameDecoder.SbrMode.DETECT_DUAL_RATE : FrameDecoder.SbrMode.DETECT_DOWNSAMPLED;
        }
        return FrameDecoder.SbrMode.DETECT_DOWNSAMPLED;
    }

    /**
     * Builds the configuration of a track that carries none.
     *
     * @param track the track without a codec configuration
     * @return a Low Complexity configuration at the declared rate and layout
     * @throws MediaException.Malformed if the track declares no sampling rate
     */
    private static AudioSpecificConfig implicitConfig(AudioTrack track) throws MediaException.Malformed {
        if (track.sampleRate() <= 0) {
            throw new MediaException.Malformed("AAC track carries neither an AudioSpecificConfig nor a sampling rate");
        }
        var channels = track.layout().map(ChannelLayout::channels).orElse(2);
        var configuration = switch (channels) {
            case 1, 2, 3, 4, 5, 6 -> channels;
            case 8 -> 7;
            default -> 0;
        };
        var rate = track.sampleRate();
        return new AudioSpecificConfig(AudioSpecificConfig.AOT_LC, rate,
                SamplingTables.tableIndexFor(rate),
                configuration, null, 1024, false, false, 0, false, false);
    }

    /**
     * Returns whether a decoder created afresh reaches this decoder's state by decoding the packets just before the
     * next one: never for USAC, nor once spectral band replication is on, noise substitution has drawn from its
     * generator or the MPEG-D DRC decoder runs, whose states run from where they started.
     *
     * @return {@code true} when a restart reproduces the state
     */
    private boolean reproducible() {
        return usac == null && decoder.reproducible() && !stage.drcActive();
    }

    /**
     * Returns whether a decoder created afresh and fed the packets of a pre-roll before a target outputs what this
     * decoder outputs from the target on, but for the noise of noise substitution: not for USAC, nor once spectral
     * band replication is on, a block carried a program configuration or the MPEG-D DRC decoder runs.
     *
     * @return {@code true} when a restart converges
     */
    private boolean converges() {
        return usac == null && decoder.converges() && !stage.drcActive();
    }

    /**
     * {@inheritDoc}
     *
     * <p>With spectral band replication at dual rate this is twice the core rate. When the
     * decision is left to the first packet, this is the core rate until then.
     */
    @Override
    public int sampleRate() {
        return usac != null ? usac.sampleRate() : decoder.sampleRate();
    }

    /**
     * {@inheritDoc}
     *
     * <p>When the configuration leaves the layout to the bitstream, this is the track's declared
     * layout (stereo when it declares none) until the first packet is decoded. A mono core with
     * spectral band replication reports stereo (see the class description).
     */
    @Override
    public ChannelLayout layout() {
        return stage.layout(usac != null ? usac.layout() : decoder.layout());
    }

    /**
     * {@inheritDoc}
     *
     * <p>A mono core output as stereo, a USAC MPEG Surround upmix and a downmix report the identity order.
     */
    @Override
    public int[] codedChannelOrder() {
        var decoded = usac != null ? usac.layout() : decoder.layout();
        var output = stage.layout(decoded);
        if (output != decoded) {
            return output.channels() == 1 ? new int[]{0} : new int[]{0, 1};
        }
        return usac != null ? usac.codedChannelOrder() : decoder.codedChannelOrder();
    }

    /**
     * {@return the number of samples per channel each raw data block decodes to: 1024, or 960 when
     * the configuration sets the frame length flag, doubled when spectral band replication doubles the rate}
     */
    public int frameLength() {
        return usac != null ? usac.frameLength() : decoder.frameLength();
    }

    /**
     * Returns whether the track's configuration signals spectral band replication (HE-AAC).
     *
     * <p>Both explicit and backward-compatible signaling count. A stream may carry the extension
     * without signaling it; {@link #decodesSpectralBandReplication()} tells whether the output
     * includes it.
     *
     * @return {@code true} when the configuration signals spectral band replication
     */
    public boolean spectralBandReplicationSignaled() {
        return config != null && config.sbr();
    }

    /**
     * {@return whether the track's configuration signals parametric stereo (HE-AAC v2)}
     */
    public boolean parametricStereoSignaled() {
        return config != null && config.ps();
    }

    /**
     * Returns whether this decoder decodes spectral band replication, so the output includes the
     * replicated high band.
     *
     * <p>When the configuration leaves the decision to the first packet, this is {@code false}
     * until that packet is decoded.
     *
     * @return {@code true} when the output includes the replicated high band
     */
    public boolean decodesSpectralBandReplication() {
        return usac != null ? usac.sbrActive() : decoder.sbrActive();
    }

    /**
     * {@inheritDoc}
     *
     * <p>A packet holding several {@code raw_data_block}s back to back, as a CRC-less ADTS frame
     * with more than one block does, yields one block of samples per raw data block. Packets may follow
     * {@link #finish()}.
     *
     * @throws IllegalStateException if the output of the previous call is not drained
     * @throws MediaException.Malformed if the packet is empty
     * @throws MediaException.Unsupported if the packet switches to a USAC configuration that uses a tool this decoder
     * lacks
     * @throws MediaException.LimitExceeded if the packet switches to a USAC configuration of more channels than the
     * limits allow
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void decode(Packet packet) throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        Objects.requireNonNull(packet, "packet");
        output.requireDrained();
        var data = packet.data();
        if (usac == null) {
            decoder.submit(data, 0, data.length);
        } else {
            replacement = usac.reconfigure(data, 0, data.length);
            accessUnit = data;
        }
        output.open();
    }

    /**
     * @throws MediaException.Malformed if the packet is corrupt from this block on, or the stream fails the integrity
     * check that {@link com.github.auties00.smalt.audio.AudioDecoderOptions#verifyIntegrity()} requested
     * @throws MediaException.Unsupported if the packet uses a coding tool this decoder lacks
     * @throws MediaException.LimitExceeded if the block needs more than the decoder's limits allow
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public AudioBuffer poll() throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        if (!output.take()) {
            return null;
        }
        try {
            var block = next();
            if (block != null) {
                output.open();
            }
            return block;
        } catch (MediaException exception) {
            accessUnit = null;
            concealing = 0;
            finishing = false;
            throw exception;
        }
    }

    /**
     * Returns the next block that is due, after the output stage.
     *
     * @return the block, or {@code null} when none is left
     */
    private AudioBuffer next() throws MediaException.Malformed, MediaException.Unsupported.Feature,
            MediaException.LimitExceeded {
        while (true) {
            AudioBuffer block;
            if (replacement != null) {
                block = usac.drain();
                if (block == null) {
                    usac = replacement;
                    replacement = null;
                }
            } else if (accessUnit != null) {
                var data = accessUnit;
                accessUnit = null;
                block = usac.decode(data, 0, data.length);
            } else if (concealing > 0) {
                concealing--;
                block = usac != null ? usac.conceal() : decoder.conceal();
            } else if (finishing) {
                block = usac != null ? usac.drain() : null;
                if (block == null) {
                    var delayed = stage.drain();
                    finishing = delayed != null;
                    return delayed;
                }
            } else {
                block = usac != null ? null : decoder.next();
                if (block == null) {
                    return null;
                }
            }
            if (block != null) {
                var processed = stage.process(block);
                if (processed != null) {
                    return processed;
                }
            }
        }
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
     * <p>The concealment unit is {@link #frameLength()}. Each unit is a block whose spectrum repeats, channel by
     * channel, the last one synthesized with random signs: at full amplitude for the first block lost in a row,
     * halved for each further one, and silent from the fifth on, the overlap of the transform smoothing every
     * join. A channel whose last block had eight short windows is concealed with a long stop window
     * whose lines interleave the short windows' lines, and one whose last block had a long start window with a long
     * stop window, so the window sequence stays valid; the others use a long window. With spectral band replication,
     * the high band repeats the last envelope, 6 dB lower for each further block, until the core falls silent, and
     * parametric stereo keeps its last parameters. Before the first block, and after the channel layout changed, the
     * span is silence.
     *
     * <p>A USAC stream (object type 42) conceals each unit in the coding mode of the last frame of each core channel,
     * fading over the lost units: the first lost unit of a frequency domain channel repeats its last spectrum
     * (short windows interleaved into a long stop window) and each further one repeats it with random signs, a
     * linear prediction domain channel moves its LPC filters from the last ones toward their long-term mean and
     * continues an ACELP excitation at the last pitch lag with a random innovation and decaying gains, repeats a
     * long TCX spectrum with random signs at the last gain, or a 256-sample TCX excitation at its estimated pitch;
     * the core output falls by an eighth for each lost unit after the first (from the first in the linear prediction
     * domain), is silent from the ninth (the eighth) on, with its high band and upmix, and rises back by an eighth
     * for each decoded unit. Enhanced spectral band replication repeats its last envelope one quantization
     * step quieter for each unit (predictive vector coding keeps its last prediction index), MPEG Surround 2-1-2
     * keeps the last parameter set of its last frame and the MPEG-D DRC decoder its last gains. The access units
     * after the span are concealed until one is independent. With MPEG-D DRC, a span concealed before the first
     * block produces fewer samples by the DRC delay, as the first decoded block does.
     *
     * @implNote This implementation substitutes spectra in the manner of the informative error concealment of
     * ISO/IEC 14496-3 but without its interpolation toward the next good block, which would delay the output by a
     * block. The USAC concealment follows the error concealment of libxaac, without the frame of delay libxaac adds
     * to its output while concealment is on, and keeps the spectrum of every decoded frame and the linear prediction
     * state of each channel apart, where libxaac skips the first frame after a loss and shares that state between
     * channels.
     * @throws IllegalArgumentException if {@code samples} is not positive
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public int conceal(int samples) throws InterruptedException {
        ParallelBands.checkStop();
        Checks.positive("samples", samples);
        output.requireDrained();
        var unit = frameLength();
        var units = Math.min(Math.max(1, (samples + unit / 2) / unit), Integer.MAX_VALUE / unit);
        concealing = units;
        output.open();
        return usac != null ? usac.concealedSamples(units) : units * unit - Math.min(units * unit, stage.swallowed());
    }

    /**
     * {@inheritDoc}
     *
     * <p>AAC buffers nothing beyond the overlap of the last frame, which belongs to the priming
     * of a frame that never comes, so this makes no block due, except for a stream decoded through
     * the MPEG-D DRC decoder, where the samples its delay still holds become due.
     *
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void finish() throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        output.requireDrained();
        stage.finish();
        finishing = true;
        output.open();
    }
}
