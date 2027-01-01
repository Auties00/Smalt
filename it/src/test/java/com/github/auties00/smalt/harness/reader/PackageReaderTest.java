package com.github.auties00.smalt.harness.reader;

import com.github.auties00.smalt.container.packaging.Packager;
import com.github.auties00.smalt.container.packaging.PackagingOptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Harmless;
import com.github.auties00.smalt.testkit.harness.Reading;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.transcode.OutputContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * What the packager writes, read by ffprobe through the playlist or the manifest: the packets and the fields of the
 * input, next to ffmpeg's own presentation of it, and the durations of the playlist against the pictures.
 */
@Tag("harness")
@Tag("harness-reader")
@DisplayName("Second reader: the packager")
class PackageReaderTest {
    /** A kind of presentation. */
    private enum Kind {
        HLS_TS(PackagingOptions.hls(), OutputContainer.MPEG_TS),
        HLS_CMAF(PackagingOptions.hlsCmaf(), OutputContainer.FRAGMENTED_MP4),
        HLS_PACKED_AUDIO(PackagingOptions.hlsPackedAudio(), OutputContainer.ADTS),
        DASH(PackagingOptions.dash(), OutputContainer.FRAGMENTED_MP4),
        DASH_ON_DEMAND(PackagingOptions.dashOnDemand(), OutputContainer.FRAGMENTED_MP4),
        DASH_WEBM(PackagingOptions.dashWebm(), OutputContainer.WEBM);

        private final PackagingOptions options;
        private final OutputContainer container;

        Kind(PackagingOptions options, OutputContainer container) {
            this.options = options.toBuilder().segmentMicros(1_000_000).build();
            this.container = container;
        }
    }

    /**
     * One presentation.
     *
     * @param input the file
     * @param kind the kind of presentation
     */
    record Presented(Recipe input, Kind kind) {
    }

    private static List<Case<Presented>> presentations() {
        var cases = new ArrayList<Case<Presented>>();
        for (var file : Rich.files()) {
            for (var kind : Kind.values()) {
                cases.add(new Case<>(kind.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-') + "/from-"
                        + file.format().replace('/', '-'), file.name(), new Presented(file.input(), kind)));
            }
        }
        return cases;
    }

    @TestFactory
    @DisplayName("a presentation is read as its input")
    Stream<DynamicTest> presentation() throws Exception {
        return Check.of(PackageReaderTest.class).cases("package", presentations(), PackageReaderTest::present);
    }

