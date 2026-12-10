package com.github.auties00.smalt.container;

import com.github.auties00.smalt.MediaFormat;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Enumerates the container formats Smalt recognizes or writes, in core or through a container provider.
 *
 * <p>Every constant is recognized by {@link Containers#detect(com.github.auties00.smalt.io.MediaSource)}.
 * {@link #OTHER} stands for every container a {@link com.github.auties00.smalt.spi.ContainerProvider} adds that this
 * enum does not name.
 *
 * <p>Constants may be added in minor releases as new formats are recognized, so a {@code switch}
 * over this type needs a {@code default} branch.
 */
public enum ContainerFormat implements MediaFormat {
    /**
     * ISO base media file format: MP4, MOV, M4A, M4V, 3GP and 3G2.
     */
    MP4,

    /**
     * Matroska and its WebM profile.
     */
    MATROSKA,

    /**
     * Ogg, carrying Opus, Vorbis, FLAC or VP8.
     */
    OGG,

    /**
     * An MP3 file, optionally with ID3 tags.
     */
    MPEG_AUDIO,

    /**
     * An AAC elementary stream in ADTS framing.
     */
    ADTS,

    /**
     * RIFF WAVE and its RF64 extension.
     */
    WAV,

    /**
     * A native FLAC stream.
     */
    FLAC,

    /**
     * An AMR-NB or AMR-WB storage file ({@code #!AMR} magic).
     */
    AMR,

    /**
     * AIFF and AIFF-C.
     */
    AIFF,

    /**
     * Apple Core Audio Format ({@code .caf}), magic {@code caff}.
     */
    CAF,

    /**
     * MPEG-2 transport stream (TS, M2TS, MTS).
     */
    MPEG_TS,

    /**
     * A SubRip ({@code .srt}) text subtitle file.
     */
    SUBRIP,

    /**
     * A WebVTT ({@code .vtt}) text subtitle file.
     */
    WEBVTT,

    /**
     * A SubStation Alpha ({@code .ssa}, v4.00) or Advanced SubStation Alpha ({@code .ass}, v4.00+) script,
     * starting with {@code [Script Info]}.
     */
    ASS,

    /**
     * A TTML document ({@code .ttml}, {@code .dfxp}, {@code .xml}): W3C TTML, DFXP and the IMSC profiles, an
     * XML document whose root element is {@code tt}.
     */
    TTML,

    /**
     * An HTTP Live Streaming playlist ({@code .m3u8}, RFC 8216), master or media, with the segments it names: text
     * starting with {@code #EXTM3U}.
     */
    HLS,

    /**
     * An MPEG-DASH media presentation description ({@code .mpd}, ISO/IEC 23009-1), with the segments it addresses:
     * XML whose root element is {@code MPD}.
     */
    DASH,

    /**
     * A container this enum does not name, read or written by a {@link com.github.auties00.smalt.spi.ContainerProvider}
     * outside Smalt; the provider's name, which {@link Demuxer#formatName()} and
     * {@link com.github.auties00.smalt.probe.MediaInfo#containerName()} report, identifies it.
     */
    OTHER;

    /**
     * Returns the short name of the format: the constant's name in lowercase with hyphens for underscores, for
     * example {@code "mp4"} or {@code "mpeg-ts"}.
     *
     * <p>The short names identify the formats in failures and in the name-based lookups of {@link Containers},
     * which also accept the names of the containers that providers add.
     *
     * @return the short name; {@code "other"} for {@link #OTHER}, which names no single container
     */
    public String shortName() {
        return name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    /**
     * Returns the format of a short name.
     *
     * @param shortName the short name, as {@link #shortName()} spells it
     * @return the format, or empty when no constant has that short name (as for the name of a container a
     * {@link com.github.auties00.smalt.spi.ContainerProvider} adds)
     */
    public static Optional<ContainerFormat> ofShortName(String shortName) {
        Objects.requireNonNull(shortName, "shortName");
        for (var format : values()) {
            if (format.shortName().equals(shortName)) {
                return Optional.of(format);
            }
        }
        return Optional.empty();
    }
}
