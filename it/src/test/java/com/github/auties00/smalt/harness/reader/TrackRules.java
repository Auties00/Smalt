package com.github.auties00.smalt.harness.reader;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.image.ChromaSiting;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.metadata.TrackTags;
import com.github.auties00.smalt.property.Streams;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.Reading;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackDisposition;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.transcode.OutputContainer;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;

/**
 * The rules that hold a stream ffprobe reads to the track and the packets Smalt was given. What a container has no
 * field for is not asked of it; each such exception names the format property it comes from.
 */
public final class TrackRules {
    private TrackRules() {
        throw new AssertionError();
    }

    /** States the rules of every field of a track. */
    static void track(CaseRun run, OutputContainer container, Track track, TrackTags tags, Reading reading, int index) {
        codec(run, container, track.codec(), reading.text(index, "codec_name"));
        if (container.format() == ContainerFormat.MP4 || container.format() == ContainerFormat.MATROSKA
                || container.format() == ContainerFormat.MPEG_TS) {
            // the elementary audio files, Ogg, WAV, AIFF and CAF have no field for the language of a track
            track.language().ifPresent(language -> equal(run, "language", language,
                    reading.text(index, "tags", "language")));
        }
        if (container.format() == ContainerFormat.MP4 || container.format() == ContainerFormat.MATROSKA) {
            if (container.format() == ContainerFormat.MATROSKA) {
                // ffprobe shows no name of an MP4 track, not even one ffmpeg wrote: MP4Box reads it (SecondJudge)
                tags.name().ifPresent(name -> equal(run, "name", name, reading.text(index, "tags", "title")));
            }
            disposition(run, container, tags, reading, index);
        }
        kind(run, container, track, reading, index);
    }

    /** States the rules of the fields that only a sound or only pictures have. */
    static void kind(CaseRun run, OutputContainer container, Track track, Reading reading, int index) {
        switch (track) {
            case AudioTrack audio -> audio(run, container, audio, reading, index);
            case VideoTrack video -> video(run, container, video, reading, index);
            default -> {
            }
        }
    }

    /**
     * States the rule that a codec is the written one. PCM keeps its samples and not its order of bytes; a sample entry
     * of object type 0x6B is MPEG-1 audio of any layer.
     */
    static void codec(CaseRun run, OutputContainer container, Codec codec, String read) {
        // ffmpeg's name for data that it does not know
        var written = codec == Codec.DATA ? "bin_data" : codecName(container, codec);
        if (container.format() == ContainerFormat.AIFF && codec != Codec.PCM_S16LE && "pcm_s16le".equals(read)) {
            // ffmpeg takes every little endian AIFF-C for 16 bits, whatever its common chunk says
            run.expect("read-by-ffmpeg", false, "ffmpeg reads " + codec + " as 16-bit samples");
        } else if (container.format() == ContainerFormat.MPEG_TS && codec.isPcm()) {
            // SMPTE ST 302, or the LPCM of Blu-ray Disc for what that does not carry
            run.expect("codec", "s302m".equals(read) || "pcm_bluray".equals(read), "written PCM, ffprobe reads "
                    + read);
        } else if (codec.isPcm() && read != null && read.startsWith("pcm_")) {
            run.expect("codec", stored(written).equals(stored(read)), "written " + written + ", ffprobe reads " + read);
        } else if (codec == Codec.MP2 && container.format() == ContainerFormat.MP4) {
            run.expect("codec", "mp2".equals(read) || "mp3".equals(read), "written mp2, ffprobe reads " + read);
        } else {
            equal(run, "codec", written, read);
        }
    }

    private static String stored(String pcm) {
        return pcm.equals("pcm_s8") ? "pcm_u8" : pcm.replaceFirst("[lb]e$", "");
    }

