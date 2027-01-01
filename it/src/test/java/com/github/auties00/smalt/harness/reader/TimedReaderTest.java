package com.github.auties00.smalt.harness.reader;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.packaging.Packager;
import com.github.auties00.smalt.container.packaging.PackagingOptions;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.Reading;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import com.github.auties00.smalt.transcode.VideoTranscodeOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * What a file says about a moment of its pictures still says it about the same moment after an operation: splice
 * points, timed metadata, captions, time codes and chapters. TSDuck and ffprobe read the times, before and after.
 */
@Tag("harness")
@Tag("harness-reader")
@DisplayName("Second reader: timed payloads")
class TimedReaderTest {
    /** Key frames every 12 of 25 frames a second, so that a cut at 0.96 s falls on one and one at 1.1 s does not. */
    private static final Recipe FILM = Recipe.ffmpeg("ts", "-f", "lavfi", "-i", "testsrc2=size=96x64:rate=25:"
            + "duration=6", "-f", "lavfi", "-i", "sine=440:r=48000:d=6", "-c:v", "libx264", "-g", "12", "-bf", "2",
            "-sc_threshold", "0", "-pix_fmt", "yuv420p", "-c:a", "aac", "-muxrate", "1500k");

    private static final double FRAME = 1 / 25.0;

    /** A tick of the clock of a transport stream. */
    private static final double TICK = 1 / 90_000.0;

    /** The splice point of the file in ticks: 5.4 s, 4 s after the first frame. */
    private static final long SPLICE = 486_000;

    private static final Recipe SPLICED = Recipe.tool(Oracle.Tool.TSP, "ts", List.of(FILM, Recipe.java(
            "a splice at " + SPLICE, "xml", List.of(), (inputs, output) -> Files.writeString(output, """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <tsduck><splice_information_table pts_adjustment="0"><splice_insert splice_event_id="100"
                    unique_program_id="1" splice_immediate="false" out_of_network="true" pts_time="%d"><break_duration
                    auto_return="true" duration="90000"/></splice_insert></splice_information_table></tsduck>
                    """.formatted(SPLICE)))), "-I", "file", "{0}", "-P", "pmt", "--service", "1", "--add-pid",
            "600/0x86", "--add-registration", "0x43554549", "-P", "spliceinject", "--service", "1", "--files", "{1}",
            "--wait-first-batch", "--inject-count", "1", "-O", "file", "{out}");

    /** The times of the metadata after the first frame, in ticks, at no regular distance. */
    private static final List<Long> MARKS = List.of(9000L, 100_800L, 190_801L, 353_700L);

    /** An operation on a file. */
    private enum Operation {
        COPY(0, 6, 1),
        /** From a key frame. */
        CUT_COPY(0.96, 5.5, 1),
        /** From within a group of pictures. */
        CUT_ENCODE(1.1, 5.5, 1),
        ENCODE(0, 6, 1),
        SPEED(0, 6, 1.6),
        JOIN(0, 6, 1),
        PACKAGE(0, 6, 1);

        private final double start;
        private final double end;
        private final double speed;

        Operation(double start, double end, double speed) {
            this.start = start;
            this.end = end;
            this.speed = speed;
        }

        boolean encodes() {
            return this == CUT_ENCODE || this == ENCODE || this == SPEED;
        }

        /** {@return how far a time may be off: a tick for a copy, a frame for a new coding} */
        double tolerance() {
            return encodes() ? FRAME / speed : TICK + 1e-6;
        }
    }

    private static List<Case<Operation>> operations(String format, Operation... operations) {
        return Stream.of(operations).map(operation -> new Case<>(format, operation.name().toLowerCase(
                java.util.Locale.ROOT).replace('_', '-'), operation)).toList();
    }

