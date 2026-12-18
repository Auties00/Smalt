package com.github.auties00.smalt.internal.codec;

import com.github.auties00.smalt.audio.Ambisonics;
import com.github.auties00.smalt.audio.AudioEncoder;
import com.github.auties00.smalt.audio.AudioEncoderOptions;
import com.github.auties00.smalt.audio.AudioEncoders;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

/**
 * Holds back the last packet of an audio encoder that codes a whole stream, so that the packet can be trimmed to the
 * real end of the input once the stream ends.
 *
 * <p>Packets pass through one behind, with their track identifier replaced: {@link #hold(Packet)} exchanges a packet
 * for the one before it, and {@link #finish(long)} returns the last one with its duration cut to the samples the input
 * really had. The static methods open the encoder with the usual fallbacks and declare its track. Instances are not
 * thread-safe.
 */
public final class EncoderTail {
    /**
     * The sampling rate tried when the requested one is not supported.
     */
    public static final int FALLBACK_RATE = 48_000;

    /**
     * The identifier of the output track.
     */
    private final int trackId;

    /**
     * The last packet, not yet returned, or {@code null}.
     */
    private Packet held;

    /**
     * Constructs the tail of a stream.
     *
     * @param trackId the identifier the returned packets carry
     */
    public EncoderTail(int trackId) {
        this.trackId = trackId;
    }

    /**
     * Opens an encoder, falling back to other settings the encoder may support.
     *
     * <p>The candidates are tried in this order: the requested rate and layout; 48 kHz unless
     * {@code fixedRate}; unless {@code fixedLayout}, for a layout with ambisonics that is not already
     * in that form, every component of its order in ACN order with SN3D normalization, followed by
     * front left and right when the layout has exactly that non-diegetic pair, at the requested rate
     * and then at 48 kHz (unless {@code fixedRate}); and, unless {@code fixedLayout} and when the
     * layout has more than two channels, stereo at the requested rate and then stereo at 48 kHz
     * (unless {@code fixedRate}). A candidate the registry rejects with an
     * {@link IllegalArgumentException} is skipped.
     *
     * @param codec the codec to encode
     * @param rate the requested sampling rate in hertz
     * @param layout the requested layout
     * @param fixedRate whether the caller asked for {@code rate} explicitly, so no other rate is
     * tried
     * @param fixedLayout whether the caller asked for {@code layout} explicitly, so no other
     * layout is tried
     * @param options builds the encoder options of one candidate rate and layout
     * @return the encoder of the first accepted candidate
     * @throws IllegalArgumentException if the registry rejects every candidate: the failure of the first
     * candidate, with the later failures suppressed
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     */
    public static AudioEncoder open(Codec codec, int rate, ChannelLayout layout, boolean fixedRate, boolean fixedLayout,
                                    BiFunction<Integer, ChannelLayout, AudioEncoderOptions> options)
            throws MediaException.Unsupported {
        var candidates = new ArrayList<AudioEncoderOptions>();
        candidates.add(options.apply(rate, layout));
        if (!fixedRate && rate != FALLBACK_RATE) {
            candidates.add(options.apply(FALLBACK_RATE, layout));
        }
        var ambiX = fixedLayout ? null : ambiX(layout);
        if (ambiX != null) {
            candidates.add(options.apply(rate, ambiX));
            if (!fixedRate && rate != FALLBACK_RATE) {
                candidates.add(options.apply(FALLBACK_RATE, ambiX));
            }
        }
        if (!fixedLayout && layout.channels() > 2) {
            candidates.add(options.apply(rate, ChannelLayout.STEREO));
            if (!fixedRate && rate != FALLBACK_RATE) {
                candidates.add(options.apply(FALLBACK_RATE, ChannelLayout.STEREO));
            }
        }
        IllegalArgumentException failure = null;
        for (var candidate : candidates) {
            try {
                return AudioEncoders.create(codec, candidate);
            } catch (IllegalArgumentException exception) {
                if (failure == null) {
                    failure = exception;
                } else {
                    failure.addSuppressed(exception);
                }
            }
        }
        throw failure;
    }

    /**
     * Returns the AmbiX form of an ambisonic layout: every component of its order in ACN order with SN3D
     * normalization, followed by front left and right when the layout's other channels are exactly that pair.
     *
     * @param layout the requested layout
     * @return the AmbiX layout, or {@code null} when the layout has no ambisonics or is already in that form
     */
    private static ChannelLayout ambiX(ChannelLayout layout) {
        var ambisonics = layout.ambisonics().orElse(null);
        if (ambisonics == null) {
            return null;
        }
        var speakers = layout.speakers();
        var pair = speakers.size() == ambisonics.channels() + 2 && speakers.contains(Speaker.FRONT_LEFT)
                && speakers.contains(Speaker.FRONT_RIGHT);
        var full = Ambisonics.of(ambisonics.order());
        var result = pair ? ChannelLayout.ofAmbisonics(full, List.of(Speaker.FRONT_LEFT, Speaker.FRONT_RIGHT))
                : ChannelLayout.ofAmbisonics(full);
        return result.equals(layout) ? null : result;
    }

    /**
     * Returns a track builder describing an encoder's output: its codec, a time base of one
     * sample, its configuration, rate, layout and declared sample size, and its delay as the samples to skip,
     * except for an Opus stream, whose {@code OpusHead} pre-skip carries the delay in band.
     *
     * @param encoder the encoder whose output the track carries
     * @param trackId the track identifier
     * @return the builder, for the caller to complete and build
     */
    public static AudioTrack.Builder track(AudioEncoder encoder, int trackId) {
        return AudioTrack.builder()
                .id(trackId)
                .codec(encoder.codec())
                .timeBase(Rational.timeBaseOf(encoder.sampleRate()))
                .codecConfig(encoder.codecConfig().orElse(null))
                .sampleRate(encoder.sampleRate())
                .layout(encoder.layout())
                .bitsPerSample(encoder.bitsPerSample())
                .skipSamples(encoder.codec() == Codec.OPUS && encoder.codecConfig().isPresent()
                        ? 0 : encoder.delay());
    }

    /**
     * Holds a packet of the encoder and releases the one held before it.
     *
     * @param packet the packet the encoder completed
     * @return the packet to write now, or {@code null} for the first
     */
    public Packet hold(Packet packet) {
        var released = held;
        held = packet.withTrackId(trackId);
        return released;
    }

    /**
     * Saves the packet this tail holds, for a writer whose finish may be taken back.
     *
     * @return puts the held packet back to the one of this time
     */
    public Runnable undo() {
        var held = this.held;
        return () -> this.held = held;
    }

    /**
     * Releases the held packet, trimmed to the end of the input.
     *
     * <p>The duration of the last packet becomes {@code end - pts}, kept between 1 and its coded
     * duration.
     *
     * @param end the end of the input in samples of the output rate, counting the encoder's delay:
     * the number of input samples plus {@link AudioEncoder#delay()}
     * @return the last packet of the stream, or {@code null} when the encoder completed none
     */
    public Packet finish(long end) {
        if (held == null) {
            return null;
        }
        var duration = Math.clamp(end - held.pts(), 1, Math.max(held.duration(), 1));
        var last = held.withTiming(held.pts(), held.dts(), duration);
        held = null;
        return last;
    }
}
