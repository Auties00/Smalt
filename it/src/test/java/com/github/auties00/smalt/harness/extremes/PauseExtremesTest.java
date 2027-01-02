package com.github.auties00.smalt.harness.extremes;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.track.TrackKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Gaps in the time of a transport stream. One forwards is a pause, as a camera or a recorder leaves it, however long it is:
 * every packet keeps the time the file gives it. Another timeline begins only where the stream marks it, with a
 * discontinuity_indicator (ISO/IEC 13818-1 section 2.4.3.5), or where the time goes back.
 */
@Tag("harness")
@Tag("harness-extremes")
@DisplayName("Extremes: pauses in a transport stream")
class PauseExtremesTest {
    /** The pictures, and how many come before the pause: in the middle of a group of pictures. */
    private static final int PICTURES = 30;

    private static final int BEFORE = 13;

    /**
     * A file with a pause.
     *
     * @param encoder the encoder of ffmpeg
     * @param reordered whether pictures are decoded in another order than they are shown in
     * @param millis the length of the pause
     * @param sound whether the sound pauses too
     */
    record Pause(String encoder, boolean reordered, int millis, boolean sound) {
        String name() {
            return encoder.substring(3) + (reordered ? "-reordered-" : "-in-order-") + millis + "ms-" + (sound ? "both" : "picture");
        }
    }