    private static void present(Presented presented, CaseRun run) throws Exception {
        var input = Corpus.file(presented.input());
        var kind = presented.kind();
        var before = Reading.of(run, input);
        var name = "package-" + Integer.toHexString(presented.input().toString().hashCode()) + "-" + kind;
        var directory = Scratch.directory("reader").resolve(name);
        TimedReaderTest.clear(directory);
        var theirs = Scratch.directory("reader").resolve(name + "-ffmpeg");
        TimedReaderTest.clear(theirs);
        var written = ffmpeg(input, theirs, kind);
        String entry;
        try {
            var result = Packager.pack(input, directory, kind.options);
            entry = result.manifest().or(result::masterPlaylist).orElseGet(() -> result.files().stream()
                    .filter(file -> file.endsWith(".m3u8")).findFirst().orElseThrow());
        } catch (MediaException.Unsupported | IllegalArgumentException refused) {
            run.measure("refused", refused.toString());
            run.expect(RemuxReaderTest.unregistered(kind.container, before, refused.toString()) ? "refusal.unregistered"
                            : "refusal",
                    !written || !RemuxReaderTest.streams(before).equals(RemuxReaderTest.streams(
                            Reading.of(
                            run, theirs.resolve(entry(kind))))),
                    "ffmpeg presents it, Smalt refuses: " + refused);
            return;
        }
        Reading after = Reading.of(run, directory.resolve(entry), "-allowed_extensions", "ALL");
        var other = written ? Reading.of(run, theirs.resolve(entry(kind))) : null;
        if (kind.name().startsWith("DASH") || kind == Kind.HLS_CMAF) {
            // ffprobe stops reading a manifest before its end, those of ffmpeg too, and moves the times of CMAF
            after = after.timed(parts(run, directory));
            other = other == null ? null : other.timed(parts(run, theirs));
        }
        if (kind == Kind.HLS_PACKED_AUDIO && after.stream("audio", 0) >= 0 && !packed(run, directory).isEmpty()) {
            // ffprobe gives the packets of the later segments the time of an earlier one: each starts at its ID3 tag
            // (RFC 8216 section 3.4)
            var parts = new ArrayList<Reading>();
            if (after.stream("video", 0) >= 0) {
                parts.add(after.only(after.stream("video", 0)));
            }
            parts.add(Reading.appended(packed(run, directory)));
            after = after.timed(parts);
        }
        var control = new ArrayList<>(before.warnings());
        if (other != null) {
            control.addAll(other.warnings());
        }
        control.addAll(Harmless.of(after, input));
        control.addAll(RemuxReaderTest.rightLeft(before));
        Reading.expectQuiet(run, "warning", after.warnings(), control);
        RemuxReaderTest.compare(run, kind.container, before, after, other);
        if (before.stream("video", 0) >= 0 && !"mpegts".equals(before.format("format_name"))
                && kind.container != OutputContainer.MPEG_TS
                && kind.container != OutputContainer.ADTS) {
            // a transport stream starts its clock anywhere; the others start as the input does
            var starts = first(after) - first(before);
            run.expect("start", Math.abs(starts) <= Math.max(before.tick(before.stream("video", 0)), after.tick(after
                    .stream("video", 0))) + 0.001 || other != null && Math.abs(starts - first(other) + first(before))
                    <= 0.001, "the pictures start " + starts + " s later than in the input");
        }
        if (kind == Kind.DASH_ON_DEMAND) {
            index(run, directory);
        }
        if (kind.name().startsWith("HLS")) {
            durations(run, directory, before.stream("video", 0) >= 0);
        } else {
            presentation(run, directory.resolve(entry), after);
            timeline(run, directory.resolve(entry));
        }
        if (kind == Kind.HLS_PACKED_AUDIO && before.stream("video", 0) >= 0 && before.stream("audio", 0) >= 0) {
            synchronous(run, directory, before);
        }
    }

    private static List<Reading> packed(CaseRun run, Path directory) throws Exception {
        List<Path> files;
        try (var walk = Files.walk(directory)) {
            files = walk.filter(file -> Files.isRegularFile(file) && !file.toString().matches(".*\\.(ts|m3u8|vtt)"))
                    .sorted().toList();
        }
        var parts = new ArrayList<Reading>();
        for (var file : files) {
            parts.add(Reading.of(run, file).from(timestamp(Files.readAllBytes(file))));
        }
        return parts;
    }

    private static double first(Reading reading) {
        return reading.packets(reading.stream("video", 0)).stream().mapToDouble(Reading.Packet::pts).min()
                .orElse(Double.NaN);
    }

    /** States that the segment index of every file says when its subsegments start and how long they are. */
    private static void index(CaseRun run, Path directory) throws Exception {
        List<Path> files;
        try (var walk = Files.walk(directory)) {
            files = walk.filter(file -> file.toString().endsWith(".mp4")).sorted().toList();
        }
        for (var file : files) {
            var subsegments = com.github.auties00.smalt.testkit.harness.Fragments.index(file);
            run.expect("index.known", !subsegments.isEmpty(), file.getFileName() + " has no segment index");
            var clock = new Clock();
            var end = 0.0;
            for (var subsegment : subsegments) {
                clock.starts(run, "index", file.getFileName().toString(), subsegment.start(), subsegment.key(),
                        subsegment.end(), subsegment.said(), Math.max(subsegment.tick(), 0.001) + 1e-5, 0);
                end = subsegment.said() + subsegment.length();
            }
            clock.ends(run, "index", file.getFileName().toString(), end);
        }
    }

