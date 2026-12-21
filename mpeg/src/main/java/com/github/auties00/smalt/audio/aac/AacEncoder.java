package com.github.auties00.smalt.audio.aac;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioEncoder;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.aac.internal.AacKernels;
import com.github.auties00.smalt.audio.aac.internal.AudioSpecificConfig;
import com.github.auties00.smalt.audio.aac.internal.EncoderEngine;
import com.github.auties00.smalt.audio.aac.internal.EncoderMetadata;
import com.github.auties00.smalt.audio.aac.internal.drc.UniDrcWriter;
import com.github.auties00.smalt.audio.aac.internal.sbr.SbrEncoder;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.codec.EncoderCheckpoints;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Optional;

/**
 * Encodes planar float samples into MPEG-4 AAC packets: AAC Low Complexity, HE-AAC, HE-AAC v2 or USAC (the core of
 * xHE-AAC), as {@link AacEncoderOptions#profile()} selects.
 *
 * <p>Each packet is one {@code raw_data_block} (without an ADTS header) of {@link #frameSize()} samples
 * per channel, and {@link #codecConfig()} is the {@code AudioSpecificConfig} a container stores. Packet
 * timestamps count samples from the first input sample; decoders output {@link #delay()} priming samples
 * before the first input sample, which the container signals, for example with an MP4 edit list. The
 * encoder buffers input of any length and completes a packet whenever a frame and its look-ahead are complete;
 * {@link #finish()} pads the input with silence and completes packets until every input sample is
 * covered.
 *
 * <p>HE-AAC codes an AAC Low Complexity core at half the sampling rate, with frames of
 * {@link AacEncoderOptions#frameLength()} core samples, so each packet covers twice as many input samples;
 * the band from the core's crossover to the stop frequency
 * ({@link AacEncoderOptions#effectiveBandwidth()}) is coded as spectral band replication data in a fill
 * element after each single channel and channel pair element. LFE channels have no spectral band replication.
 * HE-AAC v2 codes a stereo input as a mono core and its spectral band replication, with parametric stereo
 * data carrying the intensity differences and coherences of 20 stereo bands (10 below 21 kbit/s). The
 * {@code AudioSpecificConfig} signals the extensions as {@link AacEncoderOptions#signaling()} selects; an
 * ADTS muxer writes the core's configuration, the implicit form. A decoder without spectral band
 * replication plays the core of an implicitly or backward-compatibly signaled stream at half the rate.
 *
 * <p>USAC (ISO/IEC 23003-3) codes frames of 1024 samples in the USAC syntax with its frequency domain coder: the
 * same window switching, psychoacoustic model, TNS, M/S stereo and rate control as AAC Low Complexity, with the
 * quantized spectra coded by the context-adaptive arithmetic coder instead of Huffman codebooks and a scalefactor in
 * every band. About once a second (every {@code round(sampleRate / 1024)} frames, from the first) a frame is
 * independent ({@code usacIndependencyFlag} set): only its packet is a key packet, a random access point; the frames
 * in between continue the arithmetic coder's context from the frame before. Constant bitrate frames pad with a fill
 * extension element, and with
 * {@link AacEncoderOptions#noiseSubstitution()} the decoder's noise filling fills the lines and bands quantized to
 * zero. A declared {@link AacEncoderOptions#programLoudness()} goes into the configuration's
 * {@code loudnessInfoSet()}. The encoder uses neither the linear prediction domain coder, nor enhanced spectral band
 * replication, nor MPEG Surround 2-1-2, nor complex prediction stereo.
 *
 * <p>The layout is coded as channel configuration {@link AacEncoderOptions#channelConfiguration()}:
 * the configuration's channel elements in their ISO/IEC 14496-3 order or, for configuration 0, the
 * elements of a program config element that the {@code AudioSpecificConfig} carries. Each input
 * channel is coded on the element that feeds its loudspeaker, so a decoder outputs the same
 * channels in WAVE order
 * ({@link com.github.auties00.smalt.audio.Speaker} declaration order). LFE channels are coded with
 * long windows only, band-limited to 240 Hz. ADTS headers carry only channel configurations 0 to 7
 * (0 with the program config element repeated in every frame) and 1024-sample frames; the other
 * streams need a container that stores the {@code AudioSpecificConfig}, such as MP4 or Matroska.
 *
 * <p>Coding tools: window switching between long and eight short windows (grouped) driven by a
 * transient detector, sine and Kaiser-Bessel-derived windows, a psychoacoustic model with
 * spreading, threshold in quiet and pre-echo control, TNS on transients and tonal-in-time
 * spectra, per-band M/S stereo, scalefactors refined against the measured quantization error,
 * sections chosen by dynamic programming, and a bit reservoir in constant bitrate mode. Perceptual
 * noise substitution ({@link AacEncoderOptions#noiseSubstitution()}) and intensity stereo
 * ({@link AacEncoderOptions#intensityStereo()}) code the bands they suit when enabled. Input samples outside
 * {@code [-1, 1]} are clipped; NaN samples are coded as silence.
 *
 * <p>Instances are not thread-safe.
 */