    /** Runs an operation and returns the file to read. */
    private static Path run(Operation operation, Path input, OutputContainer container, String name) throws Exception {
        var output = Scratch.directory("reader").resolve("timed-" + name + "-" + operation + "."
                + container.extension());
        var options = TranscodeOptions.of(container).toBuilder();
        if (operation.start > 0) {
            options.range(Math.round(operation.start * 1e6), Math.round(operation.end * 1e6));
        }
        if (operation.speed != 1) {
            options.speed(operation.speed);
        }
        options.video(operation.encodes() ? VideoTranscodeOptions.encode(Codec.H264) : VideoTranscodeOptions.copy());
        switch (operation) {
            case JOIN -> Transcoder.concatFiles(List.of(input, input), output, options.build());
            case PACKAGE -> {
                var directory = Scratch.directory("reader").resolve("timed-" + name + "-package");
                clear(directory);
                Packager.pack(input, directory, PackagingOptions.hls().toBuilder().segmentMicros(1_000_000).build());
                // the segments of a presentation follow each other in one stream
                try (var out = Files.newOutputStream(output); var files = Files.walk(directory)) {
                    for (var file : files.filter(path -> path.toString().endsWith(".ts")).sorted(java.util.Comparator
                            .comparing((Path path) -> path.toString().length()).thenComparing(Path::toString))
                            .toList()) {
                        out.write(Files.readAllBytes(file));
                    }
                }
            }
            default -> Transcoder.transcode(input, output, options.build());
        }
        return output;
    }

    static void clear(Path directory) throws Exception {
        if (Files.exists(directory)) {
            try (var files = Files.walk(directory)) {
                for (var file : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.delete(file);
                }
            }
        }
        Files.createDirectories(directory);
    }

    /** {@return the presentation time of the first frame} */
    private static double first(Reading reading) {
        return reading.packets(reading.stream("video", 0)).stream().mapToDouble(Reading.Packet::pts).min()
                .orElseThrow();
    }

    /** States that every expected time is found, and nothing else. */
    private static void times(CaseRun run, String rule, List<Double> expected, List<Double> actual,
                              double tolerance) {
        run.measure(rule, actual);
        run.expect(rule + ".kept", expected.size() == actual.size(), "expected " + expected + ", found " + actual);
        for (var index = 0; index < Math.min(expected.size(), actual.size()); index++) {
            run.expect(rule + ".time", Math.abs(expected.get(index) - actual.get(index)) <= tolerance, "at "
                    + actual.get(index) + " s after the first frame, expected " + expected.get(index) + " s");
        }
    }

    /**
     * Returns where the times after the first frame of the input lie after the first frame of the output.
     *
     * @param cut the time of the frame the output starts with
     */
    private static List<Double> expected(Operation operation, double cut, List<Double> times) {
        var moved = new ArrayList<>(times.stream().filter(time -> operation.start == 0 || time >= cut
                && time < operation.end).map(time -> (time - cut) / operation.speed).toList());
        if (operation == Operation.JOIN) {
            // the second file starts where the pictures of the first end
            times.forEach(time -> moved.add(time + 6));
        }
        return moved;
    }

    /**
     * Returns the time after the first frame of the input of the picture the output starts with: a copy starts at a key
     * frame, which ffmpeg's decode of both files identifies, and a new coding at the first frame of the range.
     */
    private static double cut(Operation operation, CaseRun run, Path input, Path output) throws Exception {
        if (operation.start == 0) {
            return 0;
        }
        if (operation.encodes()) {
            // the range starts with the file, whose sound is a little earlier than its pictures
            return Math.ceil((operation.start - first(Reading.of(run, input)) + origin(Reading.of(run, input)))
                    / FRAME) * FRAME;
        }
        var index = Reading.pictures(run, input, -1).getFirst().indexOf(Reading.pictures(run, output, -1).getFirst()
                .getFirst());
        run.expect("first-picture", index >= 0, "the output starts with a picture that is not in the input");
        return index * FRAME;
    }

    /** {@return the first time of any packet} */
    private static double origin(Reading reading) {
        var first = Double.POSITIVE_INFINITY;
        for (var stream = 0; stream < reading.streams(); stream++) {
            for (var packet : reading.packets(stream)) {
                first = Math.min(first, packet.pts());
            }
        }
        return first;
    }

    @TestFactory
    @DisplayName("a splice point keeps its distance to the pictures")
    Stream<DynamicTest> splices() throws Exception {
        return Check.of(TimedReaderTest.class).cases("timed", operations("mpegts/scte35", Operation.values()),
                (operation, run) -> {
                    var input = Corpus.file(SPLICED);
                    var before = splices(run, input);
                    run.expect("input", before.size() == 1 && Math.abs(before.getFirst() - (SPLICE * TICK
                            - first(Reading.of(run, input)))) < TICK, "the input has other splices: " + before);
                    var output = run(operation, input, OutputContainer.MPEG_TS, "splice");
                    // a sample more or less of the sound may move the start of a joined file
                    times(run, "splice", expected(operation, cut(operation, run, input, output), before), splices(run,
                            output),
                            operation == Operation.JOIN ? FRAME : operation.tolerance());
                });
    }

