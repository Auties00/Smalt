package com.github.auties00.smalt.harness.reader;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.PlainSound;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Harmless;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.Reading;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.transcode.AudioTranscodeOptions;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.SubtitleTranscodeOptions;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * A copy of the packets into every container by the transcoder, read by ffprobe next to ffmpeg's own copy: what the
 * input says and ffmpeg's copy keeps, Smalt's keeps too. A field both lose is one the container has no place for.
 */
@Tag("harness")
@Tag("harness-reader")
@DisplayName("Second reader: copies into other containers")
class RemuxReaderTest {
    /**
     * One copy.
     *
     * @param input the file
     * @param container the container to write
     */
    record Copy(Recipe input, OutputContainer container) {
    }

    private static List<Case<Copy>> copies() {
        var cases = new ArrayList<Case<Copy>>();
        for (var file : Rich.files()) {
            for (var container : OutputContainer.values()) {
                // the second Ogg container is the same file format for FLAC only
                if (!container.audioCodecs().isEmpty() && (container != OutputContainer.OGG_FLAC || file.format()
                        .contains("flac"))) {
                    cases.add(new Case<>(MuxReaderTest.name(container) + "/from-" + file.format().replace('/', '-'),
                            file.name(), new Copy(file.input(), container)));
                }
            }
        }
        return cases;
    }

    @TestFactory
    @DisplayName("a copy keeps what ffmpeg's copy keeps")
    Stream<DynamicTest> copy() throws Exception {
        return Check.of(RemuxReaderTest.class).cases("remux", copies(), RemuxReaderTest::copy);
    }

    private static void copy(Copy copy, CaseRun run) throws Exception {
        var input = Corpus.file(copy.input());
        var before = Reading.of(run, input);
        var container = copy.container();
        var name = "remux-" + Integer.toHexString(copy.input().toString().hashCode()) + "-"
                + MuxReaderTest.name(container);
        var file = Scratch.directory("reader").resolve(name + "." + container.extension());
        Files.deleteIfExists(file);
        String refused = null;
        try {
            Transcoder.transcode(input, file, TranscodeOptions.remux(container).toBuilder()
                    .audio(AudioTranscodeOptions.copy().toBuilder().allTracks().build())
                    .subtitles(SubtitleTranscodeOptions.defaults().toBuilder().allTracks().build()).build());
        } catch (MediaException.Unsupported | IllegalArgumentException exception) {
            refused = exception.toString();
            run.measure("refused", refused);
        }
        judge(run, container, input, before, file, name, refused);
    }

    /**
     * States what the copy of a file has to keep.
     *
     * @param container the container of the copy
     * @param input the file
     * @param before what ffprobe reads in it
     * @param file the copy
     * @param name the start of the names of the files made on the way
     * @param refused why Smalt made no copy, or {@code null}
     */
    static void judge(CaseRun run, OutputContainer container, Path input, Reading before, Path file, String name,
                      String refused) throws Exception {
        judge(run, container, input, before, file, name, refused, Integer.MAX_VALUE, List.of());
    }