public final class AacEncoder implements AudioEncoder {
    static {
        EncoderCheckpoints.register(AacEncoder.class, encoder -> {
            // the engine (or the SBR encoder around it) holds the input waiting for a frame, the look-ahead, the
            // bit reservoir and the per-channel analysis; the encoder adds the counts, the packets not polled and
            // the options a retarget replaces
            var aac = (AacEncoder) encoder;
            var core = aac.engine != null ? aac.engine.undo() : aac.sbr.undo();
            var options = aac.options;
            var received = aac.received;
            var finished = aac.finished;
            var packets = new ArrayList<>(aac.packets);
            return () -> {
                core.run();
                aac.options = options;
                aac.received = received;
                aac.finished = finished;
                aac.packets.clear();
                aac.packets.addAll(packets);
            };
        });
    }

    /**
     * The options in use: those the encoder was created with, with the bitrate of the last
     * {@link #setTargetBitrate(long)}.
     */
    private AacEncoderOptions options;

    /**
     * The number of input samples per channel of one packet.
     */
    private final int frameLength;

    /**
     * The encoding engine of AAC Low Complexity and USAC, or {@code null} for HE-AAC.
     */
    private final EncoderEngine engine;

    /**
     * The encoder of HE-AAC, or {@code null} for the other profiles.
     */
    private final SbrEncoder sbr;

    /**
     * The {@code AudioSpecificConfig}.
     */
    private final byte[] audioSpecificConfig;

    /**
     * The number of input samples per channel received.
     */
    private long received;

    /**
     * The complete packets not polled yet.
     */
    private final ArrayDeque<Packet> packets = new ArrayDeque<>();

    /**
     * Whether {@link #finish()} ran.
     */
    private boolean finished;

    /**
     * Constructs an encoder under {@link AacEncoderOptions#defaults()}: 48 kHz stereo at 128 kbit/s,
     * constant bitrate.
     */
    public AacEncoder() {
        this(AacEncoderOptions.defaults());
    }