    private static List<Reading> parts(CaseRun run, Path directory) throws Exception {
        var parts = new ArrayList<Reading>();
        for (var stream : stitched(directory)) {
            parts.add(Reading.of(run, stream));
        }
        // the pictures first, as in the manifest
        parts.sort(java.util.Comparator.comparing(part -> part.stream("video", 0) < 0));
        return parts;
    }

    /** Joins the initialization segment and the media segments of every representation, and returns the files. */
    private static List<Path> stitched(Path directory) throws Exception {
        List<Path> files;
        try (var walk = Files.walk(directory)) {
            files = walk.filter(Files::isRegularFile).filter(file -> !file.toString().matches(
                    ".*\\.(mpd|m3u8|vtt)")).sorted()
                    .toList();
        }
        var joined = new java.util.TreeMap<String, List<Path>>();
        for (var file : files) {
            // r0_video_init.mp4 and r0_video_00001.m4s of Smalt; init-stream0.m4s and chunk-stream0-00001.m4s, or
            // init.mp4 and index0.m4s, of ffmpeg
            joined.computeIfAbsent(file.getFileName().toString().replaceFirst("_(init|\\d+)\\.\\w+$", "")
                    .replaceFirst("^(init|chunk)-(stream\\d+).*", "$2").replaceFirst("^(init|index\\d+)\\..*",
                            "whole"), name ->
                    new ArrayList<>()).add(file);
        }
        var streams = new ArrayList<Path>();
        for (var entry : joined.entrySet()) {
            var whole = Scratch.directory("reader").resolve("stitched-" + entry.getKey().replaceFirst("\\.\\w+$", "")
                    + ".bin");
            try (var out = Files.newOutputStream(whole)) {
                for (var file : entry.getValue().stream().sorted(java.util.Comparator.comparing((Path file) -> !file
                        .getFileName().toString().contains("init")).thenComparing(Path::toString)).toList()) {
                    out.write(Files.readAllBytes(file));
                }
            }
            streams.add(whole);
        }
        return streams;
    }

    /** {@return the longest packet, by its duration or by the gap to the next where ffprobe has none} */
    private static double longest(List<Reading.Packet> packets) {
        var longest = packets.stream().mapToDouble(Reading.Packet::duration).filter(Double::isFinite).max().orElse(0);
        var times = packets.stream().mapToDouble(Reading.Packet::pts).sorted().toArray();
        for (var index = 1; longest == 0 && index < times.length; index++) {
            longest = Math.max(longest, times[index] - times[index - 1]);
        }
        return longest;
    }

    private static final java.util.regex.Pattern LENGTH = java.util.regex.Pattern.compile(
            "mediaPresentationDuration=\"PT(?:(\\d+)H)?(?:(\\d+)M)?([\\d.]+)S\"");

    /** States that a DASH manifest is as long as its packets (ISO/IEC 23009-1 section 5.3.1.2), within a packet. */
    private static void presentation(CaseRun run, Path manifest, Reading after) throws Exception {
        var matcher = LENGTH.matcher(Files.readString(manifest));
        run.expect("manifest.duration.known", matcher.find(), "the manifest has no mediaPresentationDuration");
        var hours = matcher.group(1) == null ? 0 : Integer.parseInt(matcher.group(1));
        var minutes = matcher.group(2) == null ? 0 : Integer.parseInt(matcher.group(2));
        var length = hours * 3600 + minutes * 60 + Double.parseDouble(matcher.group(3));
        var end = 0.0;
        var longest = 0.0;
        for (var index = 0; index < after.streams(); index++) {
            var frame = longest(after.packets(index));
            for (var packet : after.packets(index)) {
                end = Math.max(end, packet.pts() + (Double.isFinite(packet.duration()) ? packet.duration() : frame));
            }
            longest = Math.max(longest, frame);
        }
        run.expect("manifest.duration", Math.abs(length - end) <= Math.max(longest, 0.05), "the manifest says "
                + length + " s, the packets end at " + end);
    }

