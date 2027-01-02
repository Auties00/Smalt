package com.github.auties00.smalt.track;

import com.github.auties00.smalt.container.internal.Languages;

import java.util.Optional;
import java.util.OptionalLong;

/**
 * Describes one elementary stream of a container.
 *
 * <p>Timestamps of the stream's {@link Packet}s are expressed in {@link #timeBase()} units. The
 * {@link #codecConfig()} carries the out-of-band decoder configuration the container stores for
 * the codec, in the codec's canonical binary form:
 * <ul>
 *   <li>H.264: an {@code AVCDecoderConfigurationRecord} ({@code avcC})</li>
 *   <li>HEVC: an {@code HEVCDecoderConfigurationRecord} ({@code hvcC})</li>
 *   <li>VVC: a {@code VvcDecoderConfigurationRecord}, the {@code vvcC} box body without its full box header</li>
 *   <li>VP9 and AV1: the {@code vpcC} and {@code av1C} record bodies</li>
 *   <li>AAC: an {@code AudioSpecificConfig}</li>
 *   <li>Opus: an {@code OpusHead} packet</li>
 *   <li>Vorbis: the three header packets, Xiph-laced as in Matroska {@code CodecPrivate}</li>
 *   <li>FLAC: the {@code fLaC} marker followed by the metadata blocks</li>
 *   <li>ALAC: the {@code ALACSpecificConfig}</li>
 *   <li>ProRes and DNxHD: the four-character QuickTime sample entry type in ASCII (for example
 *       {@code apch} or {@code AVdh}), which names the ProRes flavor</li>
 *   <li>Motion-JPEG: the default tables of a QuickTime sample description, as a DQT marker segment (the {@code mjqt}
 *       box) followed by a DHT marker segment (the {@code mjht} box), either one absent when its box is</li>
 * </ul>
 * and is empty when the codec needs none or the container stores the configuration in band.
 *
 * <p>Implementations in this package are immutable and thread-safe.
 */
public sealed interface Track permits VideoTrack, AudioTrack, DataTrack {
    /**
     * The value of {@link #duration()} when the duration is unknown, the same value as
     * {@link Packet#UNKNOWN_DURATION}.
     */
    long UNKNOWN_DURATION = Packet.UNKNOWN_DURATION;

    /**
     * Returns the identifier the track's packets carry in {@link Packet#trackId()}.
     *
     * @return the track identifier, unique within its container
     */
    int id();

    /**
     * Returns the coding format of the stream.
     *
     * @return the codec
     */
    Codec codec();

    /**
     * Returns the unit of the stream's timestamps and durations.
     *
     * @return the time base
     */
    Rational timeBase();

    /**
     * Returns the time the stream ends, counted from time zero of the presentation as the timestamps of its packets
     * are.
     *
     * <p>The stream starts at the presentation time of its first packet, which may be later than zero: what it plays
     * lasts from there to this time. Where a container declares a length it is this time, or as close to it as the
     * container stores it.
     *
     * @return the duration in {@link #timeBase()} units, or {@link #UNKNOWN_DURATION} when unknown
     * @see #durationStated()
     */
    long duration();

    /**
     * Returns whether {@link #duration()} is only what a header says about the stream, as the {@code DURATION} tag
     * and the segment duration of Matroska or the sample count of a FLAC {@code STREAMINFO} are. Such a length may be
     * rounded, count from the start of the stream instead of time zero, or be out of date: it informs, and nothing is
     * left out because of it. What the packets hold counts where the two differ.
     *
     * <p>Otherwise the duration is where the stream ends: the samples of the packets were counted, or something says
     * to present no more, such as an edit list, a granule position or a number of padding samples. A decoder and a
     * muxer leave out what lies behind it.
     *
     * @return {@code true} for a duration that ends nothing
     */
    boolean durationStated();

    /**
     * Returns the stream duration in microseconds, rounded to nearest.
     *
     * @implSpec The default implementation converts {@link #duration()} with
     * {@link Rational#toMicros(long) timeBase().toMicros}, and returns empty when the duration is
     * {@link #UNKNOWN_DURATION} or the conversion overflows.
     *
     * @return the duration, or empty when it is unknown
     */
    default OptionalLong durationMicros() {
        var duration = duration();
        if (duration == UNKNOWN_DURATION) {
            return OptionalLong.empty();
        }
        try {
            return OptionalLong.of(timeBase().toMicros(duration));
        } catch (ArithmeticException exception) {
            return OptionalLong.empty();
        }
    }

    /**
     * Returns the out-of-band decoder configuration.
     *
     * @return the configuration bytes, or empty when there is none
     */
    Optional<byte[]> codecConfig();

    /**
     * Returns the ISO 639-2 language code declared by the container.
     *
     * @return the language, or empty when undeclared
     */
    Optional<String> language();

    /**
     * Returns the BCP 47 language tag (RFC 5646) of the track, such as {@code en-US} or {@code zh-Hant}.
     *
     * <p>This is the tag the container declares (Matroska {@code LanguageBCP47}, the {@code elng} box of ISO base
     * media files) or the builder was given; for a track that declares only an ISO 639-2 code it is that code's
     * shortest tag ({@code fr} for {@code fre}), and empty when the track declares no language. {@link #language()}
     * is the ISO 639-2 code of the same language.
     *
     * @return the tag, or empty when undeclared
     */
    default Optional<String> languageTag() {
        return language().map(Languages::languageTag);
    }

    /**
     * Returns the kind of stream.
     *
     * @return the kind implied by {@link #codec()}
     */
    default TrackKind kind() {
        return codec().kind();
    }
}
