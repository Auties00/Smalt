package com.github.auties00.smalt.audio;

import com.github.auties00.smalt.internal.codec.PacketSamples;
import com.github.auties00.smalt.audio.process.ChannelMixer;
import com.github.auties00.smalt.audio.process.ChannelMixerOptions;
import com.github.auties00.smalt.audio.process.Resampler;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.internal.ConfigChanges;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.codec.AudioConfigs;
import com.github.auties00.smalt.internal.codec.DecoderRestarts;
import com.github.auties00.smalt.internal.codec.PacketTimes;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.Rational;

import java.io.IOException;
import java.lang.reflect.Array;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Turns the packets of one audio track into exactly the samples a player outputs, in a chosen
 * sampling rate and channel layout.
 *
 * <p>The caller demuxes and feeds the track's packets in order with {@link #decode(Packet)}, then
 * calls {@link #finish()} once the track ends, and drains the converted samples with
 * {@link #read(float[][], int, int)}. The decoder drops the leading samples the container marks
 * as encoder priming ({@link AudioTrack#skipSamples()}), drops the end padding a container marks
 * by shortening the declared duration of the track's last packet, stops after the track's
 * declared duration, mixes to the requested layout and resamples to the requested rate. A packet
 * flagged {@link PacketFlag#DISCARD} is decoded and its output dropped; the
 * {@link com.github.auties00.smalt.track.PacketSideData#discardStart() discard start} of a packet
 * drops the start of its output, and a packet with a
 * {@link com.github.auties00.smalt.track.PacketSideData#discardEnd() discard end} keeps no more
 * output than its duration. A packet whose side data carries a
 * {@link com.github.auties00.smalt.track.PacketSideData#newCodecConfig() new codec configuration}
 * that differs from the one in use drains the codec and continues with a codec created from the
 * new configuration; a change of sampling rate or channel layout is converted to the output's,
 * which stays the one chosen at creation. Packets
 * are decoded one packet late, so the last one is known when it is decoded: the durations of
 * earlier packets can be rounded by a coarse container time base and never cut decoded audio. A
 * packet the codec rejects as corrupt is skipped, as players do, its time filled with silence as a gap
 * below; a run of
 * {@value #MAX_CONSECUTIVE_FAILURES} corrupt packets in a row fails.
 *
 * <p>A call of {@link #decode(Packet)} that ends with {@link InterruptedException} has not taken the packet, and one of
 * {@link #finish()} leaves the end of the track due: the same call made again goes on, and the output is that of an
 * uninterrupted run.
 *
 * <p>A packet that presents samples starts on the track's timeline at its timestamp plus its discard
 * start. When that is later than the end of the samples the presenting packet before it presented,
 * the gap is filled with silence: an MP4 empty edit or audio dwell edit after a media edit, a media
 * edit longer than the media it presents, a packet the codec rejected, a discarded packet or discard
 * start that keeps its time, a gap in the source. The silence counts toward the declared duration and
 * is converted like decoded samples, but the converted silence is queued as its length, not its samples; a gap whose
 * silence would take more bytes as samples than {@link AudioStreamDecoderOptions#limits()} allow is refused. A gap is
 * filled when it exceeds what the rounding of the
 * timestamps explains, from the second packet on: nothing when the track's
 * {@linkplain AudioTrack#timestampPrecision() timestamp precision} is one sample, otherwise under two units of that
 * precision plus one sample, and two milliseconds and one sample until a packet followed the one before it exactly
 * (sound that is not coded does from the start) and once a packet started a little before the end of the one before
 * it, which shows times rounded to milliseconds whatever the container states. Smaller
 * differences, overlaps and timestamps that drift from the samples leave the samples joined (a copy from Matroska
 * to MP4 may state a short pause near its start that its writer rounded into it; MP4 is exact, so it is filled), and
 * the
 * packets that are all said to last longer than their samples by the same amount are joined, and the
 * packet after one that overlapped the samples before it by more than the rounding follows it without a
 * gap, so that a single wrong timestamp opens none. A packet
 * that changes the codec configuration starts the timeline afresh, as the splice of two streams it
 * usually marks (concatenated transport stream segments) leaves no gap to play: its samples follow
 * the samples before it. The time before
 * the first presenting packet is not filled: the output starts with the first sample the track
 * presents, whose time {@link #startMicros()} tells. The track's {@linkplain AudioTrack#duration() duration}, the time
 * it ends, bounds the output accordingly.
 *
 * <p>The codec's layout is the default output layout, except that a PCM, FLAC, AAC, ALAC or Vorbis track whose
 * container declares an {@linkplain ChannelLayout#ambisonics() ambisonic} layout of as many channels (the MP4
 * spatial audio box, a QuickTime or CAF higher-order ambisonics layout, the WAVE B-format sub-format, WAVE ADM
 * metadata) outputs that layout. The declared layout names the stream's channels in the order the codec's decoder
 * outputs them when the codec gives every channel a speaker: AAC, ALAC and Vorbis decoders reorder their coded
 * channels to the WAVE order of their speakers, the order their encoders take as input, so that an AAC file coded
 * from ambisonic PCM and given a spatial audio box reads back in the PCM's order. It names them in coded order when
 * the codec does not give every channel a speaker (an AAC program configuration with channels of no position), and
 * the decoder's reordering ({@link AudioDecoder#codedChannelOrder()}) is then undone: float output is mixed to the
 * declared layout, and integer and double output keep the codec's channel order and report the declared components
 * in that order.
 *
 * <p>The output is 32-bit floats unless {@link AudioStreamDecoderOptions#sampleFormat()} asks for
 * another {@link SampleFormat}: {@link SampleFormat#INTEGER} outputs the codec's own integer
 * samples bit for bit ({@link #readIntegers(int[][], int, int)}), and {@link SampleFormat#DOUBLE}
 * 64-bit floats ({@link #readDoubles(double[][], int, int)}). Both keep the codec's rate and layout
 * and output its samples unchanged; the trimming is the same in every format. A part of the stream
 * that changes the rate or layout mid-way is converted as in float output, then quantized to the
 * output's sample size (rounded to nearest, ties toward positive infinity, and clamped) or widened to
 * doubles. Integer output keeps the sample size {@link #bitsPerSample()} reports: blocks of a
 * narrower size are shifted left to it, which keeps their values, and blocks of a wider size are
 * rounded to it as converted parts are.
 *
 * <p>The decoder also learns how the track's timestamps map to its output: once two packets
 * produced samples, {@link #origin()} is the difference between a packet's timestamp and the
 * index of its first output sample, which is constant for a container and codec whose timestamps
 * count samples exactly (it is zero for most, and the Opus pre-skip where a container stamps the
 * first Opus packet at zero), and varies when the container rounds them (Matroska stores
 * milliseconds, which do not fall on sample boundaries for most packet durations). A reader
 * that seeks uses it to restart sample-accurately: {@link #measure(Demuxer, AudioTrack, AudioStreamDecoderOptions)}
 * records it, with the track's first timestamp, in a {@link Timing}, which tells where to seek the
 * demuxer and which {@link #startAt(long, Timing)} uses to align the output.
 *
 * <p>An instance is not thread-safe.
 */
public final class AudioStreamDecoder implements AutoCloseable {
    /**
     * The number of consecutive corrupt packets after which decoding fails.
     */
    private static final int MAX_CONSECUTIVE_FAILURES = 16;

    /**
     * The track being decoded.
     */
    private final AudioTrack track;

    /**
     * The codec decoder of {@link #track}, replaced when a packet changes the codec configuration.
     */
    private AudioDecoder decoder;

    /**
     * The options the codec decoders are created with.
     */
    private final AudioDecoderOptions decoderOptions;

    /**
     * The codec configuration of {@link #decoder}, or {@code null} when it has none.
     */
    private byte[] config;

    /**
     * Whether the packet being decoded is decoded only so that later packets decode, its output
     * dropped.
     */
    private boolean packetDiscarded;

    /**
     * The number of decoded samples to drop from the start of the packet being decoded.
     */
    private long packetSkip;

    /**
     * The sampling rate of the output.
     */
    private final int outputRate;

    /**
     * The channel layout of the output.
     */
    private final ChannelLayout outputLayout;

    /**
     * The ambisonic layout the container declares for the stream's channels in stream order, or {@code null} when
     * the codec's own layout stands.
     */
    private final ChannelLayout declared;

    /**
     * The layout the codec's output channels carry under {@link #declared}: {@link #declared} itself, or its
     * channels in the codec's output order when the stream order is the coded order the codec reorders; {@code null}
     * when {@link #declared} is.
     */
    private final ChannelLayout relabeled;

    /**
     * The codec's output layout {@link #relabeled} applies to.
     */
    private final ChannelLayout codecLayout;

    /**
     * The representation of the output samples.
     */
    private final SampleFormat format;

    /**
     * The converted samples not yet read, the silence of a gap held as its length.
     */
    private final OutputQueue queued;

    /**
     * Whether the samples being queued come from the silence filling a gap, so that those that stay silent are
     * queued as a length.
     */
    private boolean silencing;

    /**
     * The sample size of the integer output, 0 until known or when the output is not integer.
     */
    private int outputBits;

    /**
     * Scratch planes holding integer samples converted to {@link #outputBits}.
     */
    private int[][] rescaled;

    /**
     * Scratch block holding float samples widened to doubles, for a codec without double output.
     */
    private DoubleAudioBuffer widened;

    /**
     * Scratch block holding an exact block scaled to floats, for a part that changes the rate or
     * layout.
     */
    private AudioBuffer narrowed;

    /**
     * Scratch planes holding converted float samples quantized or widened for {@link #queued}.
     */
    private Object[] quantized;

    /**
     * The samples behind the declared end, held until the track ends there or goes on.
     */
    private final ArrayDeque<Object> beyond = new ArrayDeque<>();

    /**
     * The number of samples in {@link #beyond}, or -1 once there were more than {@link #beyondLimit}.
     */
    private long beyondFrames;

    /**
     * The most samples the rounding of the declared end explains, zero where it is exact.
     */
    private final long beyondLimit;

    /**
     * The presentation time of the first sample of the track in its time base, or {@link #UNKNOWN}.
     */
    private long trackStart = UNKNOWN;

    /**
     * The presentation time of the first sample of the output in microseconds, or -1 while unknown.
     */
    private long outputStartMicros = -1;

    /**
     * The number of decoded samples still to drop as encoder priming.
     */
    private long skipRemaining;

    /**
     * The number of decoded samples still to keep before the declared duration ends.
     */
    private long keepRemaining;

    /**
     * The number of decoded samples the packet being decoded may produce: the declared duration
     * of the track's last packet, or {@link Long#MAX_VALUE} for any other packet and for a last
     * packet that declares none.
     */
    private long packetLimit;

    /**
     * The number of decoded samples the packet being decoded produced so far.
     */
    private long packetProduced;

    /**
     * The mixer converting decoded blocks to {@link #outputLayout}, or {@code null} when none is
     * needed.
     */
    private ChannelMixer mixer;

    /**
     * The settings every {@link #mixer} is created with.
     */
    private final ChannelMixerOptions mixing;

    /**
     * Whether {@link #mixing} holds a caller's matrix, which applies even between equal layouts.
     */
    private final boolean customMatrix;

    /**
     * The layout {@link #mixer} converts from.
     */
    private ChannelLayout mixerInput;

    /**
     * The resampler converting mixed blocks to {@link #outputRate}, or {@code null} when none is
     * needed.
     */
    private Resampler resampler;

    /**
     * The rate {@link #resampler} converts from.
     */
    private int resamplerInput;

    /**
     * Scratch planes holding a mixed block.
     */
    private float[][] mixed;

    /**
     * Scratch planes holding a resampled block.
     */
    private float[][] resampled;

    /**
     * The number of consecutive packets the codec rejected.
     */
    private int consecutiveFailures;

    /**
     * The packet received but not decoded yet, or {@code null}.
     */
    private Packet pending;

    /**
     * The index, in a decode from the start of the track, assumed for the first sample produced
     * after a seek when no second producing packet aligns it.
     */
    private long heldStart;

    /**
     * Whether {@link #finish()} ran.
     */
    private boolean finished;

    /**
     * Whether {@link #finish()} was called, which an interrupt may have ended before {@link #finished}.
     */
    private boolean finishing;

    /**
     * Whether the trimming of {@link #pending} is set up, so that decoding it again after an interrupt goes on from
     * there.
     */
    private boolean begun;

    /**
     * Whether the codec has taken {@link #pending} and blocks may be left to receive.
     */
    private boolean taken;

    /**
     * Whether the codec was told of the end of its packets and blocks may be left to receive.
     */
    private boolean draining;

    /**
     * The codec that replaces the one being drained, or {@code null}.
     */
    private AudioDecoder successor;

    /**
     * The failure to report once the blocks the codec still holds are dropped, or {@code null}.
     */
    private MediaException.LimitExceeded refused;

    /**
     * The presentation time in microseconds the output starts at after a seek, applied when the
     * first packet arrives, or {@code -1} when no seek is pending.
     */
    private long startMicros = -1;

    /**
     * The timestamp of the track's first packet, in the track's time base, or
     * {@link Packet#NO_TIMESTAMP} when unknown.
     */
    private long streamStart = Packet.NO_TIMESTAMP;

    /**
     * The difference between a packet's timestamp, in samples at the codec rate, and the index of
     * its first output sample, or {@link #UNKNOWN}.
     */
    private long origin = UNKNOWN;

    /**
     * Whether {@link #startAt(long, Timing)} ran, so that the decoder does not decode from the
     * start of the track and learns no {@link #origin}.
     */
    private boolean restarted;

    /**
     * Whether every producing packet after the first of a decode from the start agreed with
     * {@link #origin}, so that the track's timestamps place packets to the sample.
     */
    private boolean timestampsExact = true;

    /**
     * Whether a decode from the start placed a presenting packet, so that {@link #positionOffset} holds.
     */
    private boolean placedOnce;

    /**
     * The difference between the output position of the first presenting packet of a decode from the start and its
     * start on the timeline.
     */
    private long positionOffset;

    /**
     * How long the packet being decoded lasts in samples when it is the first a codec gives samples of, which may be
     * fewer, else -1.
     */
    private long firstLasting = -1;

    /**
     * How many samples the codec gives later than the packets that hold them, until its stream ends.
     */
    private long heldBack;

    /**
     * Whether the codec gave no samples yet, since the start or a change of its configuration.
     */
    private boolean unheard = true;

    /**
     * Whether every presenting packet of a decode from the start started at the output position its timestamp puts
     * it at by the first one.
     */
    private boolean positionsFollow = true;

    /**
     * The number of samples the codec produced so far, before any trimming.
     */
    private long produced;

    /**
     * The number of packets whose decoding produced samples.
     */
    private int producingPackets;

    /**
     * The packet being decoded, or {@code null} while the codec is flushed.
     */
    private Packet current;

    /**
     * Whether {@link #current} produced samples yet.
     */
    private boolean currentProduced;

    /**
     * The placement of the presenting packets on the track's timeline, which decides the gaps filled with silence.
     */
    private final PacketTimeline timeline;

    /**
     * The number of samples at the codec rate that reached the output stage so far, silence filling gaps included:
     * what the packets presented after their own trimming, before the priming, the seek target and the declared
     * duration drop any. In a decode from the start, output sample {@code i} is the one at position
     * {@code i} plus the priming.
     */
    private long position;

    /**
     * Whether {@link #position} and {@link #timeline} are those of a decode from the start of the track: the decoder
     * received the track from its first packet, or took the state of a {@link SeekPoints.Point}.
     */
    private boolean exact = true;

    /**
     * The record the decoder adds points to while it is {@link #exact}, or {@code null}.
     */
    private SeekPoints points;

    /**
     * The counter that predicts the samples the codec decodes each packet to, checked against them while the decoder
     * is {@link #exact}, or {@code null}.
     */
    private PacketSamples counter;

    /**
     * Whether {@link #expected} holds the prediction for {@link #current}, still to be checked.
     */
    private boolean expecting;

    /**
     * The number of samples {@link #counter} predicted for {@link #current}.
     */
    private long expected;

    /**
     * Whether the codec rejected {@link #current}.
     */
    private boolean currentRejected;

    /**
     * Whether a packet decoded to another number of samples than {@link #counter} predicted.
     */
    private boolean countMismatch;

    /**
     * The largest timestamp of the track's packets so far, while the decoder is {@link #exact}.
     */
    private long maxStamp = Long.MIN_VALUE;

    /**
     * The point a restarted decoder takes the state of when its packet arrives, or {@code null}; the packets before
     * it are decoded and their output dropped.
     */
    private SeekPoints.Point adopting;

    /**
     * Whether the state of {@link #adopting} could not be taken: the packets before it did not prime the codec, its
     * packet decodes at another rate or starts after the target, or a later packet came first.
     */
    private boolean adoptFailed;

    /**
     * Whether the state this decoder took came from a replay of the packet headers, so that the points it records
     * stand or fall with the replay's counts.
     */
    private boolean fromReplay;

    /**
     * The number of packets decoded before the packet of {@link #adopting}.
     */
    private int warmupPackets;

    /**
     * The bytes of MP3 main data in the packets decoded before the packet of {@link #adopting}.
     */
    private long warmupMainData;

    /**
     * The MP3 frames decoded before the packet of {@link #adopting} once their bit reservoir was whole.
     */
    private int warmupWholeFrames;

    /**
     * Whether the timing a seek restarted with showed the timestamps exact, so that a target inside a gap is told
     * from the rounding by the rounding of the track's time base rather than that of millisecond timestamps.
     */
    private boolean restartExact;

    /**
     * A silent block in the codec's output form, filling gaps between packets, or {@code null} until the
     * first gap.
     */
    private Object silence;

    /**
     * Whether the output after a seek waits for the second producing packet to align it.
     */
    private boolean aligning;

    /**
     * The seek target plus the encoder priming, in samples at the codec rate, while aligning.
     */
    private long alignTarget;

    /**
     * The index, at the codec rate in a decode from the start, of the first decoded sample the output
     * presents after a seek: the seek target plus the encoder priming.
     */
    private long alignTime;

    /**
     * The index, at the codec rate in a decode from the start, of the first decoded sample kept
     * after a seek: the target itself, or an earlier sample whose resampling phase matches that of
     * a decode from the start when the output rate differs.
     */
    private long restartIndex;

    /**
     * The output sample a seek starts at, in a decode from the start at the output rate.
     */
    private long outputTarget;

    /**
     * Whether the output after a seek is resampled, so that the restart point keeps the resampling
     * phase of a decode from the start.
     */
    private boolean resampledRestart;

    /**
     * The number of converted samples still to drop before queueing, after a seek that restarts
     * the resampler before the target.
     */
    private long outputSkip;

    /**
     * The samples produced while aligning, copied, in production order.
     */
    private final ArrayDeque<Object> held = new ArrayDeque<>();

    /**
     * The value of {@link #origin} and {@link #streamStart} when unknown.
     */
    static final long UNKNOWN = Long.MIN_VALUE;

    /**
     * The seek target that moves a demuxer to the start of every track, far before any packet.
     */
    private static final long CALIBRATION_TIME = -1_000_000_000_000L;

    /**
     * The largest number of packets of the track {@link #measure(Demuxer, AudioTrack, AudioStreamDecoderOptions)}
     * decodes.
     */
    static final int CALIBRATION_PACKETS = 64;

    /**
     * The number of samples per channel of the block that fills a gap with silence.
     */
    private static final int SILENCE_FRAMES = 4096;

    /**
     * Constructs a decoder.
     *
     * @param track   the track to decode
     * @param decoder the codec decoder of {@code track}, owned by this instance
     * @param decoderOptions the options {@code decoder} was created with
     * @param options the output rate, layout and sample format
     * @throws IllegalArgumentException if an exact sample format is combined with a conversion
     * @throws MediaException.Unsupported.Feature if the output is integer and the codec has no integer
     * output
     */
    private AudioStreamDecoder(AudioTrack track, AudioDecoder decoder, AudioDecoderOptions decoderOptions,
                               AudioStreamDecoderOptions options) throws MediaException.Unsupported.Feature {
        this.track = track;
        this.decoder = decoder;
        this.decoderOptions = decoderOptions;
        this.config = track.codecConfig().orElse(null);
        this.codecLayout = decoder.layout();
        this.declared = declaredAmbisonics(track, codecLayout);
        this.relabeled = declared == null ? null : streamOrder(declared, codecLayout, decoder.codedChannelOrder());
        this.outputRate = options.sampleRate().orElse(decoder.sampleRate());
        this.outputLayout = options.layout().orElse(options.sampleFormat() == SampleFormat.FLOAT && declared != null
                ? declared : relabel(codecLayout));
        this.mixing = options.mixing();
        this.customMatrix = mixing.matrix().isPresent();
        this.format = options.sampleFormat();
        if (format != SampleFormat.FLOAT) {
            if (outputRate != decoder.sampleRate() || !outputLayout.equals(relabel(decoder.layout()))) {
                throw new IllegalArgumentException(format + " output keeps the codec's " + decoder.sampleRate() + " Hz "
                        + relabel(decoder.layout()) + ", not " + outputRate + " Hz " + outputLayout);
            }
            requireIntegers(decoder);
        }
        this.queued = new OutputQueue(format, outputLayout.channels());
        this.outputBits = format == SampleFormat.INTEGER ? decoder.bitsPerSample() : 0;
        var decoderRate = decoder.sampleRate();
        var trackRate = track.sampleRate() > 0 ? track.sampleRate() : decoderRate;
        this.skipRemaining = Math.round((double) track.skipSamples() * decoderRate / trackRate);
        this.keepRemaining = track.duration() >= 0 && !track.durationStated()
                ? track.timeBase().rescale(track.duration(), Rational.timeBaseOf(decoderRate))
                : Long.MAX_VALUE;
        this.packetLimit = Long.MAX_VALUE;
        this.beyondLimit = beyondLimit(track, decoderRate);
        this.timeline = new PacketTimeline(tolerance(track, decoderRate),
                coarseTolerance(track, decoderRate), track.codec().isPcm());
    }

    /**
     * Returns the largest difference between a packet's timestamp and the end of the samples before it that the
     * {@linkplain AudioTrack#timestampPrecision() precision} of a track's timestamps explains: none when that is one
     * sample, as in an MP4 track whose timescale is its sampling rate, and otherwise the error of two timestamps each
     * truncated to a unit and rounded to a sample, under two units plus one sample.
     *
     * @param track the track whose timestamps place the packets
     * @param rate the codec's sampling rate
     * @return the tolerance in samples at {@code rate}
     */
    private static long tolerance(AudioTrack track, int rate) {
        var precision = track.timestampPrecision();
        var samplesPerUnit = (double) rate * precision.numerator() / precision.denominator();
        return samplesPerUnit == 1 ? 0 : (long) Math.ceil(2 * samplesPerUnit + 1) - 1;
    }

    /**
     * Returns the difference that timestamps of a millisecond's precision explain, two milliseconds and one sample,
     * which a file may hold whatever precision it states when it was copied from one that stores milliseconds.
     *
     * @param track the track whose timestamps place the packets
     * @param rate the codec's sampling rate
     * @return the tolerance in samples at {@code rate}, at least {@link #tolerance(AudioTrack, int)}
     */
    private static long coarseTolerance(AudioTrack track, int rate) {
        return Math.max(tolerance(track, rate), Math.ceilDiv(2L * rate, 1000) + 1);
    }

    /**
     * Returns the ambisonic layout a container declares for a codec whose channel order is known.
     *
     * @param track the track, whose layout the container declares
     * @param codec the codec's output layout
     * @return the track's ambisonic layout when the codec is PCM, FLAC, AAC, ALAC or Vorbis, its output has no
     * ambisonics and has as many channels, otherwise {@code null}
     */
    private static ChannelLayout declaredAmbisonics(AudioTrack track, ChannelLayout codec) {
        var known = track.codec().isPcm() || switch (track.codec()) {
            case FLAC, AAC, ALAC, VORBIS -> true;
            default -> false;
        };
        var layout = track.layout().orElse(null);
        return known && layout != null && layout.ambisonics().isPresent() && codec.ambisonics().isEmpty()
                && layout.channels() == codec.channels() ? layout : null;
    }

    /**
     * Returns the layout a codec's output channels carry when a container declares a layout for the stream's
     * channels.
     *
     * <p>The stream order is the codec's output order when the codec gives every channel a speaker, which for AAC,
     * ALAC and Vorbis is the WAVE order their decoders reorder the coded channels to, the order in which their
     * encoders take their input; otherwise, as for an AAC program configuration with channels of no position, it
     * is the coded order, and the codec's reordering is undone.
     *
     * @param declared the declared layout, in stream order
     * @param codec the codec's output layout, of as many channels
     * @param coded the coded channel of each output channel, from {@link AudioDecoder#codedChannelOrder()}
     * @return {@code declared}, or its channels in the codec's output order
     */
    static ChannelLayout streamOrder(ChannelLayout declared, ChannelLayout codec, int[] coded) {
        if (!codec.speakers().contains(Speaker.UNKNOWN) || !isReordering(coded, declared.channels())) {
            return declared;
        }
        var ambisonics = declared.ambisonics().orElseThrow();
        var componentOf = new int[declared.channels()];
        var next = 0;
        for (var channel = 0; channel < componentOf.length; channel++) {
            componentOf[channel] = declared.speakers().get(channel) == Speaker.UNKNOWN
                    ? ambisonics.components().get(next++) : -1;
        }
        var speakers = new ArrayList<Speaker>(coded.length);
        var components = new ArrayList<Integer>(ambisonics.channels());
        for (var source : coded) {
            speakers.add(declared.speakers().get(source));
            if (componentOf[source] >= 0) {
                components.add(componentOf[source]);
            }
        }
        return new ChannelLayout(speakers, Optional.of(new Ambisonics(ambisonics.normalization(), components)));
    }

    /**
     * Returns whether an order is a permutation of the channels other than the identity.
     *
     * @param order the coded channel of each output channel
     * @param channels the channel count
     * @return {@code true} for a valid order that moves a channel
     */
    private static boolean isReordering(int[] order, int channels) {
        if (order == null || order.length != channels) {
            return false;
        }
        var seen = new boolean[channels];
        var moves = false;
        for (var channel = 0; channel < channels; channel++) {
            var source = order[channel];
            if (source < 0 || source >= channels || seen[source]) {
                return false;
            }
            seen[source] = true;
            moves |= source != channel;
        }
        return moves;
    }

    /**
     * Returns the layout a codec block is mixed from: the container's ambisonic layout in place of a codec layout
     * of as many channels, in the codec's output order.
     *
     * @param layout the codec block's layout
     * @return the layout to mix from
     */
    private ChannelLayout relabel(ChannelLayout layout) {
        if (declared == null || layout.channels() != declared.channels() || layout.ambisonics().isPresent()) {
            return layout;
        }
        if (relabeled == declared) {
            return declared;
        }
        return layout.equals(codecLayout) ? relabeled : layout;
    }

    /**
     * Rejects a codec decoder without integer output when the output is integer.
     *
     * @param codec the codec decoder
     * @throws MediaException.Unsupported.Feature if the output is integer and the codec has no integer
     * output
     */
    private void requireIntegers(AudioDecoder codec) throws MediaException.Unsupported.Feature {
        if (format == SampleFormat.INTEGER && !codec.supportsIntegerOutput()) {
            throw new MediaException.Unsupported.Feature(track.codec().toString(),
                    track.codec() + " has no integer samples to output");
        }
    }

    /**
     * Creates a decoder for a track that keeps the codec's rate and layout, under the default
     * limits.
     *
     * @param track the track to decode
     * @return the decoder, which the caller closes
     * @throws NullPointerException       if {@code track} is {@code null}
     * @throws MediaException.Malformed   if the track's configuration is corrupt
     * @throws MediaException.Unsupported if the codec is not decodable
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static AudioStreamDecoder create(AudioTrack track) throws MediaException {
        return create(track, AudioStreamDecoderOptions.defaults());
    }

    /**
     * Creates a decoder for a track.
     *
     * @param track the track to decode
     * @param options the output rate, layout and sample format, the integrity check and the limits
     * the codec enforces
     * @return the decoder, which the caller closes
     * @throws NullPointerException if an argument is {@code null}
     * @throws IllegalArgumentException if the sample format is not {@link SampleFormat#FLOAT} and
     * the options ask for a rate or layout other than the codec's
     * @throws MediaException.Malformed if the track's configuration is corrupt
     * @throws MediaException.Unsupported if the codec is not decodable, or the sample format is
     * {@link SampleFormat#INTEGER} and the codec has no integer output
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static AudioStreamDecoder create(AudioTrack track, AudioStreamDecoderOptions options) throws MediaException {
        Objects.requireNonNull(track, "track");
        Objects.requireNonNull(options, "options");
        var decoderOptions = AudioDecoderOptions.builder().limits(options.limits())
                .verifyIntegrity(options.verifyIntegrity());
        var rate = options.sampleRate();
        if (rate.isPresent()) {
            decoderOptions.preferredSampleRate(rate.getAsInt());
        }
        var built = decoderOptions.build();
        var decoder = AudioDecoders.create(track, built);
        try {
            return new AudioStreamDecoder(track, decoder, built, options);
        } catch (Throwable exception) {
            decoder.close();
            throw exception;
        }
    }

    /**
     * Measures how the timestamps of a track map to the output of a decode from its start, so that
     * a decoder can later restart at any time of the track sample-accurately.
     *
     * <p>The demuxer is moved to the start of the track and the first
     * {@value #CALIBRATION_PACKETS} packets of the track are decoded with a decoder configured by
     * {@code options}. The timing records the timestamp of the track's first packet, the
     * {@link #origin()} of that decode, and whether every packet after the first producing one
     * agrees with that origin, which tells whether the timestamps place packets to the sample
     * ({@link Timing#isExact()}). The demuxer is left at an unspecified position: the caller seeks
     * it afterwards, to {@link Timing#seekMicros(long)}.
     *
     * @apiNote Use this when driving a {@link Demuxer} directly, for instance to decode several
     *          tracks of one file after a seek; {@link AudioReader#seek(long)} measures and
     *          restarts by itself. Measure once per track and reuse the timing for every later
     *          seek; pass the same {@code options} as the decoders that will use it, so that the
     *          codec runs at the same rate.
     *
     * @param demuxer the demuxer reading the track
     * @param track   the track, one of {@code demuxer}'s tracks
     * @param options the output rate, layout and limits of the decoders that will use the timing
     * @return the timing
     * @throws NullPointerException if an argument is {@code null}
     * @throws IllegalArgumentException if the demuxer has no track with the track's identifier
     * @throws UnsupportedOperationException if the demuxer cannot seek ({@link Demuxer#isSeekable()} is
     * {@code false})
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the container or too many consecutive packets are corrupt
     * @throws MediaException.Unsupported if the codec is not decodable
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static Timing measure(Demuxer demuxer, AudioTrack track, AudioStreamDecoderOptions options)
            throws IOException, MediaException, InterruptedException {
        return measure(demuxer, track, options, null);
    }

    /**
     * Measures a track as {@link #measure(Demuxer, AudioTrack, AudioStreamDecoderOptions)} does, recording the points
     * the decode of the first packets passes.
     *
     * @param demuxer the demuxer reading the track
     * @param track the track, one of {@code demuxer}'s tracks
     * @param options the output rate, layout and limits of the decoders that will use the timing
     * @param points the record to add the points to, or {@code null} for none
     * @return the timing
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled
     * @throws InterruptedException if the thread is interrupted
     */
    static Timing measure(Demuxer demuxer, AudioTrack track, AudioStreamDecoderOptions options, SeekPoints points)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(demuxer, "demuxer");
        Objects.requireNonNull(track, "track");
        Objects.requireNonNull(options, "options");
        if (demuxer.tracks().stream().noneMatch(candidate -> candidate.id() == track.id())) {
            throw new IllegalArgumentException("the demuxer has no track " + track.id());
        }
        demuxer.seek(CALIBRATION_TIME);
        var packets = new ArrayList<Packet>();
        var ended = false;
        while (packets.size() < CALIBRATION_PACKETS) {
            var packet = demuxer.read();
            if (packet == null) {
                ended = true;
                break;
            }
            if (packet.trackId() == track.id()) {
                packets.add(packet);
            }
        }
        return calibrate(track, options, packets, ended, points, rounded(demuxer));
    }

    /**
     * Returns whether a demuxer's container stores times rather than samples, so that a track's first packets agreeing
     * with their timestamps does not show that the later ones do: Matroska and WebM, and MPEG-TS and the presentations
     * of HLS and DASH, whose audio timestamps follow the samples within half a frame of the 90 kHz times while a read
     * goes on, and those times again after a seek.
     *
     * @param demuxer the demuxer reading the track
     * @return {@code true} for a container that rounds its timestamps
     */
    static boolean rounded(Demuxer demuxer) {
        return switch (demuxer.format()) {
            case MATROSKA, MPEG_TS, HLS, DASH -> true;
            default -> false;
        };
    }

    /**
     * Measures a track as {@link #measure(Demuxer, AudioTrack, AudioStreamDecoderOptions)} does from its first
     * packets, read already.
     *
     * @param track the audio track to decode
     * @param options the output rate, layout and limits of the decoders that will use the timing
     * @param packets the first {@value #CALIBRATION_PACKETS} packets of the track, or all of them
     * @param ended whether {@code packets} hold the whole track
     * @param points the record to add the points to, or {@code null} for none
     * @param rounded whether the container rounds its timestamps, so that seeks restart at points even when the first
     * packets agree with their timestamps
     * @return the timing
     * @throws MediaException if the content cannot be handled
     * @throws InterruptedException if the thread is interrupted
     */
    static Timing calibrate(AudioTrack track, AudioStreamDecoderOptions options, List<Packet> packets, boolean ended,
                            SeekPoints points, boolean rounded) throws MediaException, InterruptedException {
        var streamStart = UNKNOWN;
        var trackStart = UNKNOWN;
        try (var probe = create(track, options)) {
            var counter = PacketSamples.of(track, probe.codecRate());
            probe.recordInto(points != null ? points : new SeekPoints(Long.MAX_VALUE / 4), counter);
            for (var packet : packets) {
                if (streamStart == UNKNOWN) {
                    var timestamp = timestamp(packet);
                    streamStart = timestamp == Packet.NO_TIMESTAMP ? Long.MAX_VALUE : timestamp;
                }
                if (trackStart == UNKNOWN) {
                    trackStart = presentationStart(packet);
                }
                probe.decode(packet);
            }
            if (ended) {
                // the track ended: its last packet, which the decoder still holds, is checked against the origin
                // too, so that a short track's last rounded timestamp is not missed
                probe.finish();
            }
            if (streamStart == Long.MAX_VALUE) {
                streamStart = UNKNOWN;
            }
            var origin = probe.origin();
            var exact = streamStart != UNKNOWN && origin != UNKNOWN && probe.timestampsExact;
            var mode = streamStart != UNKNOWN && pointsApply(track, probe)
                    ? counter != null && counter.predictsRejection() && !probe.countMismatch() ? Timing.COUNTED
                    : Timing.DECODED : Timing.NONE;
            var rate = probe.codecRate();
            SeekPoints.Point start = null;
            if (!packets.isEmpty() && streamStart != UNKNOWN) {
                // the state before the track's first packet, where a check of the timestamps starts
                var first = packets.getFirst();
                start = new SeekPoints.Point(streamStart, first.data().length, SeekPoints.checksum(first), 0,
                        new PacketTimeline(tolerance(track, rate), coarseTolerance(track, rate),
                                track.codec().isPcm()), 0, rate, false);
            }
            return new Timing(track, streamStart, trackStart, origin, rate, exact, mode, rounded,
                    DecoderRestarts.converges(probe.decoder), start);
        }
    }

    /**
     * Returns whether a decoder restarted at a recorded point can continue exactly as a decode from the start of a
     * track: the codec is PCM, FLAC, ALAC, MP3, Vorbis or AAC Low Complexity without spectral band replication, and
     * the first packets kept its configuration. A decoder records points only while its codec's state is one a
     * restart reproduces ({@link DecoderRestarts}).
     *
     * @param track the audio track to decode
     * @param probe the decoder that decoded the first packets from the start
     * @return {@code true} when restarts at points are exact
     */
    private static boolean pointsApply(AudioTrack track, AudioStreamDecoder probe) {
        if (probe.config != null && !Arrays.equals(probe.config, track.codecConfig().orElse(null))) {
            return false;
        }
        return switch (track.codec()) {
            case MP3, VORBIS, FLAC, ALAC -> true;
            case AAC -> {
                var config = track.codecConfig().orElse(null);
                if (config == null) {
                    yield false;
                }
                AudioConfigs.AacConfig aac;
                try {
                    aac = AudioConfigs.parseAac(config);
                } catch (MediaException.Malformed exception) {
                    yield false;
                }
                yield aac.objectType() == 2 && !aac.sbr() && aac.sampleRate() == probe.codecRate();
            }
            default -> track.codec().isPcm() && PacketSamples.of(track, probe.codecRate()) != null;
        };
    }

    /**
     * Makes the output start at a presentation time, for a decoder that will receive packets
     * starting at a key frame at or before that time.
     *
     * <p>Times count from the start of the presentation, not from the first sample of the track, so a time before
     * that sample starts the output with it ({@link #startMicros()}).
     *
     * <p>The output is exactly the part of a decode from the start of the track that presents at
     * or after {@code micros}, provided the packets received reach back at least
     * {@link Timing#prerollMicros()} before it, as they do after
     * {@link Demuxer#seek(long) seeking} the demuxer to {@link Timing#seekMicros(long)}. When the
     * first packet is the track's first, the decoder behaves as at the start of the track and
     * drops the samples before {@code micros} on top of the encoder priming. Otherwise it holds
     * the samples of the first packet that produces any and aligns them with the second, whose
     * timestamp and the timing's origin give the index its first sample has in a decode from the
     * start; the codec's own priming after a reset (the Opus pre-skip, the silent first Vorbis
     * packet) and the timestamp convention of the container (Ogg, MP4 and Matroska stamp the
     * first Opus packet differently) are then accounted for by construction. The declared
     * duration is shortened by {@code micros}. The alignment is as precise as the timestamps, so
     * it is exact only when {@link Timing#isExact()} holds; otherwise
     * {@link Timing#seekMicros(long)} restarts at the track's first packet, where the samples
     * before {@code micros} are counted rather than placed by timestamps. When the timing's origin
     * is unknown, or a packet lacks timestamps, the first packet is assumed to start where its
     * timestamp says. When the output rate differs from the codec's, the resampler restarts at
     * the latest sample before {@code micros} (by at least its filter length) whose resampling
     * phase is that of a decode from the start, and the converted samples before {@code micros}
     * are dropped, so the converted output matches too.
     *
     * @param micros the presentation time in microseconds; a negative time means zero
     * @param timing the timing {@link #measure(Demuxer, AudioTrack, AudioStreamDecoderOptions) measured}
     *               for this decoder's track
     * @throws NullPointerException     if {@code timing} is {@code null}
     * @throws IllegalArgumentException if {@code timing} was measured for another track
     * @throws IllegalStateException    if a packet was already received
     */
    public void startAt(long micros, Timing timing) {
        Objects.requireNonNull(timing, "timing");
        if (timing.trackId != track.id()) {
            throw new IllegalArgumentException("timing of track " + timing.trackId + ", expected " + track.id());
        }
        if (pending != null || finishing || consecutiveFailures != 0) {
            throw new IllegalStateException("the stream already started");
        }
        this.startMicros = Math.max(0, micros);
        this.restarted = true;
        this.exact = false;
        this.streamStart = timing.streamStart == UNKNOWN ? Packet.NO_TIMESTAMP : timing.streamStart;
        var rate = decoder.sampleRate();
        this.origin = timing.origin == UNKNOWN || timing.originRate == rate ? timing.origin
                : Math.round((double) timing.origin * rate / timing.originRate);
        this.restartExact = timing.isExact();
        this.trackStart = timing.trackStart;
    }

    /**
     * Makes the output start at a presentation time, for a decoder that will receive packets starting a little before
     * the packet of a point recorded at or before that time; the output is then exactly that of a decode from the
     * start of the track. The packets before the point's packet are decoded and their output dropped, and from it on
     * the decoder continues in the point's state. When the point's packet decodes at another rate or lies after the
     * time, {@link #adoptFailed()} reports it and the output is unspecified.
     *
     * @param micros the presentation time in microseconds, at or after the point; a negative time means zero
     * @param timing the timing of this decoder's track
     * @param point the recorded state the decoder takes
     */
    void restartAt(long micros, Timing timing, SeekPoints.Point point) {
        startAt(micros, timing);
        adopting = point;
    }

    /**
     * Attaches the record of points the decoder adds to while it decodes as from the start of the track, and the
     * counter checked against the codec.
     *
     * @param points the record
     * @param counter the counter, or {@code null}
     */
    void recordInto(SeekPoints points, PacketSamples counter) {
        this.points = points;
        this.counter = counter;
    }

    /**
     * {@return whether the codec, in its current state, restarts converging within the pre-roll}
     */
    boolean converges() {
        return DecoderRestarts.converges(decoder);
    }

    /**
     * {@return whether the decoder decodes as from the start of the track: it received the track from its first
     * packet, or took the state of its point}
     */
    boolean isExact() {
        return exact;
    }

    /**
     * {@return whether the decoder still waits for the packet of its point}
     */
    boolean isAdopting() {
        return adopting != null;
    }

    /**
     * {@return whether the state of the point could not be taken}
     */
    boolean adoptFailed() {
        return adoptFailed;
    }

    /**
     * {@return whether a packet decoded to another number of samples than the counter predicted}
     */
    boolean countMismatch() {
        return countMismatch;
    }

    /**
     * {@return the number of samples at the codec rate that reached the output stage, silence included}
     */
    long position() {
        return position;
    }

    /**
     * Returns the state of a decode from the start before the packet it received last, with what a
     * {@link TimelineReplay} needs to go on checking the timestamps from there, when every packet so far started at
     * the output position and the sample count its timestamp puts it at.
     *
     * @return the point and what the replay carries, or {@code null}
     */
    TimestampCheck timestampCheck() {
        if (restarted || !timestampsExact || !positionsFollow || !placedOnce || origin == UNKNOWN || pending == null
                || begun || finishing) {
            return null;
        }
        var stamp = timestamp(pending);
        if (stamp == Packet.NO_TIMESTAMP) {
            return null;
        }
        var point = new SeekPoints.Point(stamp, pending.data().length, SeekPoints.checksum(pending), position,
                timeline.copy(), counter == null ? 0 : counter.state(), decoder.sampleRate(), false);
        return new TimestampCheck(point, new long[]{produced, 1, positionOffset, -origin});
    }

    /**
     * The state of a decode from the start before a packet, with what a replay carries to go on checking timestamps.
     *
     * @param point the state
     * @param carried the samples produced before the packet and the offsets of the first placed packet
     */
    record TimestampCheck(SeekPoints.Point point, long[] carried) {
    }

    /**
     * Returns the state of this decoder before the packet it received last, as a point a restarted decoder can take,
     * when the decoder decodes as from the start of the track and has not begun decoding that packet.
     *
     * @return the point, or {@code null}
     */
    SeekPoints.Point livePoint() {
        if (!exact || pending == null || begun || finishing || adopting != null || consecutiveFailures != 0
                || points == null || points.isClosed() || (fromReplay && !points.countsTrusted())
                || !Arrays.equals(config, track.codecConfig().orElse(null))
                || !DecoderRestarts.reproducible(decoder)) {
            return null;
        }
        var stamp = timestamp(pending);
        if (stamp == Packet.NO_TIMESTAMP || stamp <= maxStamp || !pending.keyframe()) {
            return null;
        }
        return new SeekPoints.Point(stamp, pending.data().length, SeekPoints.checksum(pending), position,
                timeline.copy(), counter == null ? 0 : counter.state(), decoder.sampleRate(), fromReplay);
    }

    /**
     * Returns the difference between a packet's timestamp, in samples at the codec rate, and the
     * index of its first output sample in a decode from the start of the track.
     *
     * @return the difference, or {@link #UNKNOWN} until two packets produced samples
     */
    long origin() {
        return origin;
    }

    /**
     * Returns the codec's sampling rate, in which {@link #origin()} counts.
     *
     * @return the rate in hertz
     */
    int codecRate() {
        return decoder.sampleRate();
    }

    /**
     * Returns the track being decoded.
     *
     * @return the track
     */
    public AudioTrack track() {
        return track;
    }

    /**
     * Returns the sampling rate of the output.
     *
     * @return the rate in hertz
     */
    public int sampleRate() {
        return outputRate;
    }

    /**
     * Returns the channel layout of the output.
     *
     * @return the layout
     */
    public ChannelLayout layout() {
        return outputLayout;
    }

    /**
     * {@return the representation of the output samples}
     */
    public SampleFormat sampleFormat() {
        return format;
    }

    /**
     * Returns the sample size of the samples {@link #readIntegers(int[][], int, int)} moves.
     *
     * @return the size in bits, from 1 to 32, or 0 when the output is not
     * {@link SampleFormat#INTEGER}, or before the first sample when the stream declares no size
     */
    public int bitsPerSample() {
        return outputBits;
    }

    /**
     * Returns the number of converted samples ready to be read.
     *
     * @return the number of samples per channel
     */
    public int available() {
        return queued.size();
    }

    /**
     * Returns whether {@link #finish()} ran and every sample was read.
     *
     * @return {@code true} at the end of the output
     */
    public boolean isDrained() {
        return finished && available() == 0;
    }

    /**
     * Receives the next packet of the track and decodes the packet received before it.
     *
     * @param packet the next packet, in decoding order
     * @throws NullPointerException     if {@code packet} is {@code null}
     * @throws IllegalArgumentException if the packet belongs to another track
     * @throws IllegalStateException    if {@link #finish()} ran
     * @throws MediaException.Malformed if {@value #MAX_CONSECUTIVE_FAILURES} consecutive packets are
     *                                  corrupt
     * @throws MediaException.LimitExceeded if the silence filling a gap before a packet needs more bytes
     *                                  than {@link AudioStreamDecoderOptions#limits()} allow
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public void decode(Packet packet) throws MediaException, InterruptedException {
        Objects.requireNonNull(packet, "packet");
        if (finishing) {
            throw new IllegalStateException("the stream is finished");
        }
        if (packet.trackId() != track.id()) {
            throw new IllegalArgumentException("packet of track " + packet.trackId() + ", expected " + track.id());
        }
        if (startMicros >= 0) {
            applyStart(packet);
        } else if (!restarted && trackStart == UNKNOWN) {
            trackStart = presentationStart(packet);
            if (trackStart != UNKNOWN) {
                outputStartMicros = track.timeBase().toMicros(trackStart);
                keepRemaining = afterStart(keepRemaining);
            }
        }
        if (pending != null) {
            decodeHeld(false);
        }
        pending = packet;
    }

    /**
     * Returns the presentation time of the first sample of a track whose first packet is given.
     *
     * @param packet a packet of a decode from the start
     * @return the time in the track's time base, zero for a packet that starts before zero, whose samples before zero
     * are priming, or {@link #UNKNOWN} when the packet presents nothing or has no timestamp
     */
    static long presentationStart(Packet packet) {
        var timestamp = timestamp(packet);
        return timestamp == Packet.NO_TIMESTAMP || packet.flags().contains(PacketFlag.DISCARD) ? UNKNOWN
                : Math.max(0, timestamp + packet.sideData().discardStart());
    }

    /**
     * Turns a number of samples counted from time zero into one counted from the first sample of the track.
     *
     * @param samples the number at the codec rate, or {@link Long#MAX_VALUE} for no bound
     * @return the number from the first sample on, non-negative
     */
    private long afterStart(long samples) {
        return samples == Long.MAX_VALUE || trackStart == UNKNOWN ? samples : Math.max(0, samples
                - track.timeBase().rescale(trackStart, Rational.timeBaseOf(decoder.sampleRate())));
    }

    /**
     * {@return the presentation time of the first sample of the output in microseconds, which is not zero when the
     * track starts late or the output {@linkplain #startAt(long, Timing) starts at a time}, or {@code -1} while the
     * decoder received no packet that presents samples at a known time}
     */
    public long startMicros() {
        return outputStartMicros;
    }

    /**
     * Converts the pending start time into the samples to drop before the first output sample,
     * given the first packet received after a seek.
     *
     * @param packet the first packet
     */
    private void applyStart(Packet packet) {
        var codecRate = decoder.sampleRate();
        var rate = Rational.timeBaseOf(codecRate);
        var target = afterStart(Rational.MICROSECONDS.rescale(startMicros, rate));
        outputStartMicros = trackStart == UNKNOWN ? startMicros
                : Math.max(startMicros, track.timeBase().toMicros(trackStart));
        restartIndex = target;
        if (codecRate != outputRate) {
            var outputBase = Rational.timeBaseOf(outputRate);
            outputTarget = Math.max(0, Rational.MICROSECONDS.rescale(startMicros, outputBase)
                    - (trackStart == UNKNOWN ? 0 : track.timeBase().rescale(trackStart, outputBase)));
            resampler = new Resampler(codecRate, outputRate, outputLayout.channels(), Resampler.Quality.STANDARD);
            resamplerInput = codecRate;
            resampledRestart = true;
            var period = resamplingPeriod();
            var lookBehind = Math.ceilDiv((long) resampler.delay() * period, outputPeriod()) + 1;
            var earliest = Math.floorDiv(outputTarget * period, outputPeriod()) - lookBehind;
            restartIndex = earliest <= 0 ? 0 : Math.floorDiv(earliest, period) * period;
            outputSkip = outputTarget - restartIndex / period * outputPeriod();
        }
        var timestamp = timestamp(packet);
        var priming = skipRemaining;
        if (adopting != null) {
            // the samples before the point are dropped with its packets, those after it until the target when it
            // arrives
            alignTarget = restartIndex + priming;
            skipRemaining = 0;
        } else if (timestamp != Packet.NO_TIMESTAMP && timestamp == streamStart) {
            skipRemaining = restartIndex + priming;
        } else if (timestamp != Packet.NO_TIMESTAMP && origin != UNKNOWN) {
            aligning = true;
            alignTarget = restartIndex + priming;
            alignTime = target + priming;
            skipRemaining = 0;
        } else {
            var start = timestamp == Packet.NO_TIMESTAMP ? restartIndex + priming
                    : afterStart(track.timeBase().rescale(timestamp, rate));
            skipRemaining = Math.max(0, restartIndex + priming - start);
        }
        if (keepRemaining != Long.MAX_VALUE) {
            keepRemaining = Math.max(0, afterStart(keepRemaining) - restartIndex);
        }
        startMicros = -1;
    }

    /**
     * Returns the number of codec-rate samples after which the resampling phase repeats: the
     * codec rate divided by its greatest common divisor with the output rate.
     *
     * @return the period in samples at the codec rate
     */
    private long resamplingPeriod() {
        var rate = decoder.sampleRate();
        return rate / gcd(rate, outputRate);
    }

    /**
     * Returns the number of output samples one {@link #resamplingPeriod()} of codec samples
     * converts to.
     *
     * @return the period in samples at the output rate
     */
    private long outputPeriod() {
        return outputRate / gcd(decoder.sampleRate(), outputRate);
    }

    /**
     * Returns the greatest common divisor of two positive integers.
     *
     * @param a the first integer
     * @param b the second integer
     * @return the divisor
     */
    private static int gcd(int a, int b) {
        while (b != 0) {
            var next = a % b;
            a = b;
            b = next;
        }
        return a;
    }

    /**
     * Returns the timestamp that places a packet: its presentation timestamp, or its decoding
     * timestamp when it has none.
     *
     * @param packet the packet to place
     * @return the timestamp, or {@link Packet#NO_TIMESTAMP}
     */
    private static long timestamp(Packet packet) {
        return PacketTimes.start(packet);
    }

    /**
     * Records that the packet being decoded produced its first samples, learning
     * {@link #origin} from the second producing packet of a decode from the start (and checking
     * it against every later one) and aligning the held samples after a seek.
     */
    private void packetProduced() throws MediaException.LimitExceeded {
        currentProduced = true;
        producingPackets++;
        var timestamp = timestamp(current);
        if (timestamp == Packet.NO_TIMESTAMP) {
            return;
        }
        var index = track.timeBase().rescale(timestamp, Rational.timeBaseOf(decoder.sampleRate()));
        if (!restarted && producingPackets >= 2) {
            if (origin == UNKNOWN) {
                origin = index - produced;
            } else if (index - produced != origin) {
                timestampsExact = false;
            }
        }
        if (aligning && producingPackets >= 2) {
            align(index - origin - produced);
        }
    }

    /**
     * Ends the alignment after a seek: drops the samples before the target and releases the held
     * samples, preceded by silence from the restart point when they start after the target, which
     * then falls in a gap between packets.
     *
     * @param shift the index, in a decode from the start of the track, of the first sample
     *              produced after the seek
     */
    private void align(long shift) throws MediaException.LimitExceeded {
        aligning = false;
        if (shift - alignTime > (restartExact ? timeline.tolerance() : timeline.coarseTolerance()) && !held.isEmpty()) {
            // nothing presents at the target, which falls in a gap that a decode from the start fills
            skipRemaining = 0;
            fillSilence(held.peekFirst(), shift - alignTarget);
            while (!held.isEmpty()) {
                trim(held.poll(), false);
            }
            return;
        }
        if (resampledRestart) {
            var priming = alignTarget - restartIndex;
            if (shift > alignTarget) {
                // the pre-roll did not reach the restart point: restart at the next sample in phase
                var period = resamplingPeriod();
                var later = Math.ceilDiv(Math.max(0, shift - priming), period) * period;
                if (keepRemaining != Long.MAX_VALUE) {
                    keepRemaining = Math.max(0, keepRemaining - (later - restartIndex));
                }
                restartIndex = later;
                alignTarget = later + priming;
                outputSkip = Math.max(0, outputTarget - later / period * outputPeriod());
            }
        }
        skipRemaining = Math.max(0, alignTarget - shift);
        while (!held.isEmpty()) {
            trim(held.poll(), false);
        }
    }

    /**
     * Decodes the last packet, trimmed to its declared duration, and drains the codec and the
     * resampler; later calls do nothing.
     *
     * @throws MediaException.Malformed if {@value #MAX_CONSECUTIVE_FAILURES} consecutive packets are
     * corrupt, or the stream fails the integrity check
     * {@link AudioStreamDecoderOptions#verifyIntegrity()} requested
     * @throws MediaException.LimitExceeded if the silence filling a gap before the last packet needs more
     * bytes than {@link AudioStreamDecoderOptions#limits()} allow
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public void finish() throws MediaException, InterruptedException {
        if (finished) {
            return;
        }
        finishing = true;
        var interrupted = false;
        try {
            if (pending != null) {
                decodeHeld(true);
            }
            settleCount();
            if (heldBack == 0 && (firstLasting < 0 || firstLasting <= packetProduced)) {
                packetLimit = Long.MAX_VALUE;
            }
            // otherwise what the codec held back belongs to the last packet, whose end it meets
            packetDiscarded = false;
            packetSkip = 0;
            current = null;
            drain();
        } catch (InterruptedException exception) {
            interrupted = true;
            throw exception;
        } finally {
            finished = !interrupted;
        }
        if (aligning) {
            align(heldStart);
        }
        if (!beyond.isEmpty()) {
            keepRemaining = beyondFrames;
            while (!beyond.isEmpty()) {
                trim(beyond.poll(), false);
            }
        }
        flushResampler();
    }

    /**
     * Returns how many samples behind the end a container tells may still be sound that the rounding of that end left
     * out, rather than padding; they are kept, as it is not shown that they are to be cut. That is two milliseconds
     * where the end is only {@linkplain AudioTrack#durationStated() stated}, and two units of the {@linkplain
     * AudioTrack#timestampPrecision() precision} where the container shows that it rounds its times. A FLAC or ALAC
     * packet holds no padding at all: a stated end leaves out none of it, and as its frames may last whole
     * milliseconds, which shows no rounding, two milliseconds are kept behind any other end. Where a packet tells
     * itself what to drop, that is exact.
     *
     * @param track the track to decode
     * @param rate the codec's sampling rate
     * @return the number of samples at {@code rate}, 0 for an end that is exact
     */
    private static long beyondLimit(AudioTrack track, int rate) {
        if (track.codec() == Codec.FLAC || track.codec() == Codec.ALAC) {
            return track.durationStated() ? Long.MAX_VALUE : coarseTolerance(track, rate);
        }
        if (track.durationStated()) {
            return coarseTolerance(track, rate);
        }
        return track.codec().isPcm() || track.timestampPrecision().toMicros(1) > track.timeBase().toMicros(1)
                ? tolerance(track, rate) : 0;
    }

    /**
     * Holds the samples behind a rounded end while they are so few that the rounding explains them; they are then part
     * of the track.
     *
     * @param buffer the decoded block
     * @param offset the index of the first sample behind the end
     * @param frames the number of samples behind it
     */
    private void holdBeyond(Object buffer, int offset, int frames) {
        if (beyondFrames < 0) {
            return;
        }
        beyondFrames += frames;
        if (beyondFrames > beyondLimit) {
            beyond.clear();
            beyondFrames = -1;
        } else {
            beyond.add(slice(buffer, offset, frames));
        }
    }

    /**
     * Moves up to {@code frames} converted samples into {@code planes}.
     *
     * @param planes the destination planes, one per output channel
     * @param offset the index of the first sample written in every plane
     * @param frames the largest number of samples per channel to move
     * @return the number of samples per channel moved
     * @throws IllegalStateException if the output is not {@link SampleFormat#FLOAT}
     */
    public int read(float[][] planes, int offset, int frames) {
        if (format != SampleFormat.FLOAT) {
            throw new IllegalStateException("the output is " + format + ", not FLOAT");
        }
        return queued.read(planes, offset, Math.min(frames, queued.size()));
    }

    /**
     * Moves up to {@code frames} integer samples, of {@link #bitsPerSample()} bits, into
     * {@code planes}.
     *
     * @param planes the destination planes, one per output channel
     * @param offset the index of the first sample written in every plane
     * @param frames the largest number of samples per channel to move, non-negative
     * @return the number of samples per channel moved
     * @throws NullPointerException if a plane is {@code null}
     * @throws IllegalArgumentException if the plane count differs from the layout's channel count
     * or {@code frames} is negative
     * @throws IllegalStateException if the output is not {@link SampleFormat#INTEGER}
     * @throws IndexOutOfBoundsException if a plane cannot hold the samples moved
     */
    public int readIntegers(int[][] planes, int offset, int frames) {
        if (format != SampleFormat.INTEGER) {
            throw new IllegalStateException("the output is " + format + ", not INTEGER");
        }
        Objects.requireNonNull(planes, "planes");
        var count = checkRead(planes.length, frames);
        for (var plane : planes) {
            Objects.checkFromIndexSize(offset, count, Objects.requireNonNull(plane, "plane").length);
        }
        return queued.read(planes, offset, count);
    }

    /**
     * Moves up to {@code frames} double samples into {@code planes}.
     *
     * @param planes the destination planes, one per output channel
     * @param offset the index of the first sample written in every plane
     * @param frames the largest number of samples per channel to move, non-negative
     * @return the number of samples per channel moved
     * @throws NullPointerException if a plane is {@code null}
     * @throws IllegalArgumentException if the plane count differs from the layout's channel count
     * or {@code frames} is negative
     * @throws IllegalStateException if the output is not {@link SampleFormat#DOUBLE}
     * @throws IndexOutOfBoundsException if a plane cannot hold the samples moved
     */
    public int readDoubles(double[][] planes, int offset, int frames) {
        if (format != SampleFormat.DOUBLE) {
            throw new IllegalStateException("the output is " + format + ", not DOUBLE");
        }
        Objects.requireNonNull(planes, "planes");
        var count = checkRead(planes.length, frames);
        for (var plane : planes) {
            Objects.checkFromIndexSize(offset, count, Objects.requireNonNull(plane, "plane").length);
        }
        return queued.read(planes, offset, count);
    }

    /**
     * Checks the arguments of an exact read.
     *
     * @param planes the number of planes passed
     * @param frames the largest number of samples asked for
     * @return the number of samples the read moves
     * @throws IllegalArgumentException if the plane count or the frame count is invalid
     */
    private int checkRead(int planes, int frames) {
        if (planes != outputLayout.channels()) {
            throw new IllegalArgumentException("expected " + outputLayout.channels() + " planes, got " + planes);
        }
        if (frames < 0) {
            throw new IllegalArgumentException("negative frame count " + frames);
        }
        return Math.min(frames, queued.size());
    }

    /**
     * Receives every block the codec has due: notes the first samples of each packet, for
     * {@link #origin()} and the alignment after a seek, then trims, mixes and resamples it.
     *
     * <p>Trimming applies, in order, the declared duration of the track's last packet, the
     * stream's leading priming, and the stream's declared duration.
     *
     * @throws MediaException.LimitExceeded if the silence filling a gap exceeds the byte limit; the codec's
     * remaining blocks are then dropped, so that it takes the next packet
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    private void receive() throws MediaException, InterruptedException {
        if (refused == null) {
            try {
                for (var block = pollCodec(); block != null; block = pollCodec()) {
                    produce(block, switch (block) {
                        case AudioBuffer floats -> floats.frames();
                        case IntegerAudioBuffer integers -> integers.frames();
                        case DoubleAudioBuffer doubles -> doubles.frames();
                        default -> throw new AssertionError();
                    });
                    trim(block, true);
                }
                return;
            } catch (MediaException.LimitExceeded exception) {
                refused = exception;
            }
        }
        try {
            while (pollCodec() != null) {
                // dropped
            }
        } catch (MediaException suppressed) {
            refused.addSuppressed(suppressed);
        }
        var exception = refused;
        refused = null;
        throw exception;
    }

    /**
     * Tells the codec of the end of its packets and consumes what it still holds. An interrupted call goes on when it
     * is made again.
     */
    private void drain() throws MediaException, InterruptedException {
        if (!draining) {
            decoder.finish();
            draining = true;
        }
        receive();
        draining = false;
    }

    /**
     * Polls the codec in its output form for {@link #format}.
     *
     * @return the next {@link AudioBuffer}, {@link IntegerAudioBuffer} or {@link DoubleAudioBuffer}, valid until the
     * next call on the codec, or {@code null} when none is due
     */
    private Object pollCodec() throws MediaException, InterruptedException {
        return switch (format) {
            case FLOAT -> decoder.poll();
            case INTEGER -> decoder.pollIntegers();
            case DOUBLE -> decoder.supportsDoubleOutput() ? decoder.pollDoubles() : widen(decoder.poll());
        };
    }

    /**
     * Decodes {@link #pending}. An interrupted call goes on when it is made again.
     *
     * @param last whether it is the track's last packet, whose declared duration trims it
     */
    private void decodeHeld(boolean last) throws MediaException, InterruptedException {
        var interrupted = false;
        try {
            if (!begun) {
                begin(last);
                begun = true;
            }
            if (!taken) {
                decoder.decode(pending);
                taken = true;
            }
            receive();
            consecutiveFailures = 0;
        } catch (InterruptedException exception) {
            interrupted = true;
            throw exception;
        } catch (MediaException.Malformed exception) {
            currentRejected = begun;
            // a failure before the codec is asked to decode is not one of the packet's data
            if (!begun || ++consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                throw begun ? new MediaException.Malformed(consecutiveFailures + " consecutive corrupt audio packets",
                        exception) : exception;
            }
        } finally {
            if (!interrupted) {
                pending = null;
                begun = false;
                taken = false;
            }
        }
    }

    /**
     * Sets up the trimming of {@link #pending}, after the codec was replaced if the packet brings a new configuration.
     */
    private void begin(boolean last) throws MediaException, InterruptedException {
        var packet = pending;
        settleCount();
        ConfigChanges.rejectSwitch(packet);
        var newConfig = packet.sideData().newCodecConfig().orElse(null);
        var reconfiguring = newConfig != null && !Arrays.equals(newConfig, config);
        var stamp = timestamp(packet);
        var warming = false;
        if (adopting != null) {
            if (!reconfiguring && adopting.matches(packet, stamp)) {
                adopt();
            } else if (stamp != Packet.NO_TIMESTAMP && stamp >= adopting.timestamp()) {
                // every packet before the point's has an earlier timestamp: the point's was missed
                adopting = null;
                adoptFailed = true;
            } else {
                warming = true;
                warmed(packet);
            }
        }
        if (exact && !reconfiguring && !warming) {
            record(packet, stamp, last);
        }
        if (reconfiguring) {
            if (points != null) {
                points.close();
            }
            reconfigure(newConfig);
        }
        var sideData = packet.sideData();
        var codecRate = Rational.timeBaseOf(decoder.sampleRate());
        packetLimit = (last && packet.duration() > 0) || (sideData.discardEnd() > 0 && packet.duration() >= 0)
                ? track.timeBase().rescale(packet.duration(), codecRate) + (last ? heldBack : 0)
                : Long.MAX_VALUE;
        packetDiscarded = packet.flags().contains(PacketFlag.DISCARD);
        packetSkip = sideData.discardStart() > 0 ? track.timeBase().rescale(sideData.discardStart(), codecRate) : 0;
        if (firstLasting >= 0) {
            // what a decoder that looks ahead holds back of its first packet comes when the stream ends: it is no pause
            heldBack = Math.max(0, firstLasting - packetProduced);
            timeline.presented(heldBack);
            firstLasting = -1;
        }
        packetProduced = 0;
        current = packet;
        currentProduced = false;
        currentRejected = false;
        if (warming) {
            // a packet before the point only primes the codec
            packetDiscarded = true;
        } else if (exact && counter != null && !reconfiguring && points != null && !points.isClosed()) {
            expected = counter.count(packet);
            expecting = true;
        }
    }

    /**
     * Offers the state before a packet to {@link #points} when a restart can find the packet again, and keeps the
     * largest timestamp.
     *
     * @param packet the packet the state comes before
     * @param stamp its timestamp, or {@link Packet#NO_TIMESTAMP}
     * @param last whether it is the track's last packet
     */
    private void record(Packet packet, long stamp, boolean last) {
        if (stamp == Packet.NO_TIMESTAMP) {
            return;
        }
        if (points != null && !last && stamp > maxStamp && packet.keyframe() && consecutiveFailures == 0) {
            if (DecoderRestarts.reproducible(decoder)) {
                points.offer(packet, stamp, position, timeline, counter == null ? 0 : counter.state(),
                        decoder.sampleRate(), fromReplay);
            } else {
                // the codec's state now reaches back to where it started, which no restart reproduces
                points.close();
            }
        }
        maxStamp = Math.max(maxStamp, stamp);
    }

    /**
     * Checks the samples the packet decoded last produced against the prediction of {@link #counter}, and records
     * how far the exact output reached.
     */
    private void settleCount() {
        if (!expecting) {
            return;
        }
        expecting = false;
        var actual = currentRejected ? (packetProduced == 0 ? PacketSamples.REJECTED : PacketSamples.UNKNOWN)
                : packetProduced;
        var unpredicted = actual == PacketSamples.REJECTED && !counter.predictsRejection();
        if (expected != PacketSamples.UNKNOWN && actual != expected && !unpredicted) {
            countMismatch = true;
            exact = false;
            points.distrustCounts();
        }
    }

    /**
     * Counts a packet decoded before the point's, which primes the codec.
     *
     * @param packet the packet decoded to prime the codec
     */
    private void warmed(Packet packet) {
        warmupPackets++;
        if (track.codec() == Codec.MP3) {
            // a frame decodes whole once the main data before it covers the furthest its bit reservoir reaches back
            var frames = PacketSamples.mp3Frames(packet.data());
            if (warmupMainData >= PacketSamples.MP3_RESERVOIR) {
                warmupWholeFrames += frames;
            }
            warmupMainData += PacketSamples.mp3MainData(packet.data());
        }
    }

    /**
     * Takes the state of {@link #adopting}, whose packet arrived: from it on the decoder continues as a decode from
     * the start of the track does. Unless the point is at the track's first packet, the codec must have decoded a
     * packet before it, and for MP3 two frames whose bit reservoir was whole, so that the overlap and the synthesis
     * filterbank carry what they carry in that decode.
     */
    private void adopt() {
        var point = adopting;
        adopting = null;
        // the track's first packet needs none: a decode from the start begins there too
        var first = warmupPackets == 0 && point.timestamp() == streamStart && point.position() == 0;
        var primed = first || warmupPackets > 0 && (track.codec() != Codec.MP3 || warmupWholeFrames >= 2);
        if (!primed || decoder.sampleRate() != point.rate() || alignTarget < point.position()
                || !DecoderRestarts.reproducible(decoder)) {
            adoptFailed = true;
            return;
        }
        timeline.copyFrom(point.timeline());
        position = point.position();
        if (counter != null) {
            counter.restore(point.counter());
        }
        maxStamp = point.timestamp() - 1;
        fromReplay = point.replayed();
        consecutiveFailures = 0;
        skipRemaining = alignTarget - point.position();
        exact = true;
    }

    /**
     * Drains the codec and replaces it with one created from a new codec configuration, keeping
     * the remaining priming and duration counts in step with a change of sampling rate and starting
     * the timeline that gaps are measured on afresh. When the new codec cannot be created, the one in
     * use goes on.
     *
     * @param newConfig the configuration of the packets from the one being decoded on
     * @throws MediaException.Malformed if the configuration is corrupt
     * @throws MediaException.Unsupported if the codec cannot be created for the configuration, or
     * has no integer output when the output is integer
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    private void reconfigure(byte[] newConfig) throws MediaException, InterruptedException {
        if (successor == null) {
            successor = successor(newConfig);
            packetLimit = Long.MAX_VALUE;
            packetDiscarded = false;
            packetSkip = 0;
            current = null;
        }
        var interrupted = false;
        try {
            drain();
        } catch (InterruptedException exception) {
            interrupted = true;
            throw exception;
        } finally {
            if (!interrupted) {
                var replacement = successor;
                successor = null;
                draining = false;
                replace(replacement, newConfig);
            }
        }
    }

    private AudioDecoder successor(byte[] newConfig) throws MediaException {
        var builder = track.toBuilder().codecConfig(newConfig);
        if (track.codec() == Codec.AAC) {
            try {
                var aac = AudioConfigs.parseAac(newConfig);
                builder.sampleRate(aac.outputRate());
                if (aac.layout() != null) {
                    builder.layout(aac.layout());
                } else if (aac.channels() > 0) {
                    builder.layout(ChannelLayout.defaultFor(aac.channels()));
                }
            } catch (MediaException.Malformed ignored) {
                // the codec rejects the configuration itself
            }
        }
        var replacement = AudioDecoders.create(builder.build(), decoderOptions);
        try {
            requireIntegers(replacement);
        } catch (Throwable exception) {
            replacement.close();
            throw exception;
        }
        return replacement;
    }

    /**
     * Replaces the codec, whether it drained or failed to.
     *
     * @param replacement the codec to go on with
     * @param newConfig its configuration
     */
    private void replace(AudioDecoder replacement, byte[] newConfig) {
        var oldRate = decoder.sampleRate();
        decoder.close();
        decoder = replacement;
        config = newConfig;
        var newRate = decoder.sampleRate();
        timeline.restart(tolerance(track, newRate), coarseTolerance(track, newRate));
        unheard = true;
        heldBack = 0;
        if (newRate != oldRate) {
            timestampsExact = false;
            skipRemaining = Math.round((double) skipRemaining * newRate / oldRate);
            if (keepRemaining != Long.MAX_VALUE) {
                keepRemaining = Math.round((double) keepRemaining * newRate / oldRate);
            }
        }
    }

    /**
     * Widens a float block of a codec without double output to doubles.
     *
     * @param buffer the decoded block, or {@code null}
     * @return the recycled block holding the samples as doubles, or {@code null} for {@code null}
     */
    private DoubleAudioBuffer widen(AudioBuffer buffer) {
        if (buffer == null) {
            return null;
        }
        var frames = buffer.frames();
        if (widened == null || widened.capacity() < frames || widened.sampleRate() != buffer.sampleRate()
                || !widened.layout().equals(buffer.layout())) {
            widened = new DoubleAudioBuffer(buffer.layout(), buffer.sampleRate(), Math.max(frames, 1));
        }
        for (var channel = 0; channel < buffer.channels(); channel++) {
            var source = buffer.plane(channel);
            var target = widened.plane(channel);
            for (var i = 0; i < frames; i++) {
                target[i] = source[i];
            }
        }
        widened.setFrames(frames);
        return widened;
    }

    /**
     * Notes the first samples of each packet, for {@link #origin()} and the alignment after a seek,
     * and counts the samples the codec produced. Before the first samples of a packet that presents
     * any, the gap between its timestamp and the end of the samples the packet before it presented is
     * filled with silence.
     *
     * @param buffer the decoded block, whose form the silence takes
     * @param frames the number of samples per channel of {@code buffer}
     * @throws MediaException.LimitExceeded if the silence filling a gap exceeds the byte limit
     */
    private void produce(Object buffer, int frames) throws MediaException.LimitExceeded {
        if (current != null && !currentProduced && frames > 0) {
            if (!packetDiscarded) {
                present(buffer, frames);
            }
            if (aligning && producingPackets == 0) {
                var timestamp = timestamp(current);
                heldStart = timestamp == Packet.NO_TIMESTAMP || origin == UNKNOWN ? alignTarget
                        : track.timeBase().rescale(timestamp, Rational.timeBaseOf(decoder.sampleRate())) - origin;
            }
            packetProduced();
        }
        produced += frames;
    }

    /**
     * Places the packet being decoded, which presents samples, on the track's timeline through {@link #timeline},
     * filling the gap before it with silence.
     *
     * @param buffer the packet's first decoded block, whose form the silence takes
     * @param frames the number of samples per channel of {@code buffer}
     * @throws MediaException.LimitExceeded if the silence exceeds the byte limit
     */
    private void present(Object buffer, int frames) throws MediaException.LimitExceeded {
        var timestamp = timestamp(current);
        var index = timestamp == Packet.NO_TIMESTAMP ? PacketTimeline.UNKNOWN
                : track.timeBase().rescale(timestamp, Rational.timeBaseOf(decoder.sampleRate()));
        var fill = timeline.place(index, packetSkip);
        if (fill > 0) {
            fillSilence(buffer, fill);
        }
        if (producingPackets == 0 && track.codec() == Codec.OPUS) {
            // the decoder drops the pre-skip from the samples the packet lasts
            timeline.presented(Math.max(0, AudioConfigs.opusPacketSamples(current.data())
                    * (long) decoder.sampleRate() / 48_000 - frames));
        } else if (unheard) {
            firstLasting = PacketSamples.lasting(track, decoder.sampleRate(), current);
        }
        unheard = false;
        if (!restarted && index != PacketTimeline.UNKNOWN) {
            var offset = position - index - packetSkip;
            if (!placedOnce) {
                placedOnce = true;
                positionOffset = offset;
            } else if (offset != positionOffset) {
                positionsFollow = false;
            }
        }
    }

    /**
     * Inserts silence in the output, as if the codec had produced it before the block being received.
     *
     * <p>The samples the trimming drops anyway (the rest of the declared duration exhausted) are only
     * counted. The rest goes through {@link #trim(Object, boolean)} in blocks of {@value #SILENCE_FRAMES}
     * samples, so it is held while aligning after a seek and dropped while the priming or the samples
     * before a seek target are skipped; what stays silent once converted is queued as its length.
     *
     * @param like a decoded block whose form, rate and layout the silence takes
     * @param frames the number of samples per channel at the codec rate
     * @throws MediaException.LimitExceeded if the silence the output queues exceeds the byte limit
     */
    private void fillSilence(Object like, long frames) throws MediaException.LimitExceeded {
        var queuedFrames = aligning || keepRemaining == Long.MAX_VALUE ? frames
                : Math.min(frames, Math.max(0, skipRemaining) + keepRemaining);
        var outputFrames = (double) queuedFrames * outputRate / decoder.sampleRate();
        var bytes = outputFrames * outputLayout.channels() * (format == SampleFormat.DOUBLE ? Double.BYTES : Float.BYTES);
        var limit = decoderOptions.limits().maxBytes();
        if (bytes > limit) {
            throw new MediaException.LimitExceeded(MediaException.LimitExceeded.Limit.BYTES, (long) Math.ceil(bytes),
                    limit, "a gap of " + frames + " samples between audio packets needs "
                    + (long) bytes + " bytes of silence, above the limit of " + limit);
        }
        var block = silentBlock(like);
        silencing = true;
        try {
            for (var remaining = queuedFrames; remaining > 0; ) {
                var count = (int) Math.min(remaining, SILENCE_FRAMES);
                switch (block) {
                    case AudioBuffer silent -> silent.setFrames(count);
                    case IntegerAudioBuffer silent -> silent.setFrames(count);
                    case DoubleAudioBuffer silent -> silent.setFrames(count);
                    default -> throw new IllegalStateException("not a sample block: " + block);
                }
                trim(block, false);
                remaining -= count;
            }
        } finally {
            silencing = false;
        }
        produced += frames;
        position += frames;
    }

    /**
     * Returns a silent block of {@value #SILENCE_FRAMES} samples in the form, rate and layout of a decoded
     * block, reusing the previous one when it matches.
     *
     * @param like the decoded block
     * @return the silent block, which no consumer writes
     */
    private Object silentBlock(Object like) {
        switch (like) {
            case AudioBuffer block -> {
                if (!(silence instanceof AudioBuffer silent && silent.sampleRate() == block.sampleRate()
                        && silent.layout().equals(block.layout()))) {
                    silence = new AudioBuffer(block.layout(), block.sampleRate(), SILENCE_FRAMES);
                }
            }
            case IntegerAudioBuffer block -> {
                if (!(silence instanceof IntegerAudioBuffer silent && silent.sampleRate() == block.sampleRate()
                        && silent.layout().equals(block.layout()) && silent.bitsPerSample() == block.bitsPerSample())) {
                    silence = new IntegerAudioBuffer(block.layout(), block.sampleRate(), block.bitsPerSample(),
                            SILENCE_FRAMES);
                }
            }
            case DoubleAudioBuffer block -> {
                if (!(silence instanceof DoubleAudioBuffer silent && silent.sampleRate() == block.sampleRate()
                        && silent.layout().equals(block.layout()))) {
                    silence = new DoubleAudioBuffer(block.layout(), block.sampleRate(), SILENCE_FRAMES);
                }
            }
            default -> throw new IllegalStateException("not a sample block: " + like);
        }
        return silence;
    }

    /**
     * Trims, mixes and resamples one decoded block into the queue, or holds a copy of it while
     * the output after a seek is not aligned yet.
     *
     * <p>A block straight from the codec is first cut to the part of its packet's output that the
     * packet presents: none for a discarded packet, then after the packet's discard start and up
     * to the packet's declared duration where that limits it.
     *
     * @param buffer the decoded {@link AudioBuffer}, {@link IntegerAudioBuffer} or
     * {@link DoubleAudioBuffer}, valid only during the call unless held
     * @param decoded whether the block comes straight from the codec, so that its packet's
     * discards and declared duration apply to it
     */
    private void trim(Object buffer, boolean decoded) {
        // the declared end of the last packet is rounded as that of the track is, unless the packet says what to
        // discard
        var rounded = decoded && finishing && beyondLimit > 0 && packetLimit != Long.MAX_VALUE && !packetDiscarded
                && current != null && current.sideData().discardEnd() == 0;
        var kept = rounded ? (int) Math.clamp(packetLimit - packetProduced, 0, frames(buffer)) : 0;
        keep(buffer, decoded);
        if (rounded && kept < frames(buffer)) {
            holdBeyond(buffer, kept, frames(buffer) - kept);
        }
    }

    private static int frames(Object buffer) {
        return switch (buffer) {
            case AudioBuffer block -> block.frames();
            case IntegerAudioBuffer block -> block.frames();
            case DoubleAudioBuffer block -> block.frames();
            default -> throw new IllegalStateException("not a sample block: " + buffer);
        };
    }

    /**
     * Trims, mixes and resamples a block as {@link #trim(Object, boolean)} does, without the samples behind the end of
     * the last packet.
     *
     * @param buffer the block
     * @param decoded whether the block comes straight from the codec
     */
    private void keep(Object buffer, boolean decoded) {
        var offset = 0;
        var frames = frames(buffer);
        if (decoded) {
            var before = packetProduced;
            packetProduced += frames;
            if (packetLimit != Long.MAX_VALUE) {
                frames = (int) Math.min(frames, Math.max(0, packetLimit - before));
            }
            if (packetDiscarded) {
                return;
            }
            if (packetSkip > before) {
                var skipped = (int) Math.min(frames, packetSkip - before);
                offset = skipped;
                frames -= skipped;
            }
            if (frames <= 0) {
                return;
            }
            timeline.presented(frames);
            position += frames;
        }
        if (aligning) {
            held.add(slice(buffer, offset, frames));
            return;
        }
        if (skipRemaining > 0) {
            var skipped = (int) Math.min(skipRemaining, frames);
            skipRemaining -= skipped;
            offset += skipped;
            frames -= skipped;
        }
        if (frames > keepRemaining) {
            holdBeyond(buffer, offset + (int) keepRemaining, frames - (int) keepRemaining);
            frames = (int) keepRemaining;
        }
        if (frames <= 0) {
            return;
        }
        keepRemaining -= frames;
        switch (buffer) {
            case AudioBuffer block -> resample(mix(block, offset, frames), block.sampleRate(), frames);
            case IntegerAudioBuffer block -> {
                if (converts(block.sampleRate(), relabel(block.layout()))) {
                    convert(relabel(block.layout()), block.sampleRate(), block.planes(), block.bitsPerSample(), offset,
                            frames);
                } else {
                    flushResampler();
                    queueIntegers(block, offset, frames);
                }
            }
            case DoubleAudioBuffer block -> {
                if (converts(block.sampleRate(), relabel(block.layout()))) {
                    convert(relabel(block.layout()), block.sampleRate(), block.planes(), 0, offset, frames);
                } else {
                    flushResampler();
                    put(block.planes(), offset, frames);
                }
            }
            default -> throw new IllegalStateException("not a sample block: " + buffer);
        }
    }

    /**
     * Returns whether an exact block needs the float conversion: its rate or layout differs from
     * the output's.
     *
     * @param rate the block's sampling rate
     * @param layout the block's channel layout
     * @return {@code true} when the block is converted
     */
    private boolean converts(int rate, ChannelLayout layout) {
        return rate != outputRate || !layout.equals(outputLayout);
    }

    /**
     * Converts a slice of an exact block whose rate or layout differs from the output's through
     * the float path, which queues it quantized.
     *
     * @param layout the block's layout
     * @param rate the block's rate
     * @param planes the block's {@code int[]} or {@code double[]} planes
     * @param bits the sample size of integer planes, unused for doubles
     * @param offset the index of the first sample of the slice
     * @param frames the number of samples in the slice
     */
    private void convert(ChannelLayout layout, int rate, Object[] planes, int bits, int offset, int frames) {
        if (narrowed == null || narrowed.capacity() < frames || narrowed.sampleRate() != rate
                || !narrowed.layout().equals(layout)) {
            narrowed = new AudioBuffer(layout, rate, Math.max(frames, 1));
        }
        var scale = Math.scalb(1.0, 1 - bits);
        for (var channel = 0; channel < planes.length; channel++) {
            var target = narrowed.plane(channel);
            if (planes[channel] instanceof int[] source) {
                for (var i = 0; i < frames; i++) {
                    target[i] = (float) (source[offset + i] * scale);
                }
            } else {
                var source = (double[]) planes[channel];
                for (var i = 0; i < frames; i++) {
                    target[i] = (float) source[offset + i];
                }
            }
        }
        narrowed.setFrames(frames);
        resample(mix(narrowed, 0, frames), rate, frames);
    }

    /**
     * Copies a slice of a decoded block into a new block of the same kind.
     *
     * @param buffer the decoded block
     * @param offset the index of the first sample of the slice
     * @param frames the number of samples in the slice
     * @return the copy, whose planes hold the slice from index zero
     */
    private static Object slice(Object buffer, int offset, int frames) {
        switch (buffer) {
            case AudioBuffer block -> {
                var copy = new AudioBuffer(block.layout(), block.sampleRate(), Math.max(1, frames));
                for (var channel = 0; channel < copy.channels(); channel++) {
                    System.arraycopy(block.plane(channel), offset, copy.plane(channel), 0, frames);
                }
                copy.setFrames(frames);
                return copy;
            }
            case IntegerAudioBuffer block -> {
                var copy = new IntegerAudioBuffer(block.layout(), block.sampleRate(), block.bitsPerSample(),
                        Math.max(1, frames));
                for (var channel = 0; channel < copy.channels(); channel++) {
                    System.arraycopy(block.plane(channel), offset, copy.plane(channel), 0, frames);
                }
                copy.setFrames(frames);
                return copy;
            }
            case DoubleAudioBuffer block -> {
                var copy = new DoubleAudioBuffer(block.layout(), block.sampleRate(), Math.max(1, frames));
                for (var channel = 0; channel < copy.channels(); channel++) {
                    System.arraycopy(block.plane(channel), offset, copy.plane(channel), 0, frames);
                }
                copy.setFrames(frames);
                return copy;
            }
            default -> throw new IllegalStateException("not a sample block: " + buffer);
        }
    }

    /**
     * Queues a slice of an integer block at the output's sample size.
     *
     * @param block the decoded block
     * @param offset the index of the first sample of the slice
     * @param frames the number of samples in the slice
     */
    private void queueIntegers(IntegerAudioBuffer block, int offset, int frames) {
        var bits = block.bitsPerSample();
        if (outputBits == 0) {
            outputBits = bits;
        }
        if (bits == outputBits) {
            put(block.planes(), offset, frames);
            return;
        }
        var channels = block.channels();
        if (rescaled == null || rescaled[0].length < frames) {
            rescaled = new int[channels][frames];
        }
        for (var channel = 0; channel < channels; channel++) {
            var source = block.plane(channel);
            var target = rescaled[channel];
            if (bits < outputBits) {
                var shift = outputBits - bits;
                for (var i = 0; i < frames; i++) {
                    target[i] = source[offset + i] << shift;
                }
            } else {
                var shift = bits - outputBits;
                var half = 1L << (shift - 1);
                var max = (1L << (outputBits - 1)) - 1;
                for (var i = 0; i < frames; i++) {
                    target[i] = (int) Math.min((source[offset + i] + half) >> shift, max);
                }
            }
        }
        put(rescaled, 0, frames);
    }

    /**
     * Converts a slice of a decoded block to {@link #outputLayout}.
     *
     * @param buffer the decoded block
     * @param offset the index of the first sample of the slice
     * @param frames the number of samples in the slice
     * @return planes in the output layout holding the slice from index zero
     */
    private float[][] mix(AudioBuffer buffer, int offset, int frames) {
        var input = buffer.planes();
        if (offset != 0) {
            var shifted = new float[input.length][];
            for (var channel = 0; channel < input.length; channel++) {
                shifted[channel] = Arrays.copyOfRange(input[channel], offset, offset + frames);
            }
            input = shifted;
        }
        var layout = relabel(buffer.layout());
        if (layout.equals(outputLayout) && !customMatrix) {
            return input;
        }
        if (mixer == null || !layout.equals(mixerInput)) {
            mixer = new ChannelMixer(layout, outputLayout, mixing);
            mixerInput = layout;
        }
        if (mixed == null || mixed[0].length < frames) {
            mixed = new float[outputLayout.channels()][frames];
        }
        mixer.process(input, mixed, frames);
        return mixed;
    }

    /**
     * Converts mixed samples to {@link #outputRate} and queues them.
     *
     * @param planes the samples in the output layout, from index zero
     * @param rate   their sampling rate
     * @param frames the number of samples
     */
    private void resample(float[][] planes, int rate, int frames) {
        if (rate == outputRate && resampler == null) {
            queue(planes, frames);
            return;
        }
        if (resampler == null || rate != resamplerInput) {
            flushResampler();
            resampler = new Resampler(rate, outputRate, outputLayout.channels(), Resampler.Quality.STANDARD);
            resamplerInput = rate;
        }
        var capacity = resampler.maxOutputFrames(frames);
        if (resampled == null || resampled[0].length < capacity) {
            resampled = new float[outputLayout.channels()][capacity];
        }
        var produced = resampler.process(planes, frames, resampled, 0);
        queue(resampled, produced);
    }

    /**
     * Queues converted samples, first dropping those still due before the start after a seek.
     *
     * @param planes the samples, from index zero
     * @param frames the number of samples
     */
    private void queue(float[][] planes, int frames) {
        var offset = 0;
        if (outputSkip > 0) {
            offset = (int) Math.min(outputSkip, frames);
            outputSkip -= offset;
        }
        if (offset >= frames) {
            return;
        }
        if (format == SampleFormat.FLOAT) {
            put(planes, offset, frames - offset);
            return;
        }
        var count = frames - offset;
        if (quantized == null || Array.getLength(quantized[0]) < count) {
            quantized = new Object[planes.length];
            for (var channel = 0; channel < planes.length; channel++) {
                quantized[channel] = format == SampleFormat.INTEGER ? new int[count] : new double[count];
            }
        }
        if (format == SampleFormat.INTEGER) {
            if (outputBits == 0) {
                outputBits = 32;
            }
            var scale = Math.scalb(1.0, outputBits - 1);
            var max = (1L << (outputBits - 1)) - 1;
            for (var channel = 0; channel < planes.length; channel++) {
                var source = planes[channel];
                var target = (int[]) quantized[channel];
                for (var i = 0; i < count; i++) {
                    target[i] = (int) Math.clamp(Math.round(source[offset + i] * scale), -max - 1, max);
                }
            }
        } else {
            for (var channel = 0; channel < planes.length; channel++) {
                var source = planes[channel];
                var target = (double[]) quantized[channel];
                for (var i = 0; i < count; i++) {
                    target[i] = source[offset + i];
                }
            }
        }
        put(quantized, 0, count);
    }

    /**
     * Queues converted samples, as a length when they are silence filling a gap.
     *
     * @param planes the samples, one plane per output channel
     * @param offset the index of the first sample
     * @param frames the number of samples
     */
    private void put(Object planes, int offset, int frames) {
        if (silencing && queued.silent(planes, offset, frames)) {
            queued.writeSilence(frames);
        } else {
            queued.write(planes, offset, frames);
        }
    }

    /**
     * Drains the resampler's withheld samples into the queue and discards it.
     */
    private void flushResampler() {
        if (resampler == null) {
            return;
        }
        var capacity = Math.max(resampler.maxOutputFrames(0), 1);
        if (resampled == null || resampled[0].length < capacity) {
            resampled = new float[outputLayout.channels()][capacity];
        }
        var produced = resampler.flush(resampled, 0);
        queue(resampled, produced);
        resampler = null;
    }

    /**
     * Releases the codec decoder.
     */
    @Override
    public void close() {
        decoder.close();
        if (successor != null) {
            successor.close();
            successor = null;
        }
    }

    /**
     * Describes how the timestamps of one audio track map to the output of a decode from the start
     * of the track, as {@link AudioStreamDecoder#measure(Demuxer, AudioTrack, AudioStreamDecoderOptions)}
     * measures it.
     *
     * <p>A timing tells how far before a time a demuxer must be {@link Demuxer#seek(long) seeked}
     * for a decoder restarted at that time to converge ({@link #seekMicros(long)}), and lets
     * {@link AudioStreamDecoder#startAt(long, Timing)} place the first samples decoded after the
     * seek exactly where a decode from the start has them. It holds no reference to the demuxer and
     * stays valid for every later seek in the same file.
     *
     * <p>Instances are immutable and thread-safe.
     */
    public static final class Timing {
        /**
         * The part of the pre-roll that lets a resampler restart in phase, in microseconds.
         */
        private static final long RESAMPLING_MARGIN_MICROS = 20_000;

        /**
         * The track the timing describes.
         */
        private final AudioTrack track;

        /**
         * The identifier of {@link #track}.
         */
        private final int trackId;

        /**
         * The timestamp of the track's first packet, in the track's time base, or {@link #UNKNOWN}.
         */
        private final long streamStart;

        /**
         * The presentation time of the track's first sample, in the track's time base, or {@link #UNKNOWN}.
         */
        private final long trackStart;

        /**
         * The {@link AudioStreamDecoder#origin()} of a decode from the start, or {@link #UNKNOWN}.
         */
        private final long origin;

        /**
         * The codec rate {@link #origin} counts in, in hertz.
         */
        private final int originRate;

        /**
         * Whether the timestamps place packets to the sample.
         */
        private final boolean exact;

        /**
         * Whether the codec's state never converges after a restart, so that every restart begins at
         * the track's first packet.
         */
        private final boolean restartsAtStart;

        /**
         * Whether a seek can restart at points recorded by an exact decode ({@link #NONE} when it cannot), and whether
         * a replay may also record them by counting samples from the packet headers ({@link #COUNTED}) or only a
         * decode may ({@link #DECODED}).
         */
        private final int points;

        /**
         * Whether the container stores times rather than samples, so that its first packets agreeing with their
         * timestamps does not show that the later ones do.
         */
        private final boolean rounded;

        /**
         * The state before the track's first packet, where a check of the timestamps starts, or {@code null}.
         */
        private final SeekPoints.Point start;

        /**
         * The value of {@link #points} when seeks do not use points.
         */
        static final int NONE = 0;

        /**
         * The value of {@link #points} when a replay of the packet headers records points too.
         */
        static final int COUNTED = 1;

        /**
         * The value of {@link #points} when only a decode records points.
         */
        static final int DECODED = 2;

        /**
         * Constructs a timing.
         *
         * @param track the track the timing describes
         * @param streamStart the timestamp of its first packet, or {@link #UNKNOWN}
         * @param trackStart the presentation time of its first sample in its time base, or {@link #UNKNOWN}
         * @param origin the origin of a decode from the start, or {@link #UNKNOWN}
         * @param originRate the codec rate the origin counts in
         * @param exact whether the timestamps place packets to the sample
         * @param points whether seeks can restart at recorded points: {@link #NONE}, {@link #COUNTED} or
         * {@link #DECODED}
         * @param rounded whether the container stores times rather than samples
         * @param converges whether the codec, as the first packets left it, restarts converging within the pre-roll
         * @param start the state before the track's first packet, or {@code null}
         */
        Timing(AudioTrack track, long streamStart, long trackStart, long origin, int originRate, boolean exact, int points,
               boolean rounded, boolean converges, SeekPoints.Point start) {
            this.track = track;
            this.trackId = track.id();
            this.streamStart = streamStart;
            this.trackStart = trackStart;
            this.origin = origin;
            this.originRate = originRate;
            this.exact = exact;
            this.restartsAtStart = predictsFromStart(track) || !converges;
            this.points = restartsAtStart ? NONE : points;
            this.rounded = rounded;
            this.start = start;
        }

        /**
         * {@return whether a seek restarts at points recorded by an exact decode: {@link #NONE}, {@link #COUNTED} or
         * {@link #DECODED}}
         */
        int points() {
            return points;
        }

        /**
         * {@return the codec rate the timing counts in}
         */
        int codecRate() {
            return rate();
        }

        /**
         * {@return whether the container stores times rather than samples}
         */
        boolean rounded() {
            return rounded;
        }

        /**
         * {@return whether every restart begins at the track's first packet}
         */
        boolean restartsAtStart() {
            return restartsAtStart;
        }

        /**
         * {@return the state before the track's first packet, or {@code null} when unknown}
         */
        SeekPoints.Point start() {
            return start;
        }

        /**
         * {@return the time to seek a demuxer to so that a decoder restarts at the track's first packet}
         */
        long startMicros() {
            return CALIBRATION_TIME;
        }

        /**
         * Returns whether a track's codec keeps a state that a restart never reproduces: USAC, whose noise
         * filling generator runs from the start of the stream and whose linear prediction, enhanced SBR and MPEG
         * Surround states converge only asymptotically, and the AAC object types that predict from earlier frames
         * (Main, LTP, ER LTP, LD, and ELD with low delay SBR).
         *
         * @param track the track to restart, whose codec configuration names the AAC object type
         * @return {@code true} when every restart must begin at the track's first packet
         */
        private static boolean predictsFromStart(AudioTrack track) {
            var config = track.codecConfig();
            if (track.codec() != Codec.AAC || config.isEmpty()) {
                return false;
            }
            try {
                var aac = AudioConfigs.parseAac(config.get());
                return switch (aac.objectType()) {
                    case 1, 4, 19, 23, 42 -> true;
                    case 39 -> aac.sbr();
                    default -> false;
                };
            } catch (MediaException exception) {
                return false;
            }
        }

        /**
         * Returns whether the track's timestamps place every packet to the sample, so that a
         * decoder restarted after a seek aligns its output exactly with a decode from the start.
         *
         * <p>It holds when the first packets of the track, decoded from the start, all start at the
         * sample their timestamp names (up to the constant {@link AudioStreamDecoder#origin()}):
         * in Ogg, MP4, FLAC, MPEG audio, ADTS and PCM files, and in Matroska files whose packet
         * durations are whole multiples of the {@code TimestampScale} (20 ms Opus packets at the
         * default millisecond scale). It fails when the container rounds timestamps, such as
         * Matroska with Vorbis or AAC at 44.1 or 48 kHz, where no number of packets pins the
         * sample down.
         *
         * @return {@code true} when the timestamps are sample-accurate
         */
        public boolean isExact() {
            return exact;
        }

        /**
         * Returns the identifier of the track the timing describes.
         *
         * @return the track identifier
         */
        public int trackId() {
            return trackId;
        }

        /**
         * Returns how long before a seek target decoding must start for the codec's state to
         * converge to that of a decode from the start, and for a decoder that converts the rate to
         * restart its resampler in phase before the target.
         *
         * @implNote This implementation pre-rolls one second of Opus (RFC 7845 asks for at least
         * 80 ms, after which the output is close to the linear decode; the CELT and SILK filter
         * memories keep decaying for a few hundred more milliseconds before the floats agree
         * exactly), two of the longest Vorbis blocks (8192 samples each), four AAC frames, sixteen
         * MPEG audio frames (the Layer III bit reservoir reaches back up to 511 bytes, several
         * frames at low bitrates), nothing for codecs without state between packets (PCM, FLAC and ALAC) and
         * 100 ms for any other codec, plus
         * {@value #RESAMPLING_MARGIN_MICROS}
         * microseconds for the resampler: its filter reaches back a few milliseconds and its phase
         * repeats every {@code inputRate / gcd(inputRate, outputRate)} samples, at most 441 (10 ms)
         * between the common rates.
         *
         * @return the pre-roll in microseconds
         */
        public long prerollMicros() {
            return RESAMPLING_MARGIN_MICROS + codecPrerollMicros();
        }

        /**
         * Returns how long before a seek target decoding must start for the codec's state to
         * converge.
         *
         * @return the pre-roll in microseconds
         */
        private long codecPrerollMicros() {
            var rate = rate();
            return switch (track.codec()) {
                case OPUS -> 1_000_000;
                case VORBIS -> 2L * 8192 * 1_000_000 / rate;
                case AAC -> 4L * 2048 * 1_000_000 / rate;
                case MP3 -> 16L * 1152 * 1_000_000 / rate;
                case FLAC, ALAC, PCM_S16LE, PCM_S16BE, PCM_S24LE, PCM_S24BE, PCM_S32LE, PCM_S32BE, PCM_S64LE, PCM_S64BE,
                     PCM_F32LE, PCM_F32BE, PCM_F64LE, PCM_F64BE, PCM_U8, PCM_S8 -> 0;
                default -> 100_000;
            };
        }

        /**
         * Returns the time to seek the demuxer to before restarting a decoder at a time.
         *
         * <p>The time is {@code micros} (zero when negative) moved by the encoder priming and the
         * measured offset between timestamps and output samples, minus the
         * {@link #prerollMicros() pre-roll}; it may be negative, which seeks to the start. When
         * the timestamps are not sample-accurate ({@link #isExact()} is {@code false}), it is a
         * time before every packet, so that the decoder restarts at the track's first packet and
         * counts the samples up to {@code micros} instead of placing them by rounded timestamps.
         * It is that time too for codecs whose state reaches back to the start of the stream, so
         * that no pre-roll reproduces it: USAC, and AAC Main, LTP, LD and ELD with low delay SBR.
         * Every track of a demuxer restarts at its own key frame at or before the target, so a
         * caller decoding several tracks seeks to the earliest target any of them needs.
         *
         * @param micros the time the decoder restarts at, in microseconds
         * @return the seek target in microseconds
         */
        public long seekMicros(long micros) {
            if (!exact || restartsAtStart) {
                // TODO: restart near the target by summing packet durations read without decoding
                return CALIBRATION_TIME;
            }
            var rate = rate();
            var skipMicros = track.sampleRate() > 0 ? track.skipSamples() * 1_000_000 / track.sampleRate() : 0;
            var originMicros = origin == UNKNOWN ? 0 : origin * 1_000_000 / rate;
            return Math.max(0, micros - startTimeMicros()) + skipMicros + originMicros - prerollMicros();
        }

        /**
         * {@return the presentation time of the track's first sample in microseconds, zero when unknown}
         */
        long startTimeMicros() {
            return trackStart == UNKNOWN ? 0 : track.timeBase().toMicros(trackStart);
        }

        /**
         * Returns the index, among the samples a decode from the start of the track outputs at the codec rate, of the
         * one presented at a time.
         *
         * @param micros the presentation time in microseconds
         * @return the index, zero for a time before the first sample
         */
        long indexAt(long micros) {
            var base = Rational.timeBaseOf(rate());
            return Math.max(0, Rational.MICROSECONDS.rescale(Math.max(0, micros), base)
                    - (trackStart == UNKNOWN ? 0 : track.timeBase().rescale(trackStart, base)));
        }

        /**
         * Returns the codec rate the timing counts in.
         *
         * @return the rate in hertz: the measured codec rate, else the track's, else 48 kHz
         */
        private int rate() {
            return originRate > 0 ? originRate : track.sampleRate() > 0 ? track.sampleRate() : 48_000;
        }

        @Override
        public String toString() {
            return "AudioStreamDecoder.Timing[track=" + trackId
                    + ", streamStart=" + (streamStart == UNKNOWN ? "unknown" : streamStart)
                    + ", origin=" + (origin == UNKNOWN ? "unknown" : origin + "@" + originRate + "Hz")
                    + ", exact=" + exact + "]";
        }
    }
}