    private static final java.util.regex.Pattern REPRESENTATION = java.util.regex.Pattern.compile(
            "(?s)<Representation id=\"([^\"]*)\".*?</Representation>");
    private static final java.util.regex.Pattern ENTRY = java.util.regex.Pattern.compile("<S ([^>]*)/>");

    /**
     * States that every segment starts where the timeline of the manifest says (ISO/IEC 23009-1 section 5.3.9.6), and
     * that the last one ends there, counted from the first.
     */
    private static void timeline(CaseRun run, Path manifest) throws Exception {
        var representations = REPRESENTATION.matcher(Files.readString(manifest));
        while (representations.find()) {
            var id = representations.group(1);
            var text = representations.group();
            if (!text.contains("<SegmentTimeline>")) {
                run.measure("timeline." + id, "none");
                continue;
            }
            var scale = Double.parseDouble(attribute(text, "timescale", null));
            var media = attribute(text, "media", null);
            var number = Integer.parseInt(attribute(text, "startNumber", "1"));
            var map = manifest.resolveSibling(attribute(text, "initialization", null).replace("$RepresentationID$",
                    id));
            var clock = new Clock();
            var time = 0L;
            var count = 0;
            for (var entries = ENTRY.matcher(text); entries.find(); ) {
                var fields = " " + entries.group(1);
                time = Long.parseLong(attribute(fields, "t", Long.toString(time)));
                var repeats = Integer.parseInt(attribute(fields, "r", "0"));
                for (var repeat = 0; repeat <= repeats; repeat++, count++) {
                    var name = "%s".formatted(media.replace("$RepresentationID$", id).replace("$Number%05d$",
                            "%05d".formatted(number + count)).replace("$Number$", Integer.toString(number + count)));
                    var segment = segment(run, map, manifest.resolveSibling(name));
                    clock.starts(run, "timeline", name, segment, time / scale);
                    time += Long.parseLong(attribute(fields, "d", null));
                }
            }
            clock.ends(run, "timeline", id, time / scale);
            try (var files = Files.list(manifest.toAbsolutePath().getParent())) {
                var held = files.filter(file -> file.getFileName().toString().startsWith(id + "_") && !file.toString()
                        .contains("_init.")).count();
                run.expect("timeline.count", held == count, count + " segments, " + held + " files");
            }
        }
    }

    private static String attribute(String text, String name, String absent) {
        var matcher = java.util.regex.Pattern.compile("[ \\n]" + name + "=\"([^\"]*)\"").matcher(text);
        if (!matcher.find()) {
            if (absent == null) {
                throw new IllegalStateException("the manifest has no " + name + ": " + text);
            }
            return absent;
        }
        return matcher.group(1);
    }

    /** {@return what ffprobe reads in a segment, behind its initialization segment if there is one} */
    private static Reading segment(CaseRun run, Path map, Path segment) throws Exception {
        if (map == null) {
            return Reading.of(run, segment);
        }
        var whole = Scratch.directory("reader").resolve("segment.bin");
        try (var out = Files.newOutputStream(whole)) {
            out.write(Files.readAllBytes(map));
            out.write(Files.readAllBytes(segment));
        }
        return Reading.of(run, whole);
    }

    /** The times of the segments of one stream, against those that a playlist or a manifest gives. */
    private static final class Clock {
        private double origin = Double.NaN;
        private double key;
        private double offset;
        private double floor;
        private boolean byPicture = true;
        private boolean byKey = true;
        private double end = Double.NaN;
        private double slack;