    private static final Pattern ADJUSTMENT = Pattern.compile("pts_adjustment=\"([0-9xA-F,]+)\"");
    private static final Pattern POINT = Pattern.compile("pts_time=\"([0-9,]+)\"");

    /** {@return the times of the splice points after the first frame, by TSDuck and ffprobe} */
    private static List<Double> splices(CaseRun run, Path file) throws Exception {
        var reading = Reading.of(run, file);
        var pid = -1;
        for (var index = 0; index < reading.streams(); index++) {
            if ("scte_35".equals(reading.text(index, "codec_name"))) {
                pid = Integer.decode(reading.text(index, "id"));
            }
        }
        if (pid < 0) {
            return List.of();
        }
        var xml = new String(run.judge(Oracle.Tool.TSTABLES, "--pid", Integer.toString(pid), "--xml-output",
                "-", file.toString()), StandardCharsets.UTF_8);
        var times = new ArrayList<Double>();
        for (var table : xml.split("<splice_information_table")) {
            var adjustment = ADJUSTMENT.matcher(table);
            var point = POINT.matcher(table);
            if (adjustment.find() && point.find()) {
                // SCTE 35 section 9.6: the sum, modulo 2^33
                var time = Long.decode(adjustment.group(1).replace(",", "")) + Long.parseLong(point.group(1)
                        .replace(",", "")) & (1L << 33) - 1;
                times.add(time * TICK - first(reading));
            }
        }
        return times;
    }

    @TestFactory
    @DisplayName("ID3 and KLV metadata keeps its distance to the pictures")
    Stream<DynamicTest> metadata() throws Exception {
        var cases = new ArrayList<Case<Object[]>>();
        for (var kind : List.of("id3", "klv")) {
            for (var operation : operations("mpegts/" + kind, Operation.values())) {
                cases.add(new Case<>(operation.format(), operation.name(), new Object[]{kind, operation.input()}));
            }
        }
        return Check.of(TimedReaderTest.class).cases("timed", cases, (input, run) -> {
            var kind = (String) input[0];
            var operation = (Operation) input[1];
            var file = Corpus.file(marked(kind));
            var marks = MARKS.stream().map(mark -> mark * TICK).toList();
            // the file is Smalt's: ffprobe says first that the marks are where they should be
            times(run, "input", marks, marks(run, file, kind), TICK + 1e-6);
            var output = run(operation, file, OutputContainer.MPEG_TS, kind);
            var payloads = payloads(run, file, kind);
            run.expect("payload", payloads.size() == MARKS.size() && payloads.containsAll(payloads(run, output, kind)),
                    "the bytes changed");
            times(run, kind, expected(operation, cut(operation, run, file, output), marks), marks(run, output,
                    kind), operation == Operation.JOIN ? FRAME : operation.tolerance());
        });
    }

    /** {@return the hashes of the packets of metadata} */
    private static java.util.Set<String> payloads(CaseRun run, Path file, String kind) throws Exception {
        var reading = Reading.of(run, file);
        var hashes = new java.util.TreeSet<String>();
        for (var index = 0; index < reading.streams(); index++) {
            if ((kind.equals("id3") ? "timed_id3" : "klv").equals(reading.text(index, "codec_name"))) {
                reading.packets(index).forEach(packet -> hashes.add(packet.hash()));
            }
        }
        return hashes;
    }

    private static List<Double> marks(CaseRun run, Path file, String kind) throws Exception {
        var reading = Reading.of(run, file);
        for (var index = 0; index < reading.streams(); index++) {
            if ((kind.equals("id3") ? "timed_id3" : "klv").equals(reading.text(index, "codec_name"))) {
                var start = first(reading);
                return reading.packets(index).stream().map(packet -> packet.pts() - start).toList();
            }
        }
        return List.of();
    }