    private static void disposition(CaseRun run, OutputContainer container, TrackTags tags, Reading reading,
                                    int index) {
        var expected = new TreeSet<String>();
        for (var value : tags.disposition()) {
            expected.add(switch (value) {
                case DEFAULT -> "default";
                case ORIGINAL -> "original";
                case DUB -> "dub";
                case COMMENTARY -> "comment";
                case FORCED -> "forced";
                case HEARING_IMPAIRED -> "hearing_impaired";
                case VISUAL_IMPAIRED -> "visual_impaired";
                case CAPTIONS -> "captions";
                case DESCRIPTIONS -> "descriptions";
                case CLEAN_EFFECTS -> "clean_effects";
                default -> value.name().toLowerCase(java.util.Locale.ROOT);
            });
        }
        var actual = new TreeSet<String>();
        if (Json.at(reading.fields(index), "disposition") instanceof java.util.Map<?, ?> flags) {
            flags.forEach((name, value) -> {
                if (value.toString().equals("1")) {
                    actual.add(name.toString());
                }
            });
        }
        if (container.format() == ContainerFormat.MP4 && reading.streams() == 1) {
            // the flag is that the track is enabled (ISO/IEC 14496-12 section 8.3.2): a file whose only track is not
            // shows nothing, so every muxer enables it
            expected.remove("default");
            actual.remove("default");
        }
        run.expect("disposition", expected.equals(actual), "written " + expected + ", ffprobe reads " + actual);
    }

    private static void audio(CaseRun run, OutputContainer container, AudioTrack audio, Reading reading, int index) {
        equal(run, "sample-rate", Integer.toString(audio.sampleRate()), reading.text(index, "sample_rate"));
        audio.layout().ifPresent(layout -> layout(run, layout, reading, index));
    }

    /** States the rules of the number of channels and of the speakers they feed, whatever their order. */
    /** The layouts no channel configuration stands for (ISO/IEC 14496-3 table 1.19), so that AAC lists them. */
    private static final java.util.Set<java.util.Set<String>> WITHOUT_NUMBER = java.util.Set.of(
            java.util.Set.of("FL", "FR", "FC", "SL", "SR"), java.util.Set.of("FL", "FR", "FC", "LFE", "SL", "SR"),
            java.util.Set.of("FL", "FR", "FC", "LFE", "SL", "SR", "TFL", "TFR"), java.util.Set.of("FL", "FR", "FC",
                    "LFE", "BC", "SL", "SR"), java.util.Set.of("FL", "FR", "FC", "BL", "BR", "SL", "SR"));