    /**
     * States what the copy of a file has to keep, of which a caller asked for some tracks only.
     *
     * @param most how many tracks of each kind the copy has at most
     * @param artists the artists of the input: ffprobe shows one of several, and not the same one of every format
     */
    static void judge(CaseRun run, OutputContainer container, Path input, Reading before, Path file, String name,
                      String refused, int most, List<String> artists) throws Exception {
        // the streams whose codec Smalt's muxer declares: a refusal of the others is the audio writer check's question
        var kinds = new ArrayList<String>();
        for (var index = 0; index < before.streams(); index++) {
            var type = before.text(index, "codec_type");
            if (type.equals("video") && !container.videoCodecs().isEmpty() || type.equals("audio")) {
                kinds.addAll(List.of("-map", "0:" + index));
            }
        }
        var theirs = Scratch.directory("reader").resolve(name + "-ffmpeg." + container.extension());
        Files.deleteIfExists(theirs);
        var written = !kinds.isEmpty() && ffmpeg(input, theirs, container, kinds) && Oracle.execute(Oracle.Tool.FFPROBE,
                Duration.ofMinutes(1), null, List.of("-v", "quiet", theirs.toString())).exitCode() == 0;
        if (refused != null) {
            run.measure("theirs", written ? "written" : "refused");
            var same = written && streams(Reading.of(run, theirs)).equals(streams(before));
            run.expect(unregistered(container, before, refused) ? "refusal.unregistered"
                    : refused.contains("orientation") ? "refusal.turned" : "refusal", !same,
                    "ffmpeg copies every stream, Smalt refuses: " + refused);
            return;
        }
        var after = Reading.of(run, file);
        for (var index = 0; index < after.streams(); index++) {
            var type = after.text(index, "codec_type");
            if (!"subtitle".equals(type) && !"data".equals(type)) {
                var carved = after.text(index, "codec_name") != null ? null : Carved.of(container, com.github.auties00
                        .smalt.track.Codec.EAC3, file);
                if (carved != null && carved.tag().equals("ec-3")) {
                    // ffprobe does not know the tag: the data chunk has to hold what ffmpeg copies out of the input
                    var plain = Scratch.directory("reader").resolve("copied.eac3");
                    Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-v", "error", "-y", "-i",
                            input.toString(), "-map", "0:a:0", "-c", "copy", plain.toString()));
                    run.expect("audio.bytes", Files.mismatch(plain, carved.payload()) < 0, "the frames are not those of"
                            + " the input");
                    carved.state(run);
                    var source = before.stream("audio", 0);
                    var rate = before.value(source, "sample_rate");
                    // Matroska says it as a delay of the codec, by which ffprobe puts the first packet before time zero
                    var lead = Math.max(before.packets(source).stream().mapToLong(Reading.Packet::skipStart).sum(),
                            Math.round(-before.packets(source).getFirst().pts() * rate));
                    // every packet of the two codecs lasts as long, as state() holds the table to; ffprobe cuts each of the
                    // durations of a Matroska file to a millisecond, which adds up
                    var lasts = (long) before.packets(source).size() * carved.frame() - before.packets(source).stream().mapToLong(Reading.Packet::skipEnd).sum();
                    // the times of Matroska are milliseconds
                    carved.played(run, lead, lasts - lead, rate / 1000);
                    whole(run, container, List.of(input, file, theirs), before, after, null, artists);
                    return;
                }
                if (!TrackRules.named(run, container, after, index)) {
                    return;
                }
            }
        }
        var other = written ? Reading.of(run, theirs) : null;
        var control = new ArrayList<>(before.warnings());
        if (other != null) {
            control.addAll(other.warnings());
        }
        control.addAll(Harmless.of(after, file));
        control.addAll(rightLeft(before));
        Reading.expectQuiet(run, "warning", after.warnings(), control);
        compare(run, container, before, after, other, most);
        if (container == OutputContainer.OGG && after.stream("video", 0) >= 0 && "vp8".equals(after.text(after.stream(
                "video", 0), "codec_name"))) {
            SecondJudge.granules(run, after, after.stream("video", 0), file);
        }
        whole(run, container, List.of(input, file, theirs), before, after, other, artists);
        lengths(run, container, input, file, theirs, before, after, other);
    }

    static boolean unregistered(OutputContainer container, Reading before, String refused) {
        return streams(before).contains("vorbis") && AudioWriterReaderTest.unregistered(container, com.github.auties00
                .smalt.track.Codec.VORBIS, refused) || streams(before).equals(List.of("vorbis")) && container.format()
                == com.github.auties00.smalt.container.ContainerFormat.MP4 && refused.matches("(?s).*rendition r0 has no video or"
                + " audio track a CMAF segment .*");
    }

    /**
     * Returns the warning of ffmpeg 8.0.1 about the stereo mode 4, right eye first side by side, which the second
     * version of the Spherical Video specification of Google lists: harmless where the input is just that.
     */
    static List<String> rightLeft(Reading before) {
        var video = before.stream("video", 0);
        var stereo = video < 0 ? null : before.sideData(video, "Stereo 3D");
        return stereo != null && "side by side".equals(String.valueOf(Json.at(stereo, "type"))) && "1".equals(String
                .valueOf(Json.at(stereo, "inverted"))) ? List.of("Unknown st3d mode value 4") : List.of();
    }

    /**
     * States the rules of what belongs to the file and not to one of its streams: the title and the artist, the
     * chapters, the cues of the subtitles, and the time it starts at.
     */
    private static void whole(CaseRun run, OutputContainer container, List<Path> files, Reading before, Reading after,
                              Reading other, List<String> artists) throws Exception {
        for (var tag : List.of("title", "artist")) {
            var was = tag(before, tag);
            var now = tag(after, tag);
            // ffprobe reads one of several in some containers, and all of them in one text in others
            var all = String.join(";", artists);
            if (tag.equals("artist") && was != null && now != null && (artists.contains(now) || now.equals(all))
                    && (artists.contains(was) || was.equals(all))) {
                continue;
            }
            // the information chunk of a CAF names both (Apple's specification of the format), whatever ffmpeg copies
            if (was != null && (container == OutputContainer.CAF || was.equals(tag(after, tag)) || other != null && was
                    .equals(tag(other, tag)))) {
                TrackRules.equal(run, "file." + tag, was, tag(after, tag));
            }
        }
        var chapters = starts(before);
        if (!chapters.isEmpty() && other != null && starts(other).size() == chapters.size()) {
            run.expect("file.chapters", near(chapters, starts(after), 0.0015), "at " + chapters + ", now at "
                    + starts(after) + ", ffmpeg's copy has " + starts(other));
        }
        if (!chapters.isEmpty() && starts(after).size() == chapters.size()) {
            run.expect("file.chapter-titles", titles(after).equals(titles(before)) || other != null && titles(after)
                    .equals(titles(other)), titles(before) + ", now " + titles(after));
        }
        if (container.format() == com.github.auties00.smalt.container.ContainerFormat.MP4
                && container != OutputContainer.FRAGMENTED_MP4) {
            SecondJudge.edits(run, after, files.get(1));
        }
        var free = java.util.stream.Stream.of(before, after).anyMatch(reading -> "mpegts".equals(reading.format(
                "format_name")));
        if (!free) {
            // but for a transport stream, whose clock starts anywhere, time zero is time zero
            var begun = begins(before, files.getFirst());
            var shift = begins(after, files.get(1)) - begun;
            // each time is rounded to its clock once
            var tolerance = Math.max(before.tick(0), after.tick(0)) / 2 + 2e-6;
            run.expect("file.start", Math.abs(shift) <= tolerance || other != null && Math.abs(shift - begins(other,
                    files.getLast()) + begun) <= tolerance || container == OutputContainer.ADTS && before.stream(
                    "audio", 0) >= 0 && Math.abs(shift - primed(before, files.getFirst(),
                    before.stream("audio", 0))) <= tolerance
                    // ffmpeg writes no edit into some fragments, against section 4.4 of the encapsulation of Opus, so that
                    // nothing says whether the delay of the codec is played
                    // Matroska has no time before zero, where the first block of Vorbis lies (H168): Ogg says it again
                    || before.stream("audio", 0) >= 0 && "vorbis".equals(before.text(before.stream("audio", 0), "codec_name"))
                    && "matroska,webm".equals(before.format("format_name")) && container == OutputContainer.OGG
                    && Math.abs(shift + com.github.auties00.smalt.testkit.harness.PlainSound.shortest(files.getFirst())
                    / Double.parseDouble(before.text(before.stream("audio", 0), "sample_rate"))) <= tolerance
                    || before.stream("audio", 0) >= 0 && "opus".equals(before.text(before.stream("audio", 0), "codec_name"))
                    && "mov,mp4,m4a,3gp,3g2,mj2".equals(before.format("format_name")) && Double.isNaN(com.github.auties00.smalt
                    .testkit.harness.PlainSound.late(files.getFirst())) && Math.abs(shift + 312 / 48000.0) <= tolerance, "the copy starts " + shift + " s later");
        }
        for (var rank = 0; before.stream("subtitle", rank) >= 0; rank++) {
            var is = after.stream("subtitle", rank);
            if (container.subtitleCodecs().isEmpty()) {
                break;
            }
            run.expect("subtitle.stream", is >= 0, "subtitle stream " + rank + " is lost, the container takes text");
            if (is >= 0) {
                var cues = cues(before, before.stream("subtitle", rank));
                var now = cues(after, is);
                var shift = shift(before, after);
                run.expect("subtitle.pts", near(cues.stream().map(time -> time + shift).toList(), now, 0.0025), "cues"
                        + " at " + cues + ", now at " + now + " in a copy that starts " + shift + " s later");
                var written = shown(run, files.getFirst(), rank);
                var read = shown(run, files.get(1), rank);
                run.expect("subtitle.text", written.keySet().stream().toList().equals(read.keySet().stream().toList()),
                        written.keySet() + ", now " + read.keySet());
                run.expect("subtitle.duration", near(List.copyOf(written.values()), List.copyOf(read.values()), 0.0025),
                        "shown for " + written.values() + " s, now for " + read.values());
            }
        }
    }

    /** {@return the time the first video, else audio, stream of a file begins at, with the priming of a sound} */
    private static double begins(Reading reading, Path file) throws Exception {
        for (var type : List.of("video", "audio")) {
            var index = reading.stream(type, 0);
            if (index >= 0 && !reading.packets(index).isEmpty()) {
                return reading.start(file, index);
            }
        }
        return 0;
    }

    private static List<String> titles(Reading reading) {
        return reading.chapters().stream().map(chapter -> String.valueOf(Json.at(chapter, "tags", "title"))).toList();
    }

    private static final java.util.regex.Pattern CUE = java.util.regex.Pattern.compile("(\\d+):(\\d+):(\\d+),(\\d+)");

    /**
     * {@return the texts ffmpeg shows of a subtitle stream, numbered, without markup, and for how many seconds each}
     */
    private static Map<String, Double> shown(CaseRun run, Path file, int rank) throws Exception {
        var text = new String(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", file.toString(), "-map", "0:s:"
                + rank, "-f", "srt", "-"), java.nio.charset.StandardCharsets.UTF_8);
        var shown = new java.util.LinkedHashMap<String, Double>();
        for (var block : text.replace("\r", "").split("\n\n+")) {
            var lines = block.strip().split("\n", 3);
            var matcher = lines.length < 3 ? null : CUE.matcher(lines[1]);
            if (matcher == null) {
                continue;
            }
            var times = matcher.results().map(time -> Integer.parseInt(time.group(1)) * 3600 + Integer.parseInt(time
                    .group(2)) * 60 + Integer.parseInt(time.group(3)) + Integer.parseInt(time.group(4)) / 1000.0)
                    .toList();
            shown.put(shown.size() + ": " + lines[2].replaceAll("<[^>]*>|\\{[^}]*\\}", "").strip(), times.getLast()
                    - times.getFirst());
        }
        return shown;
    }

    /** {@return a tag of the file, which Ogg keeps with its stream, or {@code null}} */
    private static String tag(Reading reading, String name) {
        for (var key : List.of(name, name.toUpperCase(java.util.Locale.ROOT))) {
            if (reading.format("tags", key) != null) {
                return reading.format("tags", key);
            }
            if (reading.streams() == 1 && reading.text(0, "tags", key) != null) {
                return reading.text(0, "tags", key);
            }
        }
        return null;
    }

    private static List<Double> starts(Reading reading) {
        return reading.chapters().stream().map(chapter -> Double.parseDouble(Json.at(chapter, "start_time")
                .toString())).toList();
    }

    /** {@return the times of the cues; an empty sample of 3GPP text fills a gap} */
    private static List<Double> cues(Reading reading, int stream) {
        return reading.packets(stream).stream().filter(packet -> packet.size() > 2).map(Reading.Packet::pts).toList();
    }

    private static boolean near(List<Double> wanted, List<Double> read, double tolerance) {
        for (var index = 0; index < wanted.size() && wanted.size() == read.size(); index++) {
            if (Math.abs(wanted.get(index) - read.get(index)) > tolerance) {
                return false;
            }
        }
        return wanted.size() == read.size();
    }

    /**
     * States that a copy plays as many samples of every sound: ffmpeg's decode without the priming and the padding that
     * each file declares. Where the copy plays more, ffmpeg's copy has to play more too.
     */
    private static void lengths(CaseRun run, OutputContainer container, Path input, Path file, Path theirs,
                                Reading before, Reading after, Reading other) throws Exception {
        for (var rank = 0; before.stream("audio", rank) >= 0 && after.stream("audio", rank) >= 0; rank++) {
            var was = before.stream("audio", rank);
            var is = after.stream("audio", rank);
            if ("vorbis".equals(before.text(was, "codec_name")) && ("ogg".equals(before.format("format_name"))
                    || "ogg".equals(after.format("format_name"))) || after.text(is, "codec_name") == null) {
                // ffmpeg cuts the end of a Vorbis sound in Ogg (Reading.presented)
                continue;
            }
            if ("opus".equals(before.text(was, "codec_name")) && "mpegts".equals(before.format("format_name"))) {
                // the control header of a packet says how much of its start is left out, and ffmpeg plays that too
                continue;
            }
            var length = played(run, before, input, was);
            var now = played(run, after, file, is);
            if ("mov,mp4,m4a,3gp,3g2,mj2".equals(before.format("format_name")) && rank == 0) {
                // the same of an original in fragments: ffmpeg plays its last packet whole
                var stated = PlainSound.stated(input, "mp4/" + before.text(was, "codec_name"), (int) before.value(was,
                        "sample_rate"));
                length = stated >= 0 && stated < length ? stated : length;
            }
            // the times of Matroska are milliseconds
            var ticks = Math.max(before.tick(was), after.tick(is)) == 0.001 ? before.value(was, "sample_rate")
                    / 1000 : 0;
            // ffmpeg plays the last packet of a fragmented file whole, whatever its duration says: the file is asked
            if (container == OutputContainer.FRAGMENTED_MP4 && now > length && rank == 0) {
                var stated = PlainSound.stated(file, "mp4/" + after.text(is, "codec_name"), (int) after.value(is, "sample_rate"));
                run.measure("stated", stated);
                now = stated >= 0 && stated < now ? stated : now;
            }
            var all = Math.round(before.packets(was).size() * before.packets(was).stream().mapToDouble(
                    Reading.Packet::duration).filter(
                    duration -> duration > 0).max().orElse(0) * before.value(was, "sample_rate"));
            if (Math.abs(now - length) <= ticks) {
                run.checked("audio.length");
                continue;
            }
            // these have no field that a player follows, and MP3 has none for a sound that starts at its first sample:
            // every sample of the packets is played. Listed as differences (tools/harness/differences.tsv)
            if (now == all && (container == OutputContainer.MP3 && PlainSound.untaggable(input) || List.of(OutputContainer.WAV,
                    OutputContainer.ADTS, OutputContainer.AMR, OutputContainer.MPEG_TS).contains(container))) {
                run.expect("audio.whole-packets", false, now + " samples, of " + length + " that count");
                continue;
            }
            var them = other == null ? -1 : other.stream("audio", rank);
            var reference = them < 0 ? Long.MIN_VALUE : played(run, other, theirs, them);
            run.expect("audio.length", reference == now, length
                    + " samples were played, now " + now + ", of ffmpeg's copy " + (reference < 0 ? "nothing" : reference)
                    + ": " + (now - length) + "; the original leaves out " + left(before, was, true) + " at its start and "
                    + left(before, was, false) + " at its end, the copy " + left(after, is, true) + " and "
                    + left(after, is, false) + inside(after, is) + cause(container, input, file, before, was, now, all));
        }
    }

    /** Says where a file cuts samples out behind more than one packet: the sound then lacks them in its middle. */
    private static String inside(Reading reading, int stream) {
        var cut = reading.packets(stream).stream().filter(packet -> packet.skipEnd() > 0).count();
        return cut < 2 ? "" : ", in " + cut + " packets";
    }

    /** Says whether a copy ends where the length of the original does that its file rounds (H156). */
    private static String cause(OutputContainer container, Path input, Path file, Reading before, int stream, long now,
                                long all) throws IOException {
        var name = before.format("format_name");
        if (container == OutputContainer.MP3 && name != null && name.startsWith("matroska")) {
            return PlainSound.tag(file, all, PlainSound.rounded(input, "matroska/mp3", (int) before.value(stream,
                    "sample_rate")));
        }
        return name != null && name.startsWith("matroska") && container != OutputContainer.MATROSKA && now == PlainSound.rounded(
                input, "matroska/" + before.text(stream, "codec_name"), (int) before.value(stream, "sample_rate"))
                ? "; it ends at the rounded length of the original" : name != null && name.startsWith("matroska")
                && "mp3".equals(before.text(stream, "codec_name")) && now == PlainSound.played(input) ? PlainSound.twice(input, (int) before.value(stream,
                "sample_rate"), now) : "";
    }

    /** The samples a file says to leave out at the start or at the end of a sound. */
    private static long left(Reading reading, int stream, boolean start) {
        return reading.packets(stream).stream().mapToLong(start ? Reading.Packet::skipStart : Reading.Packet::skipEnd)
                .sum();
    }

    /** The seconds of priming at the start of a sound: a CAF states them in its packet table, the others with the packets. */
    private static double primed(Reading reading, Path file, int stream) throws IOException {
        return Math.max(left(reading, stream, true) / reading.value(stream, "sample_rate"),
                reading.packets(stream).getFirst().pts() - reading.start(file, stream));
    }

    private static long played(CaseRun run, Reading reading, Path file, int stream) throws Exception {
        if (stream == reading.stream("audio", 0) && "opus".equals(reading.text(stream, "codec_name"))) {
            // what lies in one packet ffmpeg reads wrong, and the file says how long it is
            var brief = PlainSound.brief(file);
            if (brief >= 0) {
                run.measure("brief", brief);
                return brief;
            }
        }
        var decoded = reading.decode(run, file, stream).samples();
        return decoded.length == 0 ? 0 : reading.presented(file, stream, decoded, 0)[0].length;
    }

    private static boolean ffmpeg(Path input, Path output, OutputContainer container, List<String> maps)
            throws Exception {
        var arguments = new ArrayList<>(List.of("-v", "error", "-y", "-i", input.toString()));
        arguments.addAll(maps);
        arguments.addAll(List.of("-c", "copy", "-strict", "-2"));
        arguments.addAll(AudioWriterReaderTest.muxer(container));
        arguments.add(output.toString());
        return Oracle.execute(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), null, arguments).exitCode() == 0
                && Files.size(output) > 0;
    }

    /** {@return the codecs of the video and audio streams, in order} */
    static List<String> streams(Reading reading) {
        var codecs = new ArrayList<String>();
        for (var index = 0; index < reading.streams(); index++) {
            if (!"subtitle".equals(reading.text(index, "codec_type"))
                    && !"data".equals(reading.text(index, "codec_type"))) {
                codecs.add(reading.text(index, "codec_name"));
            }
        }
        return codecs;
    }

    /** What says how a file stores a stream and not what the stream is, or is compared by its packets. */
    private static final Set<String> STORAGE = Set.of("index", "id", "codec_tag", "codec_tag_string", "time_base",
            "start_pts", "start_time", "duration_ts", "duration", "bit_rate", "max_bit_rate", "nb_frames",
            "extradata_size", "extradata_hash", "nal_length_size", "is_avc", "r_frame_rate", "ts_id", "ts_packetsize",
            "codec_long_name", "missing_streams", "view_ids_available", "view_pos_available",
            // PCM is stored in the order of bytes of the container
            "bits_per_sample",
            // the times of the packets say it for every container, this field for some
            "initial_padding", "nb_read_packets");

    static void compare(CaseRun run, OutputContainer container, Reading before, Reading after, Reading other) {
        compare(run, container, before, after, other, Integer.MAX_VALUE);
    }

    private static void compare(CaseRun run, OutputContainer container, Reading before, Reading after, Reading other,
                                int most) {
        for (var type : List.of("video", "audio")) {
            if (type.equals("video") && container.videoCodecs().isEmpty()) {
                continue;
            }
            for (var rank = 0; rank < most && before.stream(type, rank) >= 0; rank++) {
                var was = before.stream(type, rank);
                var is = after.stream(type, rank);
                var them = other == null ? -1 : other.stream(type, rank);
                run.expect(type + ".stream." + rank, is >= 0 || them < 0, type + " stream " + rank
                        + " is lost, ffmpeg copies it");
                if (is < 0) {
                    continue;
                }
                var wanted = fields(before, was);
                var ours = fields(after, is);
                var reference = them < 0 ? Map.<String, String>of() : fields(other, them);
                for (var entry : ours.entrySet()) {
                    // ffprobe does not show the name box of a track in MP4; and a colr box has to state the range, which is
                    // limited where a stream says nothing (ITU-T H.264, E.2.1)
                    if (entry.getKey().equals("tags.title") && named(before, entry.getValue()) || entry.getKey().equals(
                            "color_range") && entry.getValue().equals("tv") && container.format() == ContainerFormat.MP4) {
                        continue;
                    }
                    // of a playlist ffprobe gives a stream the title of its whole segment file, which is that of the input
                    if (entry.getKey().equals("tags.title") && String.valueOf(after.format("format_name")).equals("hls")
                            && entry.getValue().equals(tag(before, "title"))) {
                        continue;
                    }
                    // the width a Matroska file shows is that of its pixels unless it says another (RFC 9559, 5.1.4.1.28.12)
                    if (List.of("sample_aspect_ratio", "display_aspect_ratio").contains(entry.getKey()) && "1:1".equals(ours
                            .get("sample_aspect_ratio")) && !wanted.containsKey(entry.getKey())) {
                        continue;
                    }
                    // what neither the input nor ffmpeg's copy says, Smalt made up
                    if (them >= 0 && !wanted.containsKey(entry.getKey()) && !reference.containsKey(entry.getKey())) {
                        run.expect(type + "." + entry.getKey(), false, "was nothing, is " + entry.getValue()
                                + ", ffmpeg's copy adds nothing");
                    }
                }
                var right = !rightLeft(before).isEmpty() && after.warnings().stream().anyMatch(line -> line.endsWith(
                        "Unknown st3d mode value 4"));
                for (var entry : wanted.entrySet()) {
                    var field = entry.getKey();
                    if (right && field.startsWith("side.Stereo-3D.")) {
                        // the file has the right mode, which ffprobe names in its warning and shows no more of
                        continue;
                    }
                    if (field.endsWith("_aspect_ratio") && "1:1".equals(wanted.get("sample_aspect_ratio"))
                            && ours.get("sample_aspect_ratio") == null) {
                        // the pixels of a file that says nothing of their shape are square
                        continue;
                    }
                    if (field.equals("avg_frame_rate") && before.packets(was).size() < 2
                            || field.equals("channel_layout") && "aiff".equals(before.format("format_name"))) {
                        // one picture has no rate, and AIFF names no speakers: ffprobe guesses both
                        continue;
                    }
                    if (field.equals("disposition") && !marksTracks(before)) {
                        // nothing in the input says which track is the default
                        continue;
                    }
                    if (field.equals("disposition") && !marksTracksOptionally(after) && ("[" + String.join(", ",
                            java.util.stream.Stream.concat(java.util.stream.Stream.of("default"), Stream.of(
                                    entry.getValue().replaceAll("[\\[\\]]", "").split(", "))).filter(flag -> !flag
                                    .isEmpty()).sorted().distinct().toList()) + "]").equals(ours.get(field))) {
                        // a file of one track has to enable it (TrackRules.disposition)
                        continue;
                    }
                    var kept = Objects.equals(entry.getValue(), ours.get(field))
                            // HLS and DASH use the short code of a language (RFC 5646 section 4.5): fi for fin
                            || field.equals("tags.language") && ours.get(field) != null && java.util.Locale.of(
                            ours.get(field)).getISO3Language().equals(entry.getValue());
                    if (!kept && !Objects.equals(entry.getValue(), reference.get(field))) {
                        // one tool alone does not decide
                        run.measure("undecided." + type + "." + field, entry.getValue() + " -> " + ours.get(field)
                                + ", ffmpeg " + reference.get(field));
                        continue;
                    }
                    run.expect(type + "." + field, kept, "was " + entry.getValue() + ", is " + ours.get(field)
                            + ", ffmpeg's copy keeps it");
                }
                packets(run, container, type, before, was, after, is, other, them);
            }
        }
    }

    /** {@return whether a file may leave its only track unflagged: an MP4, or segments of one, may not} */
    private static boolean marksTracksOptionally(Reading reading) {
        var name = String.valueOf(reading.format("format_name"));
        return !(name.contains("mp4") && reading.streams() == 1 || name.equals("dash") || name.equals("hls"));
    }

    /** {@return whether an MP4 or MOV has a {@code name} box with a text, as the user data of a track has} */
    private static boolean named(Reading reading, String name) {
        if (!String.valueOf(reading.format("format_name")).contains("mp4")) {
            return false;
        }
        try {
            var bytes = new String(Files.readAllBytes(Path.of(reading.format("filename").toString())), java.nio.charset
                    .StandardCharsets.ISO_8859_1);
            return bytes.contains("name" + new String(name.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    java.nio.charset.StandardCharsets.ISO_8859_1));
        } catch (java.io.IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
    }

    /** {@return whether the format of a file flags its tracks: ISO base media and Matroska do} */
    private static boolean marksTracks(Reading reading) {
        var name = String.valueOf(reading.format("format_name"));
        return name.contains("mp4") || name.contains("matroska");
    }

    /** {@return the fields of a stream that describe it, its side data and tags among them} */
    private static Map<String, String> fields(Reading reading, int index) {
        var fields = new TreeMap<String, String>();
        if (reading.fields(index) instanceof Map<?, ?> all) {
            for (var entry : all.entrySet()) {
                var name = entry.getKey().toString();
                if (STORAGE.contains(name)) {
                    continue;
                }
                switch (name) {
                    case "disposition" -> {
                        var set = new TreeSet<String>();
                        ((Map<?, ?>) entry.getValue()).forEach((flag, value) -> {
                            if (value.toString().equals("1")) {
                                set.add(flag.toString());
                            }
                        });
                        fields.put(name, set.toString());
                    }
                    case "tags" -> {
                        for (var tag : List.of("language", "title", "timecode")) {
                            // Vorbis comments have names in capitals
                            var value = Json.at(entry.getValue(), tag) != null ? Json.at(entry.getValue(), tag)
                                    : Json.at(entry.getValue(), tag.toUpperCase(java.util.Locale.ROOT));
                            if (value != null && !value.equals("und")) {
                                fields.put("tags." + tag, value.toString());
                            }
                        }
                    }
                    case "side_data_list" -> {
                        for (var side : Json.list(entry.getValue())) {
                            ((Map<?, ?>) side).forEach((key, value) -> {
                                // the matrix is a dump of what the rotation says
                                if (!key.equals("side_data_type") && !key.equals("displaymatrix")) {
                                    fields.put("side." + Json.at(side, "side_data_type").toString().replace(' ', '-')
                                            + "." + key, rounded(value.toString()));
                                }
                            });
                        }
                    }
                    case "avg_frame_rate" -> fields.put(name, "%.1f".formatted(reading.value(index, name)));
                    default -> fields.put(name, entry.getValue().toString());
                }
            }
        }
        return fields;
    }

    /**
     * {@return a value, a ratio as a number of four decimals: containers store it as a float or in units of their own}
     */
    private static String rounded(String value) {
        if (!value.matches("-?\\d+/\\d+")) {
            return value;
        }
        var ratio = value.split("/");
        return "%.4f".formatted(Double.parseDouble(ratio[0]) / Double.parseDouble(ratio[1]));
    }

    /** Whether every packet of a copy comes some seconds later than in the original. */
    private static boolean late(List<Reading.Packet> wanted, List<Reading.Packet> ours, double seconds, double tolerance) {
        return java.util.stream.IntStream.range(0, ours.size()).allMatch(index -> Math.abs(ours.get(index).pts()
                - wanted.get(index).pts() - seconds) <= tolerance);
    }

    private static void packets(CaseRun run, OutputContainer container, String type, Reading before, int was,
                                Reading after, int is,
                                Reading other, int them) {
        var wanted = before.packets(was);
        var ours = after.packets(is);
        var theirs = them < 0 ? List.<Reading.Packet>of() : other.packets(them);
        if ("s302m".equals(before.text(was, "codec_name"))) {
            // SMPTE ST 302 packs the samples in frames of its own
            return;
        }
        if (String.valueOf(before.text(was, "codec_name")).startsWith("pcm_")) {
            // PCM is cut into packets by whoever reads it
            run.expect(type + ".bytes", wanted.stream().mapToLong(Reading.Packet::size).sum() == ours.stream()
                    .mapToLong(Reading.Packet::size).sum() || "s302m".equals(after.text(is, "codec_name")),
                    wanted.stream().mapToLong(Reading.Packet::size).sum() + " bytes, now " + ours.stream().mapToLong(
                            Reading.Packet::size).sum());
            return;
        }
        if (wanted.size() != ours.size()) {
            run.expect(type + ".packets", theirs.size() == ours.size(), wanted.size() + " packets, now " + ours.size()
                    + ", in ffmpeg's copy " + theirs.size());
            return;
        }
        run.expect(type + ".packets", true, "");
        // the start of the file is free, the distances are not: the first stream sets it
        var anchor = shift(before, after);
        var reference = other == null ? 0 : shift(before, other);
        // the milliseconds of a Matroska file are a rounding, off by up to one on both sides of a gap, which a
        // container with a finer clock may take back
        var tolerance = Math.max(before.tick(was), after.tick(is)) * (before.tick(was) == 0.001 ? 2 : 1) + 1e-6;
        var pts = new TrackRules.Mismatch();
        var durations = new TrackRules.Mismatch();
        var bytes = new TrackRules.Mismatch();
        var keys = new TrackRules.Mismatch();
        for (var index = 0; index < wanted.size(); index++) {
            var want = wanted.get(index);
            var got = ours.get(index);
            var them1 = index < theirs.size() ? theirs.get(index) : null;
            var kept = Math.abs(want.pts() + anchor - got.pts()) <= tolerance;
            // ffmpeg's copy decides: a time that it moves as well is one the container cannot say
            // and Smalt's moves by as much
            // the second packet of Vorbis in the block of the first: ffprobe counts it from the end of the first, which has
            // no length, as nothing plays before the second
            kept |= index == 1 && "vorbis".equals(before.text(was, "codec_name")) && Math.abs(wanted.getFirst().pts()
                    + anchor - got.pts()) <= tolerance;
            // two packets of Vorbis on the only page of an Ogg stream: ffprobe has no time for the last
            // nor for the last one where the block it counts too much for the first leaves nothing of the last before the
            // last granule position, the duration; that has to be where the original ends but for such a block, and how
            // much sound the copy plays is another rule
            if (Double.isNaN(got.pts()) && container == OutputContainer.OGG && index == wanted.size() - 1 && index > 0
                    && "vorbis".equals(before.text(was, "codec_name"))) {
                // the first block is a short one
                var block = ours.stream().mapToDouble(Reading.Packet::duration).filter(duration -> duration > 0).min().orElse(0);
                var end = after.value(is, "duration");
                // where the stream ends before its last packet begins, ffprobe prints the negative rest without its sign
                var lasts = Double.isNaN(want.duration()) || want.duration() / before.tick(was) >= 1L << 31 ? 0 : want.duration();
                kept |= Math.abs(end - ours.get(index - 1).pts() - ours.get(index - 1).duration()) <= block + tolerance
                        && Math.abs(end - want.pts() - lasts) <= block + tolerance;
            }
            pts.add(kept || Double.isNaN(got.pts()) && container == OutputContainer.OGG && wanted.size() == 2 || them1 != null && Math.abs(got.pts() - anchor - them1.pts() + reference) <= 2 * tolerance,
                    index,
                    want.pts() + anchor, got.pts());
            var same = Math.abs(want.duration() - got.duration()) <= tolerance;
            // the last packet lasts as long as the track says, not to the next one
            durations.add(same || Double.isNaN(got.duration()) || Double.isNaN(want.duration())
                    || index == wanted.size() - 1 || them1 == null || !(Math.abs(want.duration() - them1.duration())
                    <= tolerance), index, want.duration(), got.duration());
            keys.add(type.equals("audio") || want.key() == got.key() || them1 != null && them1.key() == got.key(),
                    index, want.flags(), got.flags());
            bytes.add(want.hash().equals(got.hash()) || "mpegts".equals(after.format("format_name"))
                    || container == OutputContainer.MPEG_TS || them1 == null
                    || !want.hash().equals(them1.hash()), index,
                    want.size() + " bytes", got.size() + " bytes");
        }
        // whether a time is wrong exactly where a packet has that of the packet before it
        var shared = java.util.stream.IntStream.range(1, ours.size()).allMatch(index -> ours.get(index).pts()
                == ours.get(index - 1).pts() || Math.abs(wanted.get(index).pts() + anchor - ours.get(index).pts())
                <= tolerance);
        // or by the priming in every packet of a transport stream, which has no field for it and whose copy did not take
        // it off
        var priming = wanted.isEmpty() ? 0 : -wanted.getFirst().pts();
        var primed = container == OutputContainer.MPEG_TS && priming > tolerance && late(wanted, ours, anchor + priming,
                tolerance);
        // Smalt writes the first packet of Opus into Matroska at the delay, not at zero, and reads that as its time (H129)
        var delay = "opus".equals(before.text(was, "codec_name")) && before.text(was, "initial_padding") != null
                ? before.value(was, "initial_padding") / before.value(was, "sample_rate") : 0;
        var delayed = container == OutputContainer.MPEG_TS && Math.abs(priming) <= tolerance && delay > tolerance && late(
                wanted, ours, anchor + delay, tolerance);
        pts.state(run, type + ".pts", shared ? "; each has the time of the packet before it" : primed
                ? "; each is late by the priming" : delayed ? "; each is late by the delay of Opus" : "");
        durations.state(run, type + ".packet-duration");
        keys.state(run, type + ".key-frames");
        bytes.state(run, type + ".bytes");
    }

    /** {@return by how many seconds the first video, else audio, stream of a copy is later than in the original} */
    private static double shift(Reading before, Reading after) {
        for (var type : List.of("video", "audio")) {
            var was = before.stream(type, 0);
            var is = after.stream(type, 0);
            if (was >= 0 && is >= 0 && !before.packets(was).isEmpty() && !after.packets(is).isEmpty()) {
                return after.packets(is).getFirst().pts() - before.packets(was).getFirst().pts();
            }
        }
        return 0;
    }
}
