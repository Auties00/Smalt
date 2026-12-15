package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.internal.Languages;
import com.github.auties00.smalt.container.internal.RawVideoTags;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.internal.codec.AudioConfigs;
import com.github.auties00.smalt.internal.function.CheckedConsumer;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.RawVideoFormat;


/**
 * Writes the movie and track header boxes that {@link Mp4Muxer} and {@link FragmentedMp4Muxer}
 * share ({@code mvhd}, {@code tkhd}, {@code mdhd}, {@code hdlr}, the media information header and
 * {@code dinf}, ISO/IEC 14496-12 clause 8), and checks the codec configuration a track needs.
 *
 * <p>Creation and modification times are zero, and a duration field is 64 bits wide only when its
 * value does not fit 32 bits.
 */
final class MovieHeaderWriter {
    private static final long U32_MAX = 0xFFFFFFFFL;

    /**
     * The packed ISO 639-2 code {@code und}.
     */
    private static final int LANGUAGE_UNDETERMINED = 0x55C4;

    private MovieHeaderWriter() {
        throw new AssertionError();
    }

    /**
     * Checks that a track carries the configuration its codec needs and that the configuration
     * parses.
     *
     * <p>An AMR track must have one channel, since the {@code samr} and {@code sawb} sample
     * entries of 3GPP TS 26.244 carry a single channel and a multichannel track holds frame-blocks.
     *
     * @param track the track to check
     * @throws IllegalArgumentException if an H.264, HEVC, VVC, AAC, Opus, ALAC, FLAC, VC-1 or uncompressed video
     * track has no
     * configuration, a TTML configuration is malformed, a DNxHD configuration carries bytes
     * after its sample entry type that are not Avid sample description extensions, a VC-1 configuration is neither
     * a {@code STRUCT_C} of the simple or main profile nor a sequence header, no QuickTime sample entry stores the
     * frame layout of an uncompressed video track, an AMR track has more than one channel, or a
     * {@link Codec#DATA} track names no sample entry {@link DataEntries} writes
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     * @throws MediaException.Malformed if an AAC, Opus, ALAC or FLAC
     * configuration is invalid
     */
    static void validateConfig(Track track) throws MediaException.Malformed, MediaException.Unsupported {
        var codec = track.codec();
        switch (codec) {
            case H264, HEVC, VVC, AAC, OPUS, ALAC, FLAC -> {
                if (track.codecConfig().isEmpty() || track.codecConfig().get().length == 0) {
                    throw new IllegalArgumentException(codec.displayName() + " track " + track.id()
                            + " needs its codec configuration");
                }
            }
            default -> {
            }
        }
        if ((codec == Codec.AMR_NB || codec == Codec.AMR_WB) && track instanceof AudioTrack audio) {
            var channels = audio.layout().map(ChannelLayout::channels).orElse(1);
            if (channels > 1) {
                throw new IllegalArgumentException("an AMR sample entry carries one channel, not " + channels);
            }
        }
        if (codec == Codec.TTML) {
            track.codecConfig().filter(config -> config.length > 0).ifPresent(TtmlEntries::validate);
        } else if (codec == Codec.OPUS) {
            AudioConfigs.parseOpusHead(track.codecConfig().orElseThrow());
        } else if (codec == Codec.AAC) {
            AudioConfigs.parseAac(track.codecConfig().orElseThrow());
        } else if (codec == Codec.FLAC) {
            AudioConfigs.parseFlac(track.codecConfig().orElseThrow());
        } else if (codec == Codec.ALAC) {
            AudioConfigs.parseAlac(AudioConfigs.alacConfig(track.codecConfig().orElseThrow()));
        } else if (codec == Codec.RAW_VIDEO) {
            rawSampleEntry((VideoTrack) track);
        } else if (codec == Codec.DATA) {
            DataEntries.validate(track);
        }
    }

    /**
     * Returns the QuickTime sample entry of an uncompressed video track.
     *
     * @param track the uncompressed video track
     * @return the entry of its frame layout
     * @throws IllegalArgumentException if the track has no raw video configuration, or no sample entry stores its
     * layout
     * @throws MediaException.Malformed if the configuration is corrupt
     * @throws MediaException.Unsupported if the configuration names a pixel format or layout version this release
     * does not know
     */
    static RawVideoTags.SampleEntryType rawSampleEntry(VideoTrack track)
            throws MediaException.Malformed, MediaException.Unsupported {
        var config = track.codecConfig().orElseThrow(
                () -> new IllegalArgumentException("raw video track " + track.id() + " needs its codec configuration"));
        var format = RawVideoFormat.fromCodecConfig(config);
        var entry = RawVideoTags.sampleEntryOf(format, track.width());
        if (entry == null) {
            throw new IllegalArgumentException("no QuickTime sample entry stores raw video frames of the layout "
                    + format);
        }
        return entry;
    }