    /** Adds a track of metadata to the film. */
    private static Recipe marked(String kind) {
        return Recipe.java("the film with " + kind + " at " + MARKS, "ts", List.of(FILM), (inputs, output) -> {
            var packets = new ArrayList<Packet>();
            try (var demuxer = Containers.openDemuxer(MediaSource.of(inputs.getFirst()));
                 var sink = MediaSink.of(output); var muxer = Containers.openMuxer(OutputContainer.MPEG_TS, sink)) {
                var tracks = demuxer.tracks();
                var id = tracks.stream().mapToInt(track -> track.id()).max().orElseThrow() + 1;
                for (var track : tracks) {
                    muxer.addTrack(track);
                }
                muxer.addTrack(DataTrack.builder().id(id).timeBase(Rational.timeBaseOf(90_000)).handler(kind).build());
                for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    packets.add(packet);
                }
                var video = tracks.stream().filter(track -> track.codec() == Codec.H264).findFirst().orElseThrow();
                var start = packets.stream().filter(packet -> packet.trackId() == video.id()).mapToLong(Packet::pts)
                        .min().orElseThrow();
                var next = 0;
                for (var packet : packets) {
                    while (next < MARKS.size() && packet.trackId() == video.id()
                            && packet.dts() >= start + MARKS.get(next) - 9000) {
                        var time = start + MARKS.get(next);
                        muxer.writePacket(new Packet(id, payload(kind, next++), time, time, Packet.UNKNOWN_DURATION,
                                true));
                    }
                    muxer.writePacket(packet);
                }
                muxer.finish();
                sink.finish();
            }
        });
    }

    private static byte[] payload(String kind, int index) {
        if (kind.equals("id3")) {
            // a text frame: ID3v2.4 section 4.2
            return new byte[]{'I', 'D', '3', 4, 0, 0, 0, 0, 0, 13, 'T', 'I', 'T', '2', 0, 0, 0, 3, 0, 0, 3, 'm',
                    (byte) ('0' + index)};
        }
        // a universal key of SMPTE ST 336 and four bytes
        return new byte[]{6, 14, 43, 52, 2, 11, 1, 1, 14, 1, 3, 1, 1, 0, 0, 0, 4, 1, 2, 3, (byte) index};
    }

    @TestFactory
    @DisplayName("captions keep their distance to the pictures")
    Stream<DynamicTest> captions() throws Exception {
        return Check.of(TimedReaderTest.class).cases("timed", operations("mpegts/cea-608", Operation.COPY,
                Operation.ENCODE, Operation.SPEED, Operation.PACKAGE), (operation, run) -> {
                    // three seconds with one caption in the user data of the pictures
                    var input = repository("core/src/test/resources/samples/ts/h264-captions.ts");
                    var before = captions(run, input);
                    run.expect("input", !before.isEmpty(), "ffmpeg finds no caption in the input");
                    var output = run(operation, input, OutputContainer.MPEG_TS, "captions");
                    times(run, "caption", before.stream().map(time -> time / operation.speed).toList(), captions(run,
                                    output),
                            operation.encodes() ? 1 / 29.97 : TICK * 90 + 1e-6);
                });
    }

    private static Path repository(String path) {
        var directory = Path.of("").toAbsolutePath();
        while (!Files.isRegularFile(directory.resolve(path))) {
            directory = directory.getParent();
        }
        return directory.resolve(path);
    }

    /** {@return the times at which ffmpeg's decoder shows a caption, after the first frame} */
    private static List<Double> captions(CaseRun run, Path file) throws Exception {
        var reading = Reading.of(run, file);
        var copy = Scratch.directory("reader").resolve("captions.ts");
        Files.copy(file, copy, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        // the path of a filter argument: no drive letter, whose colon it would have to escape
        var name = Path.of("").toAbsolutePath().relativize(copy.toAbsolutePath()).toString().replace('\\', '/');
        var answer = run.ask(Oracle.Tool.FFPROBE, "-v", "warning", "-f", "lavfi", "-i", "movie=" + name
                + "[out+subcc]", "-select_streams", "s", "-show_entries", "packet=pts_time", "-of", "json");
        var times = new ArrayList<Double>();
        for (var packet : Json.list(Json.parse(new String(answer.stdout(), StandardCharsets.UTF_8)), "packets")) {
            times.add(Double.parseDouble(Json.at(packet, "pts_time").toString()) - first(reading));
        }
        return times;
    }

    @TestFactory
    @DisplayName("chapters keep their distance to the pictures")
    Stream<DynamicTest> chapters() throws Exception {
        var cases = new ArrayList<Case<Object[]>>();
        for (var container : List.of(OutputContainer.MP4, OutputContainer.MOV, OutputContainer.MATROSKA)) {
            for (var operation : List.of(Operation.COPY, Operation.CUT_COPY, Operation.CUT_ENCODE, Operation.SPEED,
                    Operation.JOIN)) {
                cases.add(new Case<>(MuxReaderTest.name(container) + "/chapters", operation.name().toLowerCase(
                        java.util.Locale.ROOT).replace('_', '-'), new Object[]{container, operation}));
            }
        }
        return Check.of(TimedReaderTest.class).cases("timed", cases, (input, run) -> {
            var container = (OutputContainer) input[0];
            var operation = (Operation) input[1];
            var file = Corpus.file(CHAPTERS);
            var before = chapters(run, file);
            // the sound starts up to one packet of 1024 samples before the pictures
            times(run, "input", List.of(0.0, 1.5, 2.777), before, 1024 / 48_000.0 + 0.001 + 1e-6);
            var output = run(operation, file, container, "chapters-" + MuxReaderTest.name(container));
            var expected = new ArrayList<Double>();
            var found = chapters(run, output);
            var hidden = first(Reading.of(run, output));
            if (operation == Operation.CUT_COPY && hidden < -FRAME) {
                // an edit list hides the pictures from the key frame to the start of the range, which is time zero
                var shown = found.stream().map(time -> time + hidden).toList();
                run.expect("chapter.first", !shown.isEmpty() && Math.abs(shown.getFirst()) <= 0.002, "no chapter starts"
                        + " with the output: " + shown);
                var clock = first(Reading.of(run, file));
                expected.add(0.0);
                before.stream().map(time -> time + clock - operation.start).filter(time -> time > 0).forEach(
                        expected::add);
                times(run, "chapter", expected, shown, 0.002 + 1e-6);
                return;
            }
            if (operation.start > 0) {
                // the chapter the cut falls in starts with the output, whose edit list may hide the pictures from the
                // key frame to the start of the range
                run.expect("chapter.first", !found.isEmpty() && Math.abs(found.getFirst()) <= 0.48, "no chapter starts"
                        + " with the output: " + found);
                expected.add(found.isEmpty() ? 0 : found.getFirst());
            }
            expected.addAll(expected(operation, cut(operation, run, file, output), before));
            // chapters are stored in milliseconds
            times(run, "chapter", expected, found, operation == Operation.JOIN ? FRAME : Math.max(operation
                    .tolerance(), 0.002 + 1e-6));
        });
    }

    private static final Recipe CHAPTERS = Recipe.tool(Oracle.Tool.FFMPEG, "mkv", List.of(FILM, Recipe.java(
            "chapters at 0, 1.5 and 2.777", "txt", List.of(), (inputs, output) -> Files.writeString(output,
                    ";FFMETADATA1\n[CHAPTER]\nTIMEBASE=1/1000\nSTART=0\nEND=1500\ntitle=A\n[CHAPTER]\nTIMEBASE=1/1000\n"
                            + "START=1500\nEND=2777\ntitle=B\n[CHAPTER]\nTIMEBASE=1/1000\nSTART=2777\nEND=6000\n"
                            + "title=C\n"))), "-v", "error", "-y", "-i", "{0}", "-i", "{1}", "-map", "0",
            "-map_metadata", "1", "-map_chapters", "1", "-c", "copy", "{out}");

    private static List<Double> chapters(CaseRun run, Path file) throws Exception {
        var reading = Reading.of(run, file);
        return reading.chapters().stream().map(chapter -> Double.parseDouble(Json.at(chapter, "start_time")
                .toString()) - first(reading)).toList();
    }

    @TestFactory
    @DisplayName("the start time code goes on with the pictures")
    Stream<DynamicTest> timecodes() throws Exception {
        return Check.of(TimedReaderTest.class).cases("timed", operations("mov/timecode", Operation.COPY,
                Operation.CUT_COPY, Operation.CUT_ENCODE, Operation.JOIN), (operation, run) -> {
                    var input = Corpus.file(FILM.then("mov", "-c", "copy", "-timecode", "01:02:03:04"));
                    var output = run(operation, input, OutputContainer.MOV, "timecode");
                    var frames = 4 + (int) Math.round(operation.start * 25);
                    TrackRules.equal(run, "timecode", "01:02:%02d:%02d".formatted(3 + frames / 25, frames % 25),
                            timecode(Reading.of(run, output)));
                });
    }

    private static String timecode(Reading reading) {
        for (var index = 0; index < reading.streams(); index++) {
            if (reading.text(index, "tags", "timecode") != null) {
                return reading.text(index, "tags", "timecode");
            }
        }
        return reading.format("tags", "timecode");
    }
}