    static void layout(CaseRun run, ChannelLayout layout, Reading reading, int index) {
        equal(run, "channels", Integer.toString(layout.channels()), reading.text(index, "channels"));
        try {
            var read = reading.speakers(index);
            var expected = new TreeSet<>(names(layout));
            if (read == null) {
                // one channel is the center and two are left and right wherever a file does not say
                // neither where Matroska has PCM, for whose speakers it has no element (RFC 9559); and ffprobe does not
                // name the channels of a program config element, whose order the rule channel holds
                var codec = reading.text(index, "codec_name");
                var known = "aac".equals(codec) && WITHOUT_NUMBER.contains(expected)
                        || codec.startsWith("pcm") && String.valueOf(reading.format(
                        "format_name")).contains("matroska");
                run.expect("layout.unnamed", layout.channels() <= 2 || known, "written " + layout.channels()
                        + " channels " + expected + ", ffprobe reads "
                        + reading.text(index, "channels") + " channels without names");
                return;
            }
            run.expect("layout", folded(expected).equals(folded(read)), "written " + expected + ", ffprobe reads "
                    + reading.text(index, "channel_layout"));
        } catch (java.io.IOException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /**
     * Returns speakers with a lone pair of surrounds as the back pair. ITU-R BS.775 has one pair, between the side and
     * the back, and formats that number their layouts (AC-3, FLAC, Opus, AAC) mean that one, whichever name it gets.
     */
    static TreeSet<String> folded(java.util.Collection<String> speakers) {
        var folded = new TreeSet<>(speakers);
        if (!folded.contains("BL") && !folded.contains("BR") && folded.remove("SL") | folded.remove("SR")) {
            folded.add("BL");
            folded.add("BR");
        }
        return folded;
    }

    /** {@return the speaker of a folded layout for one of an unfolded one} */
    static List<String> foldedNames(List<String> speakers) {
        return speakers == null || speakers.contains("BL") || !speakers.contains("SL") ? speakers : speakers.stream()
                .map(name -> name.equals("SL") ? "BL" : name.equals("SR") ? "BR" : name).toList();
    }

    /** {@return ffmpeg's names of the speakers of a layout, in its order} */
    static List<String> names(ChannelLayout layout) {
        return layout.speakers().stream().map(TrackRules::name).toList();
    }

    static String name(Speaker speaker) {
        return switch (speaker) {
            case FRONT_LEFT -> "FL";
            case FRONT_RIGHT -> "FR";
            case FRONT_CENTER -> "FC";
            case LOW_FREQUENCY -> "LFE";
            case BACK_LEFT -> "BL";
            case BACK_RIGHT -> "BR";
            case FRONT_LEFT_OF_CENTER -> "FLC";
            case FRONT_RIGHT_OF_CENTER -> "FRC";
            case BACK_CENTER -> "BC";
            case SIDE_LEFT -> "SL";
            case SIDE_RIGHT -> "SR";
            case TOP_CENTER -> "TC";
            case TOP_FRONT_LEFT -> "TFL";
            case TOP_FRONT_CENTER -> "TFC";
            case TOP_FRONT_RIGHT -> "TFR";
            case TOP_BACK_LEFT -> "TBL";
            case TOP_BACK_CENTER -> "TBC";
            case TOP_BACK_RIGHT -> "TBR";
            case WIDE_LEFT -> "WL";
            case WIDE_RIGHT -> "WR";
            case SURROUND_DIRECT_LEFT -> "SDL";
            case SURROUND_DIRECT_RIGHT -> "SDR";
            case LOW_FREQUENCY_2 -> "LFE2";
            case TOP_SIDE_LEFT -> "TSL";
            case TOP_SIDE_RIGHT -> "TSR";
            case BOTTOM_FRONT_CENTER -> "BFC";
            case BOTTOM_FRONT_LEFT -> "BFL";
            case BOTTOM_FRONT_RIGHT -> "BFR";
            case UNKNOWN -> "UNK";
        };
    }

    private static void video(CaseRun run, OutputContainer container, VideoTrack video, Reading reading, int index) {
        equal(run, "width", Integer.toString(video.width()), reading.text(index, "width"));
        equal(run, "height", Integer.toString(video.height()), reading.text(index, "height"));
        if (container.format() == ContainerFormat.OGG || container.format() == ContainerFormat.MPEG_TS) {
            // these have no field for the shape, the turn or the color of a picture: the coded stream carries them
            return;
        }
        video.frameRate().ifPresent(rate -> near(run, "frame-rate", rate.toDouble(), reading.value(index,
                "avg_frame_rate"), 0.001));
        video.sampleAspectRatio().ifPresent(ratio -> near(run, "aspect", ratio.toDouble(), reading.value(index,
                "sample_aspect_ratio"), 1e-4));
        if (video.orientation() != com.github.auties00.smalt.image.Orientation.NORMAL) {
            var matrix = reading.sideData(index, "Display Matrix");
            // ffprobe gives the turn counterclockwise
            var expected = switch (video.orientation()) {
                case ROTATE_90 -> "-90";
                case ROTATE_270 -> "90";
                case ROTATE_180 -> "-180";
                default -> throw new IllegalArgumentException(video.orientation().toString());
            };
            equal(run, "rotation", expected, matrix == null ? null : String.valueOf(Json.at(matrix, "rotation")));
        }
        video.crop().ifPresent(crop -> {
            var side = reading.sideData(index, "Frame Cropping");
            equal(run, "crop", crop.top() + " " + crop.bottom() + " " + crop.left() + " " + crop.right(),
                    side == null ? null : Json.at(side, "crop_top") + " " + Json.at(side, "crop_bottom") + " "
                            + Json.at(side, "crop_left") + " " + Json.at(side, "crop_right"));
        });
        if (video.codec() == Codec.VVC) {
            // a hosted stream whose own description is another one, which ffprobe believes first
            return;
        }
        video.color().ifPresent(color -> {
            // what the format of the coded pictures fixes is what a decoder uses: JPEG its matrix (JFIF 1.02), MPEG-1
            // and MPEG-2 the range (ISO/IEC 13818-2 section 6.3.6)
            if (video.codec() != Codec.MJPEG) {
                equal(run, "color.matrix", matrix(color.matrix()), reading.text(index, "color_space"));
            }
            equal(run, "color.primaries", primaries(color.primaries()), reading.text(index, "color_primaries"));
            equal(run, "color.transfer", transfer(color.transfer()), reading.text(index, "color_transfer"));
            if (video.codec() != Codec.MPEG1_VIDEO && video.codec() != Codec.MPEG2_VIDEO) {
                equal(run, "color.range", color.range() == ColorRange.FULL ? "pc" : "tv",
                        reading.text(index, "color_range"));
            }
            if (color.chromaSiting() != ChromaSiting.UNSPECIFIED && container.format() == ContainerFormat.MATROSKA
                    && (video.codec() == Codec.H264 || video.codec() == Codec.HEVC || video.codec() == Codec.VP9)) {
                // the nclx box of ISO/IEC 14496-12 has no field for it, and the older codecs fix it
                equal(run, "color.siting", color.chromaSiting().name().toLowerCase(java.util.Locale.ROOT)
                        .replace("_", ""), reading.text(index, "chroma_location"));
            }
            color.masteringDisplay().ifPresent(display -> {
                var side = reading.sideData(index, "Mastering display metadata");
                near(run, "mastering.red.x", display.red().x(), value(side, "red_x"), 1e-4);
                near(run, "mastering.red.y", display.red().y(), value(side, "red_y"), 1e-4);
                near(run, "mastering.green.x", display.green().x(), value(side, "green_x"), 1e-4);
                near(run, "mastering.green.y", display.green().y(), value(side, "green_y"), 1e-4);
                near(run, "mastering.blue.x", display.blue().x(), value(side, "blue_x"), 1e-4);
                near(run, "mastering.blue.y", display.blue().y(), value(side, "blue_y"), 1e-4);
                near(run, "mastering.white.x", display.whitePoint().x(), value(side, "white_point_x"), 1e-4);
                near(run, "mastering.white.y", display.whitePoint().y(), value(side, "white_point_y"), 1e-4);
                near(run, "mastering.max", display.maxLuminance(), value(side, "max_luminance"), 1e-3);
                near(run, "mastering.min", display.minLuminance(), value(side, "min_luminance"), 1e-4);
            });
            color.contentLightLevel().ifPresent(level -> {
                var side = reading.sideData(index, "Content light level metadata");
                equal(run, "light.max", Integer.toString(level.maxContentLightLevel()), side == null ? null
                        : String.valueOf(Json.at(side, "max_content")));
                equal(run, "light.average", Integer.toString(level.maxFrameAverageLightLevel()), side == null ? null
                        : String.valueOf(Json.at(side, "max_average")));
            });
        });
    }

    private static double value(Object side, String name) {
        var text = side == null ? null : Json.at(side, name);
        if (text == null) {
            return Double.NaN;
        }
        var fields = text.toString().split("/");
        return Double.parseDouble(fields[0]) / (fields.length == 1 ? 1 : Double.parseDouble(fields[1]));
    }

    /**
     * States the rules of the packets: their number, bytes, flags and times.
     *
     * @param changed whether the format stores other bytes than the packet's, which another rule compares
     * @return the seconds by which the file moves the stream, {@code NaN} without packets
     */
    static double packets(CaseRun run, OutputContainer container, Streams.Encoded stream, Reading reading, int index,
                          boolean changed) throws Exception {
        return packets(run, container, stream, reading, index, changed, 0);
    }

    /**
     * States that a track moved with the rest of a file whose Vorbis starts one short block before time zero.
     *
     * @param run the run
     * @param block the seconds by which the whole file was found to be moved, 0 for a file that was not
     * @param shift the seconds by which the track was moved
     * @param tolerance the rounding of the times
     * @return whether it comes exactly that late, so that the rest is compared from there
     */
    public static boolean late(CaseRun run, double block, double shift, double tolerance) {
        if (block <= 0) {
            return false;
        }
        var with = Math.abs(shift - block) <= tolerance;
        run.expect("late", with, "the track is moved by " + Math.round(shift * 1e6) + " us, the file by one short block"
                + " of Vorbis, which is " + Math.round(block * 1e6) + " us");
        return with;
    }

    /**
     * States the same of a file that may be moved as a whole.
     *
     * @param block the seconds by which it is, one short block of Vorbis, 0 for a file that is not moved
     */
    static double packets(CaseRun run, OutputContainer container, Streams.Encoded stream, Reading reading, int index,
                          boolean changed, double block) throws Exception {
        var written = stream.packets();
        var read = reading.packets(index);
        run.expect("packets", written.size() == read.size(), "written " + written.size() + ", ffprobe reads "
                + read.size());
        if (written.size() != read.size() || written.isEmpty()) {
            return Double.NaN;
        }
        var base = stream.track().timeBase();
        // a time is stored in the ticks of the container, so it is off by less than one
        // twice for a stream that came in the milliseconds of a Matroska file
        var made = Sources.original(stream.track().codec()) != null;
        var tolerance = Math.max(reading.tick(index), container.format() == ContainerFormat.MATROSKA ? 0.001 : 0)
                + (made ? 0.001 : 0) + 1e-6;
        if (container.format() == ContainerFormat.MPEG_TS && stream.track() instanceof AudioTrack) {
            // frames share a time stamp (ISO/IEC 13818-1 section 2.4.3.7): it is rounded, and so is what is counted on
            tolerance += reading.tick(index);
        }
        var offset = read.getFirst().pts() - seconds(base, written.getFirst().pts());
        var bytes = new Mismatch();
        var keys = new Mismatch();
        var pts = new Mismatch();
        var dts = new Mismatch();
        var durations = new Mismatch();
        // a transport stream starts its clock where it likes; the priming of an encoder lies before time zero where the
        // container declares it
        var moved = container.format() == ContainerFormat.MPEG_TS ? offset : -lead(container, stream);
        if (Math.abs(seconds(base, written.getFirst().pts()) - moved) <= tolerance) {
            // the packets of a stream that was read from a file may have those times already
            moved = 0;
        }
        if (container.format() == ContainerFormat.OGG && stream.track().codec() == Codec.VORBIS && Math.abs(offset + read
                .getFirst().duration()) <= tolerance) {
            // or it puts that packet before time zero, as in some files of libvorbis (one of 65536 samples)
            moved = offset;
        }
        if (late(run, block, offset, tolerance)) {
            moved = offset;
        }
        for (var position = 0; position < written.size(); position++) {
            var want = written.get(position);
            var got = read.get(position);
            if (!changed) {
                bytes.add(md5(want.data()).equals(got.hash()), position, want.size() + " bytes", got.size() + " bytes");
            }
            if (stream.track() instanceof VideoTrack && stream.track().codec() != Codec.VVC && !Sources.opaque(
                    stream.track().codec())) {
                // every packet of sound is a point to start from, which some demuxers do not say; ffprobe calls the
                // open random access points of VVC key frames too, which its file does not
                keys.add(want.keyframe() == got.key(), position, want.keyframe(), got.flags());
            }
            // ffmpeg gives the first Vorbis packet of an Ogg stream a duration, which has none, and so everything after
            // it as much later
            var late = position > 0 && container.format() == ContainerFormat.OGG && stream.track().codec()
                    == Codec.VORBIS && (read.getFirst().pts() >= 0 || written.getFirst().pts() >= 0) ? read.getFirst().duration() : 0;
            var time = seconds(base, want.pts()) + moved + late;
            // Ogg gives a time to the end of a page, and nothing sounds before the second packet of Vorbis
            var untimed = position == 0 && container.format() == ContainerFormat.OGG && stream.track().codec()
                    == Codec.VORBIS && got.pts() == 0 && time < 0;
            // which puts the last packet of a stream in one page behind the end the page states, where ffprobe gives it
            // no time and ffmpeg does not play it, in its own files either; the reference decoder plays it
            // (libvorbisfile: 16,000 samples, ffmpeg 15,872). The end itself has to be the written one
            var end = reading.value(index, "duration");
            var behind = late > 0 && position == read.size() - 1 && Double.isNaN(got.pts()) && time >= end - tolerance
                    && Math.abs(seconds(base, want.pts() + want.duration()) + moved - end) <= tolerance;
            pts.add(untimed || behind || Math.abs(time - got.pts()) <= tolerance, position, time, got.pts());
            if (want.dts() != Packet.NO_TIMESTAMP && container.format() == ContainerFormat.MP4
                    || container.format() == ContainerFormat.MPEG_TS && want.dts() != Packet.NO_TIMESTAMP) {
                // the others store no decoding time
                var decoding = seconds(base, want.dts()) + moved;
                dts.add(Math.abs(decoding - got.dts()) <= tolerance, position, decoding, got.dts());
            }
            if (want.duration() > 0 && container.format() != ContainerFormat.MPEG_TS && position + 1 < read.size()) {
                // where ffprobe has none, the packet lasts to the next one; the last one ends where the edit says
                var length = seconds(base, want.duration());
                var other = Double.isNaN(got.duration()) ? next(read, got) - got.pts() : got.duration();
                durations.add(Math.abs(length - other) <= tolerance, position, length, other);
            }
        }
        if (!changed) {
            bytes.state(run, "bytes");
        }
        keys.state(run, "key-frames");
        // the movie counts milliseconds beside another track, and an edit of half of one is rounded to nothing
        var brief = container.format() == ContainerFormat.MP4 && stream.track() instanceof AudioTrack audio
                && written.stream().mapToLong(Packet::duration).sum() * base.numerator() * 2000 < base.denominator()
                + (long) priming(audio) * 2000 * base.denominator() / audio.sampleRate()
                ? "; the sound lasts less than half a millisecond" : "";
        if (container.format() == ContainerFormat.OGG && stream.track().codec() == Codec.VORBIS) {
            // the last page says where the sound ends, which ffmpeg does not hold to
            var last = written.getLast();
            // the granule position of a page is a time of its own, whatever the first packet is given (RFC 5334 section 4)
            var ends = seconds(base, last.pts() + last.duration());
            run.expect("end", Math.abs(ends - reading.value(index, "duration")) <= tolerance, "written from "
                    + seconds(base, written.getFirst().pts()) + " to " + ends
                    + " s, the last page ends at " + reading.value(index, "duration"));
        }
        pts.state(run, "pts", brief);
        dts.state(run, "dts", brief);
        durations.state(run, "duration");
        run.measure("offset", offset);
        return offset;
    }

    private static double next(List<Reading.Packet> packets, Reading.Packet packet) {
        return packets.stream().mapToDouble(Reading.Packet::pts).filter(time -> time > packet.pts()).min()
                .orElse(Double.NaN);
    }

    /** {@return the seconds of encoder priming a container says to leave out} */
    public static double lead(OutputContainer container, Streams.Encoded stream) {
        if (!(stream.track() instanceof AudioTrack audio)) {
            return 0;
        }
        return switch (container.format()) {
            case MP4, MATROSKA -> (double) priming(audio) / audio.sampleRate();
            // an Ogg stream of Opus declares it; Vorbis has none
            case OGG -> audio.codec() == Codec.OPUS ? (double) priming(audio) / audio.sampleRate() : 0;
            default -> 0;
        };
    }

    /** {@return the samples of priming of a track, for Opus those of its {@code OpusHead} (RFC 7845 section 5.1)} */
    static int priming(AudioTrack track) {
        if (track.codec() == Codec.OPUS && track.codecConfig().isPresent()) {
            var head = track.codecConfig().get();
            return head[10] & 0xFF | (head[11] & 0xFF) << 8;
        }
        return (int) track.skipSamples();
    }

    /** The first packet a rule fails for, and their number. */
    static final class Mismatch {
        private int count;
        private int asked;
        private String first;

        void add(boolean holds, int position, Object expected, Object actual) {
            asked++;
            if (!holds && count++ == 0) {
                first = "packet " + position + ": written " + expected + ", read " + actual;
            }
        }

        void state(CaseRun run, String rule) {
            state(run, rule, "");
        }

        void state(CaseRun run, String rule, String also) {
            if (asked > 0) {
                run.expect(rule, count == 0, count + " of " + asked + ", " + first + also);
            }
        }
    }

    static double seconds(Rational base, long ticks) {
        return ticks * (double) base.numerator() / base.denominator();
    }

    static String md5(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(data));
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    static void equal(CaseRun run, String rule, String written, String read) {
        // ffprobe leaves out what a file does not say, of some codecs, and calls it unspecified or unknown of others
        run.expect(rule, Objects.equals(written, read) || "unspecified".equals(written) && (read == null
                || read.equals("unknown")), "written " + written + ", the other tool reads " + read);
    }

    static void near(CaseRun run, String rule, double written, double read, double tolerance) {
        run.expect(rule, Math.abs(written - read) <= tolerance, "written " + written + ", the other tool reads "
                + read);
    }

    /** {@return ffmpeg's name of the codec of a stream, as the container stores it} */
    static String codecName(OutputContainer container, Codec codec) {
        if (container.format() == ContainerFormat.MPEG_TS && codec.isPcm()) {
            // SMPTE ST 302
            return "s302m";
        }
        return switch (codec) {
            case MPEG4_PART2 -> "mpeg4";
            case MPEG1_VIDEO -> "mpeg1video";
            case MPEG2_VIDEO -> "mpeg2video";
            case RAW_VIDEO -> "rawvideo";
            case DTS -> "dts";
            case AMR_NB -> "amr_nb";
            case AMR_WB -> "amr_wb";
            default -> codec.displayName();
        };
    }

    /**
     * States that ffprobe names the codec of a stream, and returns whether it does: a tag that no tool here knows is a
     * file nobody else opens.
     */
    static boolean named(CaseRun run, OutputContainer container, Reading reading, int index) {
        if (reading.text(index, "codec_name") == null) {
            run.expect("codec.named", false, "ffprobe does not know the tag " + reading.text(index, "codec_tag") + " ("
                    + reading.text(index, "codec_tag_string") + ") in " + container.format());
            return false;
        }
        return true;
    }

    static String matrix(MatrixCoefficients matrix) {
        return switch (matrix) {
            case IDENTITY -> "gbr";
            case BT709 -> "bt709";
            case FCC -> "fcc";
            case BT470BG -> "bt470bg";
            case BT601 -> "smpte170m";
            case SMPTE240M -> "smpte240m";
            case YCGCO -> "ycgco";
            case BT2020_NCL -> "bt2020nc";
            case BT2020_CL -> "bt2020c";
            case ICTCP -> "ictcp";
            default -> matrix.name().toLowerCase(java.util.Locale.ROOT);
        };
    }

    static String primaries(ColorPrimaries primaries) {
        return switch (primaries) {
            case BT470M -> "bt470m";
            case BT470BG -> "bt470bg";
            case EBU3213 -> "ebu3213";
            default -> primaries.name().toLowerCase(java.util.Locale.ROOT);
        };
    }

    static String transfer(TransferCharacteristics transfer) {
        return switch (transfer) {
            case GAMMA22 -> "bt470m";
            case GAMMA28 -> "bt470bg";
            case LOG100 -> "log100";
            case LOG316 -> "log316";
            case IEC61966_2_4 -> "iec61966-2-4";
            case BT1361 -> "bt1361e";
            case SRGB -> "iec61966-2-1";
            case BT2020_10 -> "bt2020-10";
            case BT2020_12 -> "bt2020-12";
            case PQ -> "smpte2084";
            case HLG -> "arib-std-b67";
            default -> transfer.name().toLowerCase(java.util.Locale.ROOT);
        };
    }
}