    @TestFactory
    @DisplayName("every packet after a pause has the time ffprobe finds")
    Stream<DynamicTest> pauses() throws Exception {
        var cases = new ArrayList<Case<Pause>>();
        for (var encoder : List.of("libx264", "libx265")) {
            for (var reordered : List.of(true, false)) {
                // on each side of ten seconds, which readers take for the longest step of one timeline, and an hour
                for (var millis : List.of(2_000, 9_500, 10_500, 3_600_000)) {
                    for (var sound : List.of(true, false)) {
                        // an hour of sound beside a picture that stands still shows nothing more
                        if (sound || millis < 3_600_000) {
                            var pause = new Pause(encoder, reordered, millis, sound);
                            cases.add(new Case<>("mpeg-ts", pause.name(), pause));
                        }
                    }
                }
            }
        }
        return Check.of(PauseExtremesTest.class).cases("pause", cases, (pause, run) -> {
            var file = Scratch.directory("extremes").resolve("pause-" + pause.name() + ".ts");
            encode(pause, file);
            var millis = new ArrayList<List<Double>>();
            try (var source = MediaSource.of(file); var demuxer = Containers.openDemuxer(source)) {
                var tracks = demuxer.tracks();
                for (var _ : tracks) {
                    millis.add(new ArrayList<>());
                }
                for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    for (var index = 0; index < tracks.size(); index++) {
                        if (tracks.get(index).id() == packet.trackId()) {
                            var base = tracks.get(index).timeBase();
                            millis.get(index).add(packet.pts() * 1000.0 * base.numerator() / base.denominator());
                        }
                    }
                }
                // ffprobe counts from the start of the clock, Smalt from the packet shown first
                var zero = Double.NaN;
                for (var kind : List.of(TrackKind.VIDEO, TrackKind.AUDIO)) {
                    var answer = run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-select_streams", kind == TrackKind.VIDEO ? "v" : "a",
                            "-show_entries", "packet=pts_time", "-of", "json", file.toString());
                    var theirs = Json.list(answer, "packets").stream().map(packet -> 1000 * Double.parseDouble(Json.at(packet, "pts_time")
                            .toString())).toList();
                    var index = 0;
                    while (tracks.get(index).kind() != kind) {
                        index++;
                    }
                    var ours = millis.get(index);
                    run.expect(kind.name().toLowerCase(Locale.ROOT) + ".count", ours.size() == theirs.size(), "Smalt reads " + ours.size()
                            + " packets, ffprobe " + theirs.size());
                    if (kind == TrackKind.VIDEO) {
                        zero = theirs.getFirst() - ours.getFirst();
                    }
                    var worst = 0.0;
                    var first = -1;
                    for (var at = 0; at < Math.min(ours.size(), theirs.size()); at++) {
                        var late = ours.get(at) - theirs.get(at) + zero;
                        // a sound packet has the time of its samples in one and of its transport packet in the other
                        if (Math.abs(late) > 1 && first < 0) {
                            first = at;
                        }
                        worst = Math.abs(late) > Math.abs(worst) ? late : worst;
                    }
                    run.expect(kind.name().toLowerCase(Locale.ROOT) + ".time", first < 0, "from packet " + first + " on the times are off, by up to "
                            + Math.round(worst) + " ms");
                }
            }
            Files.delete(file);
        });
    }

    /**
     * Two recordings one after the other in a file.
     *
     * @param codec the encoder of the pictures
     * @param millis how much later the second one starts than the first, negative for earlier
     * @param marked whether the stream marks its start as a discontinuity
     */
    record Joined(String codec, int millis, boolean marked) {
        String name() {
            return codec.substring(3) + (millis < 0 ? "-back-" : "-forward-") + Math.abs(millis) + "ms-" + (marked ? "marked" : "unmarked");
        }

        /** Whether the second one goes on where the first ended, its own times being of another clock. */
        boolean anew() {
            return marked || millis < 0;
        }
    }

    @TestFactory
    @DisplayName("a second recording is a pause later, or goes on where the stream says that its clock is another one")
    Stream<DynamicTest> joined() throws Exception {
        var cases = new ArrayList<Case<Joined>>();
        for (var codec : List.of("libx264", "libx265")) {
            for (var marked : List.of(true, false)) {
                for (var millis : List.of(5_000, 20_000, 3_600_000, -20_000, -3_600_000)) {
                    var joined = new Joined(codec, millis, marked);
                    cases.add(new Case<>("mpeg-ts", joined.name(), joined));
                }
            }
        }
        return Check.of(PauseExtremesTest.class).cases("joined", cases, (joined, run) -> {
            var directory = Scratch.directory("extremes");
            var parts = new ArrayList<Path>();
            var file = directory.resolve("joined-" + joined.name() + ".ts");
            var bytes = new java.io.ByteArrayOutputStream();
            // both start late enough for the other to start earlier
            for (var start : List.of(4_000_000, 4_000_000 + joined.millis())) {
                var part = directory.resolve("joined-" + joined.name() + "-" + parts.size() + ".ts");
                recording(joined.codec(), start / 1000.0, part);
                var content = Files.readAllBytes(part);
                if (!parts.isEmpty() && joined.marked()) {
                    mark(content);
                }
                bytes.writeBytes(content);
                parts.add(part);
            }
            Files.write(file, bytes.toByteArray());
            var ours = smalt(file);
            var shifts = new ArrayList<Double>();
            var ends = new ArrayList<Double>();
            var starts = new ArrayList<Double>();
            for (var kind : List.of(TrackKind.VIDEO, TrackKind.AUDIO)) {
                var name = kind.name().toLowerCase(Locale.ROOT);
                // each part by itself: what ffprobe says of the whole file is measured below
                var first = ffprobe(run, parts.get(0), kind);
                var second = ffprobe(run, parts.get(1), kind);
                var times = ours.get(kind);
                run.expect(name + ".count", times.size() == first.size() + second.size(), "Smalt reads " + times.size() + " packets, the parts have "
                        + first.size() + " and " + second.size());
                if (times.size() != first.size() + second.size()) {
                    continue;
                }
                var before = shift(times.subList(0, first.size()), first);
                var after = shift(times.subList(first.size(), times.size()), second);
                run.expect(name + ".within", before[1] <= 1 && after[1] <= 1, "the distances within a recording are off by " + before[1] + " and "
                        + after[1] + " ms");
                shifts.add(after[0] - before[0]);
                ends.add(times.subList(0, first.size()).stream().mapToDouble(Double::doubleValue).max().orElseThrow());
                starts.add(times.subList(first.size(), times.size()).stream().mapToDouble(Double::doubleValue).min().orElseThrow());
                var whole = ffprobe(run, file, kind);
                run.measure("ffprobe." + name + ".step", whole.size() == times.size() ? Math.round(whole.get(first.size()) - whole.get(first.size()
                        - 1)) : -1);
            }
            if (shifts.size() == 2) {
                run.expect("together", Math.abs(shifts.get(0) - shifts.get(1)) <= 1, "the pictures of the second recording are moved by " + shifts
                        .get(0) + " ms, its sound by " + shifts.get(1));
                if (joined.anew()) {
                    var gap = Math.min(starts.get(0), starts.get(1)) - Math.max(ends.get(0), ends.get(1));
                    // the last packet lasts some time itself, and the two tracks do not end together
                    run.expect("goes-on", gap > -200 && gap < 500, "the second recording starts " + Math.round(gap) + " ms after the first ended");
                } else {
                    run.expect("pause", Math.abs(shifts.get(0)) <= 1, "the second recording is " + Math.round(shifts.get(0))
                            + " ms off its time in the file");
                }
            }
            Files.delete(file);
            for (var part : parts) {
                Files.delete(part);
            }
        });
    }

    /** {@return the times of the packets of each kind in milliseconds, in the order of the file} */
    private static java.util.Map<TrackKind, List<Double>> smalt(Path file) throws Exception {
        var millis = new java.util.EnumMap<TrackKind, List<Double>>(TrackKind.class);
        try (var source = MediaSource.of(file); var demuxer = Containers.openDemuxer(source)) {
            var tracks = new java.util.HashMap<Integer, com.github.auties00.smalt.track.Track>();
            for (var track : demuxer.tracks()) {
                tracks.put(track.id(), track);
                millis.put(track.kind(), new ArrayList<>());
            }
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                var track = tracks.get(packet.trackId());
                millis.get(track.kind()).add(packet.pts() * 1000.0 * track.timeBase().numerator() / track.timeBase().denominator());
            }
        }
        return millis;
    }

    private static List<Double> ffprobe(com.github.auties00.smalt.testkit.harness.CaseRun run, Path file, TrackKind kind) throws Exception {
        var answer = run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-select_streams", kind == TrackKind.VIDEO ? "v" : "a", "-show_entries",
                "packet=pts_time", "-of", "json", file.toString());
        return Json.list(answer, "packets").stream().map(packet -> 1000 * Double.parseDouble(Json.at(packet, "pts_time").toString())).toList();
    }

    /** {@return how much later the first time is than that of the judge, and by how much any other one differs from that} */
    private static double[] shift(List<Double> ours, List<Double> theirs) {
        var shift = ours.getFirst() - theirs.getFirst();
        var worst = 0.0;
        for (var at = 0; at < ours.size(); at++) {
            worst = Math.max(worst, Math.abs(ours.get(at) - theirs.get(at) - shift));
        }
        return new double[]{shift, worst};
    }

    private static void recording(String codec, double start, Path file) throws Exception {
        var arguments = new ArrayList<>(List.of("-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=64x64:rate=25", "-f", "lavfi", "-i",
                "sine=440:sample_rate=48000:duration=1.2", "-frames:v", Integer.toString(PICTURES), "-c:v", codec, "-threads", "1", "-bf", "2"));
        if (codec.equals("libx265")) {
            arguments.addAll(List.of("-x265-params", "log-level=none:bframes=2"));
        }
        arguments.addAll(List.of("-c:a", "aac", "-muxdelay", "0", "-output_ts_offset", Double.toString(start), file.toString()));
        Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), arguments);
    }

    /** Sets the discontinuity_indicator of the first packet with a program clock reference, where the new clock starts. */
    private static void mark(byte[] stream) {
        for (var at = 0; at < stream.length; at += 188) {
            var adaptation = (stream[at + 3] & 0x20) != 0 && stream[at + 4] != 0;
            if (adaptation && (stream[at + 5] & 0x10) != 0) {
                stream[at + 5] |= (byte) 0x80;
                return;
            }
        }
        throw new IllegalStateException("no program clock reference");
    }

    private static void encode(Pause pause, Path file) throws Exception {
        var later = "+" + pause.millis() / 1000.0 + "/TB";
        var arguments = new ArrayList<>(List.of("-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=64x64:rate=25", "-f", "lavfi", "-i",
                "sine=440:sample_rate=48000:duration=" + (pause.sound() ? 1.2 : 1.2 + pause.millis() / 1000.0), "-frames:v", Integer.toString(PICTURES),
                "-vf", "setpts=if(gte(N\\," + BEFORE + ")\\,PTS" + later + "\\,PTS)", "-af", pause.sound() ? "asetpts=if(gte(T\\,"
                        + BEFORE / 25.0 + ")\\,PTS" + later + "\\,PTS)" : "anull", "-fps_mode", "passthrough", "-c:v", pause.encoder(), "-threads", "1",
                "-bf", pause.reordered() ? "3" : "0", "-g", "100"));
        if (pause.encoder().equals("libx265")) {
            arguments.addAll(List.of("-x265-params", "log-level=none:keyint=100:bframes=" + (pause.reordered() ? 3 : 0)));
        }
        arguments.addAll(List.of("-c:a", "aac", "-muxdelay", "0", file.toString()));
        Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), arguments);
    }
}