        /** States that a segment starts at a time. */
        private void starts(CaseRun run, String rule, String name, Reading reading, double time) {
            // the clock of WebM counts the priming, and ffprobe takes it off
            floor = String.valueOf(reading.format("format_name")).contains("webm") ? Double.NEGATIVE_INFINITY : 0;
            var video = reading.stream("video", 0);
            var packets = reading.packets(video >= 0 ? video : reading.stream("audio", 0));
            // the earliest picture, which with an open group is not the key frame a segment starts with
            var start = packets.stream().mapToDouble(Reading.Packet::pts).min().orElseThrow();
            var frame = longest(packets);
            // a playlist has microseconds, the packets the ticks of their container
            var tolerance = Math.max(reading.tick(video >= 0 ? video : reading.stream("audio", 0)), 0.001) + 1e-5;
            var end = packets.stream().mapToDouble(packet -> packet.pts() + (Double.isFinite(packet.duration())
                    ? packet.duration() : frame)).max().orElseThrow();
            // a transport stream and WebM do not say how long the last packet is
            starts(run, rule, name, start, packets.getFirst().pts(), end, time, tolerance, String.valueOf(reading
                    .format("format_name")).contains("mp4") ? 0 : frame);
        }

        private void starts(CaseRun run, String rule, String name, double start, double first, double last, double time,
                            double tolerance, double unknown) {
            if (Double.isNaN(origin)) {
                // the priming before time zero is not played, and not in the playlist
                start = Math.max(floor, start);
                origin = start;
                key = Math.max(floor, first);
                offset = time;
            }
            // with an open group, pictures that lead the key frame are shown before it: a segment may be taken to start
            // with either, the same one in the whole playlist
            byPicture &= Math.abs(start - origin - time + offset) <= tolerance;
            byKey &= Math.abs(Math.max(floor, first) - key - time + offset) <= tolerance;
            run.expect(rule, byPicture || byKey, name + " starts at " + (start - origin) + " s, it says "
                    + (time - offset));
            end = last;
            slack = tolerance + unknown;
        }

        /** States that the last segment ends at a time. */
        private void ends(CaseRun run, String rule, String name, double time) {
            if (!Double.isNaN(end)) {
                run.expect(rule + ".last", Math.abs(end - origin - time + offset) <= slack, name + " ends at "
                        + (time - offset) + " s, its packets at " + (end - origin));
            }
        }
    }

    /** States that packed audio starts as long before or after the pictures as in the input, by its ID3 time. */
    private static void synchronous(CaseRun run, Path directory, Reading before) throws Exception {
        List<Path> files;
        try (var walk = Files.walk(directory)) {
            files = walk.filter(Files::isRegularFile).sorted().toList();
        }
        var sound = Double.NaN;
        var pictures = Double.NaN;
        for (var file : files) {
            var name = file.toString();
            if (name.endsWith(".ts") && Double.isNaN(pictures)) {
                var reading = Reading.of(run, file);
                if (reading.stream("video", 0) < 0 || reading.packets(reading.stream("video", 0)).isEmpty()) {
                    // ffprobe reads no AV1 in a transport stream
                    return;
                }
                pictures = reading.packets(reading.stream("video", 0)).stream().mapToDouble(Reading.Packet::pts).min()
                        .orElseThrow();
            } else if (!name.endsWith(".ts") && !name.endsWith(".m3u8") && Double.isNaN(sound)) {
                sound = timestamp(Files.readAllBytes(file));
            }
        }
        if (Double.isNaN(sound)) {
            // PCM has no packed form, and is in the transport stream
            return;
        }
        var wanted = before.packets(before.stream("audio", 0)).getFirst().pts() - before.packets(before.stream("video",
                0)).stream().mapToDouble(Reading.Packet::pts).min().orElseThrow();
        // two roundings of Matroska's milliseconds
        run.expect("packed.synchronous", Math.abs(sound - pictures - wanted) <= 0.0025, "the sound starts "
                + (sound - pictures) + " s after the pictures, in the input " + wanted);
    }

    private static String entry(Kind kind) {
        return kind.name().startsWith("HLS") ? "index.m3u8" : "index.mpd";
    }