    /**
     * Writes a {@code mvhd} box with the identity matrix, a rate of 1.0 and full volume.
     *
     * @param writer the destination
     * @param timescale the movie timescale, in units per second
     * @param duration the movie duration, in movie timescale units
     * @param nextTrackId the {@code next_track_ID}, one more than the largest track number
     */
    static void writeMovieHeader(BoxWriter writer, long timescale, long duration, int nextTrackId) {
        var wide = duration > U32_MAX;
        writer.beginFull(BoxTypes.MVHD, wide ? 1 : 0, 0);
        writer.zeros(wide ? 16 : 8);
        writer.u32(timescale);
        writeLength(writer, duration, wide);
        writer.u32(0x00010000);
        writer.u16(0x0100);
        writer.zeros(10);
        writeMatrix(writer, DisplayMatrix.of(Orientation.NORMAL, 0, 0));
        writer.zeros(24);
        writer.u32(nextTrackId);
        writer.end();
    }

    /**
     * Writes the {@code tkhd} box of an enabled track that is in the movie and in its preview.
     *
     * <p>An audio track gets full volume; a video track gets its dimensions and the matrix of its
     * orientation.
     *
     * @param writer the destination
     * @param track the track the box describes
     * @param duration the track duration, in movie timescale units
     */
    static void writeTrackHeader(BoxWriter writer, MuxTrack track, long duration) {
        writeTrackHeader(writer, track, duration, true);
    }

    /**
     * Writes the {@code tkhd} box of a track that is in the movie and in its preview, enabled or not.
     *
     * <p>An audio track gets full volume; a video track gets its dimensions and the matrix of its
     * orientation, a data track its size when it declares one.
     *
     * @param writer the destination
     * @param track the track the box describes
     * @param duration the track duration, in movie timescale units
     * @param enabled whether the track is enabled, the track a player presents when the user expressed no preference
     */
    static void writeTrackHeader(BoxWriter writer, MuxTrack track, long duration, boolean enabled) {
        var audio = track.kind() == TrackKind.AUDIO;
        var wide = duration > U32_MAX;
        writer.beginFull(BoxTypes.TKHD, wide ? 1 : 0, enabled ? 3 : 2);
        writer.zeros(wide ? 16 : 8);
        writer.u32(track.number);
        writer.u32(0);
        writeLength(writer, duration, wide);
        writer.zeros(8);
        writer.u16(0);
        writer.u16(audio ? 1 : 0);
        writer.u16(audio ? 0x0100 : 0);
        writer.u16(0);
        var width = 0;
        var height = 0;
        var matrix = DisplayMatrix.of(Orientation.NORMAL, 0, 0);
        if (track.track instanceof VideoTrack video) {
            width = video.width();
            height = video.height();
            matrix = DisplayMatrix.of(video.orientation(), width, height);
        } else if (track.track instanceof DataTrack data && data.width() > 0) {
            width = data.width();
            height = data.height();
        }
        writeMatrix(writer, matrix);
        writer.u32((long) width << 16);
        writer.u32((long) height << 16);
        writer.end();
    }

    /**
     * {@return the handler type of a text track}
     *
     * @param codec the codec of the track
     */
    private static int textHandler(Codec codec) {
        return switch (codec) {
            case MOV_TEXT -> BoxTypes.SBTL;
            case TTML -> BoxTypes.SUBT;
            case CEA_608, CEA_708 -> BoxTypes.CLCP;
            default -> BoxTypes.TEXT;
        };
    }