    /**
     * Constructs an encoder under explicit options.
     *
     * @param options the format, bitrate and bandwidth
     */
    public AacEncoder(AacEncoderOptions options) {
        this.options = Objects.requireNonNull(options, "options");
        var layout = options.coding();
        var vbr = options.bitrateMode() == AacBitrateMode.VBR;
        if (options.profile() == AacProfile.USAC) {
            this.frameLength = options.frameLength();
            this.engine = new EncoderEngine(options.sampleRate(), frameLength, layout, options.bitrate(),
                    options.bitrate(), vbr, options.effectiveBandwidth(), AudioSpecificConfig.AOT_USAC,
                    AacKernels.INSTANCE);
            this.sbr = null;
            var loudness = options.programLoudness().isPresent()
                    ? UniDrcWriter.loudnessInfoSet(options.programLoudness().getAsDouble(),
                    options.samplePeak().orElse(Double.NaN)) : null;
            this.audioSpecificConfig = AudioSpecificConfig.usac(options.sampleRate(), layout.channelConfiguration(),
                    layout.elementTypes(), options.noiseSubstitution(), loudness);
            engine.setNoiseFilling(options.noiseSubstitution());
        } else if (options.profile() == AacProfile.LC) {
            this.frameLength = options.frameLength();
            this.engine = new EncoderEngine(options.sampleRate(), frameLength, layout, options.bitrate(),
                    options.bitrate(), vbr, options.effectiveBandwidth(), AudioSpecificConfig.AOT_LC,
                    AacKernels.INSTANCE);
            this.sbr = null;
            this.audioSpecificConfig = AudioSpecificConfig.lowComplexity(options.sampleRate(),
                    layout.channelConfiguration(), frameLength, layout.programConfig());
        } else {
            var ps = options.profile() == AacProfile.HE_V2;
            this.frameLength = 2 * options.frameLength();
            this.engine = null;
            this.sbr = new SbrEncoder(options.sampleRate(), options.frameLength(), layout, options.bitrate(), vbr,
                    ps, AacKernels.INSTANCE);
            var signaling = switch (options.signaling()) {
                case IMPLICIT -> 0;
                case BACKWARD_COMPATIBLE -> 1;
                case HIERARCHICAL -> 2;
            };
            this.audioSpecificConfig = AudioSpecificConfig.highEfficiency(options.sampleRate() / 2,
                    options.sampleRate(), ps ? 1 : layout.channelConfiguration(), options.frameLength(),
                    ps ? null : layout.programConfig(), ps, signaling);
        }
        if (engine != null && options.profile() == AacProfile.LC) {
            var metadata = metadata(options, engine.lfeChannels(), options.sampleRate(), frameLength);
            if (metadata.active()) {
                engine.setMetadata(metadata);
            }
        } else if (sbr != null) {
            var metadata = metadata(options, sbr.lfeChannels(), options.sampleRate() / 2, options.frameLength());
            if (metadata.active()) {
                sbr.setMetadata(metadata);
            }
        }
        if ((options.noiseSubstitution() || options.intensityStereo()) && options.profile() != AacProfile.USAC) {
            if (engine != null) {
                engine.setCodingTools(options.noiseSubstitution(), options.intensityStereo());
            } else {
                sbr.setCodingTools(options.noiseSubstitution(), options.intensityStereo());
            }
        }
    }

    /**
     * Creates the loudness, dynamic range control and downmix metadata the options declare.
     *
     * @param options the encoder options declaring the metadata
     * @param lfe whether each coded channel is an LFE channel
     * @param sampleRate the sampling rate of the coded channels
     * @param frameLength the number of samples per frame of the coded channels
     * @return the metadata, which may write nothing
     */
    private static EncoderMetadata metadata(AacEncoderOptions options, boolean[] lfe, int sampleRate,
                                            int frameLength) {
        return new EncoderMetadata(options.programLoudness().orElse(Double.NaN),
                options.samplePeak().orElse(Double.NaN), options.dynamicRangeProfile(),
                options.heavyCompressionProfile(), options.centerMixLevel().orElse(null),
                options.surroundMixLevel().orElse(null), lfe.length, lfe, options.layout().channels(), sampleRate,
                frameLength);
    }