    private static boolean ffmpeg(Path input, Path directory, Kind kind) throws Exception {
        var arguments = new ArrayList<>(List.of("-v", "error", "-y", "-i", input.toString(), "-map", "0:v?", "-map",
                "0:a?", "-c", "copy", "-strict", "-2"));
        arguments.addAll(switch (kind) {
            case HLS_TS -> List.of("-f", "hls", "-hls_time", "1", "-hls_list_size", "0");
            case HLS_CMAF -> List.of("-f", "hls", "-hls_time", "1", "-hls_list_size", "0", "-hls_segment_type",
                    "fmp4");
            case HLS_PACKED_AUDIO -> List.of("-f", "segment", "-segment_time", "1", "-segment_format", "adts",
                    "-segment_list", directory.resolve("index.m3u8").toString().replace('\\', '/'));
            case DASH, DASH_ON_DEMAND -> List.of("-f", "dash", "-seg_duration", "1");
            case DASH_WEBM -> List.of("-f", "dash", "-seg_duration", "1", "-dash_segment_type", "webm");
        });
        // ffmpeg looks for the directory of the segments behind the last slash of either system
        arguments.add(directory.resolve(kind == Kind.HLS_PACKED_AUDIO ? "part%d.aac" : entry(kind)).toString()
                .replace('\\', '/'));
        var result = Oracle.execute(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), null, arguments);
        return result.exitCode() == 0 && Files.exists(directory.resolve(entry(kind)));
    }

    /**
     * States that every segment starts where the durations before it in the playlist say (RFC 8216 section 4.3.2.1), by
     * ffprobe's times of its first picture, within a frame.
     */
    private static void durations(CaseRun run, Path directory, boolean pictures) throws Exception {
        List<Path> playlists;
        try (var files = Files.walk(directory)) {
            playlists = files.filter(file -> file.toString().endsWith(".m3u8")).toList();
        }
        for (var playlist : playlists) {
            var elapsed = 0.0;
            var origin = Double.NaN;
            var length = 0.0;
            var clock = new Clock();
            Path map = null;
            for (var line : Files.readAllLines(playlist)) {
                if (line.startsWith("#EXT-X-MAP")) {
                    map = playlist.resolveSibling(line.replaceFirst(".*URI=\"([^\"]*)\".*", "$1"));
                } else if (line.startsWith("#EXTINF:")) {
                    length = Double.parseDouble(line.substring(8).split(",")[0]);
                } else if (!line.startsWith("#") && !line.isBlank() && length > 0) {
                    var segment = playlist.resolveSibling(line);
                    if (line.endsWith(".vtt")) {
                        break;
                    }
                    var packed = map == null && !line.endsWith(".ts") ? timestamp(Files.readAllBytes(segment))
                            : Double.NaN;
                    if (!Double.isNaN(packed)) {
                        if (Double.isNaN(origin)) {
                            origin = packed;
                        }
                        run.expect("extinf", Math.abs(packed - origin - elapsed) <= 1e-3, line + " starts at "
                                + (packed - origin) + " s by its ID3 tag, the playlist says " + elapsed);
                        elapsed += length;
                        length = 0;
                        continue;
                    }
                    var reading = segment(run, map, segment);
                    if (reading.stream("video", 0) < 0 && (reading.stream("audio", 0) < 0 || pictures && map == null)) {
                        // the pictures set the time, and ffprobe reads no AV1 in a transport stream
                        run.measure("undecided.extinf", line);
                        break;
                    }
                    clock.starts(run, "extinf", line, reading, elapsed);
                    elapsed += length;
                    length = 0;
                }
            }
            clock.ends(run, "extinf", playlist.getFileName().toString(), elapsed);
        }
    }

    /**
     * Returns the start of a packed audio segment in seconds, by the private frame of its ID3 tag (RFC 8216 section
     * 3.4), or {@code NaN} without one. ffprobe gives the packets of the later segments the time of an earlier one.
     */
    private static double timestamp(byte[] segment) {
        var owner = "com.apple.streaming.transportStreamTimestamp\0".getBytes(java.nio.charset.StandardCharsets
                .US_ASCII);
        for (var position = 0; position + owner.length + 8 <= Math.min(segment.length, 1024); position++) {
            if (java.util.Arrays.equals(segment, position, position + owner.length, owner, 0, owner.length)) {
                return java.nio.ByteBuffer.wrap(segment).getLong(position + owner.length) / 90_000.0;
            }
        }
        return Double.NaN;
    }
}