    /**
     * Writes the {@code mdia} box of a track: {@code mdhd}, {@code hdlr}, the {@code elng} box of a
     * {@linkplain Track#languageTag() language tag} that says more than the ISO 639-2 code of {@code mdhd} (such as
     * {@code en-US}), and a {@code minf} box holding the media information header, a self-contained {@code dinf} and
     * the sample table.
     *
     * <p>The handler is {@code soun} for audio, {@code sbtl} for {@link Codec#MOV_TEXT}, {@code subt}
     * (with a {@code sthd} media header) for {@link Codec#TTML}, {@code clcp} for the closed caption codecs, the
     * handler {@link DataEntries#handlerType} gives for {@link Codec#DATA}, {@code text} for other text tracks and
     * {@code vide} for video. Text and data tracks get a null media header ({@code nmhd}), except the {@code subt}
     * tracks, which get the subtitle media header ({@code sthd}).
     *
     * @param writer the destination
     * @param track the track the box describes
     * @param duration the media duration, in media timescale units
     * @param sampleTable writes the {@code stbl} box into the writer it receives
     * @param <X> the checked exception {@code sampleTable} may throw
     * @throws X if {@code sampleTable} throws it
     */
    static <X extends Exception> void writeMedia(BoxWriter writer, MuxTrack track, long duration,
                                                 CheckedConsumer<BoxWriter, X> sampleTable) throws X {
        var audio = track.kind() == TrackKind.AUDIO;
        var text = track.kind() == TrackKind.DATA;
        writer.begin(BoxTypes.MDIA);
        var wide = duration > U32_MAX;
        writer.beginFull(BoxTypes.MDHD, wide ? 1 : 0, 0);
        writer.zeros(wide ? 16 : 8);
        writer.u32(track.timescale);
        writeLength(writer, duration, wide);
        var language = packLanguage(track.track.language().orElse(null));
        writer.u16(language);
        writer.u16(0);
        writer.end();
        writer.beginFull(BoxTypes.HDLR, 0, 0);
        writer.u32(0);
        var data = track.codec() == Codec.DATA;
        writer.u32(audio ? BoxTypes.SOUN : data ? DataEntries.handlerType((DataTrack) track.track)
                : text ? textHandler(track.codec()) : BoxTypes.VIDE);
        writer.zeros(12);
        writer.cString(audio ? "SoundHandler" : data ? "DataHandler" : text ? "SubtitleHandler" : "VideoHandler");
        writer.end();
        var languageTag = track.track.languageTag().orElse(null);
        if (Languages.tagAddsTo(languageTag, unpackLanguage(language))) {
            writer.beginFull(BoxTypes.ELNG, 0, 0);
            writer.cString(languageTag);
            writer.end();
        }
        writer.begin(BoxTypes.MINF);
        if (audio) {
            writer.beginFull(BoxTypes.SMHD, 0, 0);
            writer.u32(0);
        } else if (text) {
            var subtitle = track.codec() == Codec.TTML
                    || data && DataEntries.handlerType((DataTrack) track.track) == BoxTypes.SUBT;
            writer.beginFull(subtitle ? BoxTypes.STHD : BoxTypes.NMHD, 0, 0);
        } else {
            writer.beginFull(BoxTypes.VMHD, 0, 1);
            writer.zeros(8);
        }
        writer.end();
        writer.begin(BoxTypes.DINF);
        writer.beginFull(BoxTypes.DREF, 0, 0);
        writer.u32(1);
        writer.beginFull(BoxTypes.URL, 0, 1);
        writer.end();
        writer.end();
        writer.end();
        sampleTable.accept(writer);
        writer.end();
        writer.end();
    }

    /**
     * Writes a duration field.
     *
     * @param writer the destination
     * @param value the duration, or -1 for the empty edit's media time
     * @param wide whether the field is 64 bits wide
     */
    static void writeLength(BoxWriter writer, long value, boolean wide) {
        if (wide) {
            writer.u64(value);
        } else {
            writer.u32(value);
        }
    }

    /**
     * Writes a transformation matrix.
     *
     * @param writer the destination
     * @param matrix the nine elements, in 16.16 and 2.30 fixed point
     */
    private static void writeMatrix(BoxWriter writer, int[] matrix) {
        for (var value : matrix) {
            writer.u32(value & U32_MAX);
        }
    }

    /**
     * Packs an ISO 639-2 language code into the 15 bits of {@code mdhd}.
     *
     * @param language the three-letter lowercase code, or {@code null}
     * @return the packed code, {@code und} when the language is absent or not three lowercase
     * letters
     */
    static int packLanguage(String language) {
        if (language == null || language.length() != 3) {
            return LANGUAGE_UNDETERMINED;
        }
        var packed = 0;
        for (var index = 0; index < 3; index++) {
            var value = language.charAt(index) - 0x60;
            if (value < 1 || value > 26) {
                return LANGUAGE_UNDETERMINED;
            }
            packed = (packed << 5) | value;
        }
        return packed;
    }

    /**
     * Unpacks the 15-bit language code of {@code mdhd}.
     *
     * @param packed the code {@link #packLanguage(String)} returned
     * @return the three letters
     */
    private static String unpackLanguage(int packed) {
        return new String(new char[]{(char) ((packed >> 10 & 0x1F) + 0x60), (char) ((packed >> 5 & 0x1F) + 0x60),
                (char) ((packed & 0x1F) + 0x60)});
    }
}