    /**
     * {@return the options in use: those the encoder was created with, with the bitrate of the last
     * {@link #setTargetBitrate(long)} when one was set}
     */
    public AacEncoderOptions options() {
        return options;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The target must fit the format as {@link AacEncoderOptions#bitrate()} requires. In constant bitrate mode
     * the frames coded from now on average exactly the new bitrate, the bit reservoir keeping its fullness up to the
     * capacity of the new rate; in variable bitrate mode the new bitrate is the nominal one the coding quality is
     * derived from. With the profiles other than HE-AAC and HE-AAC v2 an automatic bandwidth follows the new
     * bitrate, and {@link #options()} reports it. With HE-AAC and HE-AAC v2 the target must stay in the range of
     * {@link AacEncoderOptions#bitrate()} for the configured profile and layout; the core takes the new bitrate, while
     * the spectral band replication and parametric stereo keep the frequency range and the stereo bands they started
     * with, so the stream may then code another range than the {@link AacEncoderOptions#effectiveBandwidth()} that
     * {@link #options()} reports for the new bitrate.
     *
     * @throws IllegalArgumentException if {@code bitsPerSecond} is outside the range of bitrates the format allows
     * @throws IllegalStateException if the encoder was finished
     */
    @Override
    public void setTargetBitrate(long bitsPerSecond) throws MediaException.Unsupported {
        if (finished) {
            throw new IllegalStateException("the encoder was finished");
        }
        if (bitsPerSecond <= 0 || bitsPerSecond > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("invalid bitrate " + bitsPerSecond);
        }
        var retargeted = options.toBuilder().bitrate((int) bitsPerSecond).build();
        options = retargeted;
        if (engine != null) {
            engine.retarget(retargeted.bitrate(), retargeted.effectiveBandwidth());
        } else {
            sbr.retarget(retargeted.bitrate());
        }
    }

    @Override
    public Codec codec() {
        return Codec.AAC;
    }

    @Override
    public int sampleRate() {
        return options.sampleRate();
    }

    @Override
    public ChannelLayout layout() {
        return options.layout();
    }

    /**
     * {@inheritDoc}
     *
     * @return {@link AacEncoderOptions#frameLength()}, 1024 or 960; twice that for HE-AAC
     */
    @Override
    public int frameSize() {
        return frameLength;
    }

    /**
     * {@inheritDoc}
     *
     * <p>For AAC Low Complexity and USAC the delay is exactly one frame, {@link #frameSize()} samples: the
     * first packet's window starts one frame before the first input sample. For HE-AAC it is one frame plus the
     * delays of the QMF filterbanks of the encoder and of a decoder conforming to ISO/IEC 14496-3: 1539
     * samples more.
     */
    @Override
    public int delay() {
        return sbr != null ? sbr.delay() : frameLength;
    }

    /**
     * {@inheritDoc}
     *
     * @return the {@code AudioSpecificConfig}: for AAC Low Complexity two bytes, followed by the program config element
     * when {@link AacEncoderOptions#channelConfiguration()} is 0; for HE-AAC the form
     * {@link AacEncoderOptions#signaling()} selects; for USAC the object type 42 form carrying the {@code UsacConfig}
     */
    @Override
    public Optional<byte[]> codecConfig() {
        return Optional.of(audioSpecificConfig.clone());
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalStateException if the encoder was finished
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void encode(AudioBuffer input) throws InterruptedException {
        Objects.requireNonNull(input, "input");
        if (finished) {
            throw new IllegalStateException("the encoder was finished");
        }
        if (input.sampleRate() != options.sampleRate() || !input.layout().equals(options.layout())) {
            throw new IllegalArgumentException("input " + input.sampleRate() + " Hz " + input.layout().speakers()
                    + " does not match the encoder's " + options.sampleRate() + " Hz " + options.layout().speakers());
        }
        ParallelBands.checkStop();
        var planes = input.planes();
        var offset = 0;
        var remaining = input.frames();
        received += remaining;
        while (remaining > 0) {
            var count = Math.min(remaining, capacity());
            if (engine != null) {
                engine.push(planes, offset, count);
            } else {
                sbr.push(planes, offset, count);
            }
            offset += count;
            remaining -= count;
            drain();
        }
    }

    @Override
    public Packet poll() throws InterruptedException {
        ParallelBands.checkStop();
        return packets.poll();
    }

    /**
     * {@inheritDoc}
     *
     * <p>The encoder accepts no further input.
     *
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void finish() throws InterruptedException {
        ParallelBands.checkStop();
        if (finished) {
            return;
        }
        finished = true;
        if (received == 0) {
            return;
        }
        var needed = (received + delay() + frameLength - 1) / frameLength;
        while (frames() < needed) {
            if (!frameReady()) {
                if (engine != null) {
                    engine.pad(engine.capacity());
                } else {
                    sbr.pad(sbr.capacity());
                }
                continue;
            }
            emit();
        }
    }

    /**
     * Returns the number of input samples per channel the encoder takes before it must encode.
     *
     * @return the free capacity
     */
    private int capacity() {
        return engine != null ? engine.capacity() : sbr.capacity();
    }

    /**
     * Returns whether the next frame is ready to encode.
     *
     * @return {@code true} when a packet can be completed
     */
    private boolean frameReady() {
        return engine != null ? engine.frameReady() : sbr.frameReady();
    }

    /**
     * Returns the number of packets completed.
     *
     * @return the packet count
     */
    private long frames() {
        return engine != null ? engine.frames() : sbr.frames();
    }

    /**
     * Encodes every complete frame.
     */
    private void drain() {
        while (frameReady()) {
            emit();
        }
    }

    /**
     * Encodes the next frame into a packet, queued for {@link #poll()}.
     */
    private void emit() {
        var timestamp = frames() * frameLength;
        var block = engine != null ? engine.encodeFrame() : sbr.encodeFrame();
        packets.add(new Packet(0, block, timestamp, timestamp, frameLength, engine == null || engine.independent()));
    }
}
