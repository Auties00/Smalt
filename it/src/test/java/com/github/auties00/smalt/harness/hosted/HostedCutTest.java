package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.transcode.AudioTranscodeOptions;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * A cut means the same in every container, also of media that starts late, as HLS hands it out: one place of the media gives the same
 * pictures. A range counts as a seek and the times of the packets do, from the zero of the file, which Matroska and MP4 state; a transport stream
 * has none, and its earliest packet is zero. A range that holds nothing is an error, which names the start and the end of the media, and never an
 * empty file. The length that a reader names holds all there is to play.
 */
@Tag("harness")
@Tag("harness-hosted")
@DisplayName("Cuts of media that starts late")
class HostedCutTest {
    private static final int RATE = 25;

    /** The seconds at which the media of the made files starts, and for which it goes on. */
    private static final int LATE = 5;

    private static final int LENGTH = 6;

    /** The sound and the pictures of one file, in three containers that keep the time of a packet. */
    private static Map<String, Recipe> containers() {
        var matroska = Recipe.ffmpeg("mkv", "-f", "lavfi", "-i", "testsrc2=s=160x120:r=" + RATE + ":d=" + LENGTH, "-f", "lavfi",
                "-i", "sine=d=" + LENGTH, "-c:v", "libx264", "-bf", "0", "-g", "" + RATE, "-pix_fmt", "yuv420p", "-c:a", "aac",
                "-output_ts_offset", "" + LATE);
        var files = new LinkedHashMap<String, Recipe>();
        files.put("matroska", matroska);
        files.put("mp4", matroska.then("mp4", "-c", "copy", "-copyts"));
        files.put("mpegts", matroska.then("ts", "-c", "copy", "-copyts"));
        return files;
    }

    /** {@return the microsecond at which the first packet of a stream begins} */
    private static long begins(CaseRun run, Path file, String stream) throws Exception {
        return new String(run.judge(Oracle.Tool.FFPROBE, "-v", "error", "-select_streams", stream, "-show_entries", "packet=pts_time", "-of", "csv=p=0",
                file.toString()), StandardCharsets.UTF_8).lines().filter(line -> line.matches("[\\d.]+,*")).mapToLong(line -> Math.round(1e6 * Double
                .parseDouble(line.replace(",", "")))).min().orElseThrow();
    }

    private static List<String> pictures(CaseRun run, Path file) throws Exception {
        return new String(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", file.toString(), "-map", "0:v:0", "-fps_mode",
                "passthrough", "-f", "framemd5", "-"), StandardCharsets.UTF_8).lines().filter(line -> !line.startsWith("#"))
                .map(line -> line.substring(line.lastIndexOf(',') + 1).strip()).toList();
    }

    @TestFactory
    @DisplayName("a range keeps the same pictures of every container, or is refused by all")
    Stream<DynamicTest> ranges() throws Exception {
        // seconds behind the start of the media: before it, across it, in it, across its end and behind it
        var cases = IntStream.of(-4, -1, 0, 1, 2, 4, 15).mapToObj(from -> new Case<>("late", "place-" + from, from)).toList();
        return Check.of(HostedCutTest.class).cases("cut", cases, (from, run) -> {
            var kept = new LinkedHashMap<String, String>();
            for (var container : containers().entrySet()) {
                var zero = container.getKey().equals("mpegts") ? 0 : LATE;
                if (zero + from < 0) {
                    // no time lies before the zero of a transport stream
                    continue;
                }
                var file = Corpus.file(container.getValue());
                var all = pictures(run, file);
                // the sound begins a little before the pictures, and a transport stream counts from there
                var ahead = zero > 0 ? 0 : begins(run, file, "v:0") - begins(run, file, "a:0");
                var target = Files.createTempFile(Scratch.directory("hosted"), "cut", ".mkv");
                try {
                    try (var sink = MediaSink.of(target)) {
                        Transcoder.transcode(MediaSource.of(file), sink, TranscodeOptions.remux(OutputContainer.MATROSKA).toBuilder()
                                .audio(AudioTranscodeOptions.copy()).range((zero + from) * 1_000_000L + ahead, (zero + from + 3) * 1_000_000L + ahead).build());
                        sink.finish();
                    } catch (MediaException | IllegalArgumentException refusal) {
                        run.measure(container.getKey() + ".refusal", refusal.toString());
                        run.expect("names", names(refusal, zero) && names(refusal, zero + LENGTH), container.getKey() + ": the refusal does not name the "
                                + "media from " + zero + " to " + (zero + LENGTH) + " s: " + refusal.getMessage());
                        kept.put(container.getKey(), "refused");
                        continue;
                    }
                    List<String> left;
                    try {
                        left = pictures(run, target);
                    } catch (IllegalStateException nothing) {
                        left = List.of();
                    }
                    run.expect("empty", !left.isEmpty(), container.getKey() + ": a file without a picture, and no error");
                    var start = left.isEmpty() ? -1 : all.indexOf(left.getFirst());
                    run.expect("whole", left.isEmpty() || start >= 0 && start + left.size() <= all.size() && all.subList(start, start
                            + left.size()).equals(left), container.getKey() + ": the pictures are not a piece of the file");
                    // a copy begins at a key frame, one in a second, and the clocks of the containers round
                    kept.put(container.getKey(), left.isEmpty() ? "nothing" : "from second " + Math.round((double) start / RATE)
                            + " to " + Math.round((double) (start + left.size()) / RATE));
                } finally {
                    Files.delete(target);
                }
            }
            run.measure("kept", kept);
            run.expect("same", kept.values().stream().distinct().count() == 1, "one place is another piece in each container: " + kept);
            run.expect("refused", (from <= -3 || from >= LENGTH) == kept.containsValue("refused"), "the media lasts " + LENGTH + " s, and the range from " + from
                    + " s behind its start gives " + kept);
        });
    }

    /** {@return whether a refusal names a time, in seconds, milliseconds or microseconds, to a tenth of a second, which a sound may reach farther} */
    private static boolean names(Exception refusal, double seconds) {
        var numbers = Pattern.compile("\\d+(\\.\\d+)?").matcher(String.valueOf(refusal.getMessage()));
        while (numbers.find()) {
            var number = Double.parseDouble(numbers.group());
            for (var unit : new double[]{1, 1e3, 1e6}) {
                if (Math.abs(number / unit - seconds) <= 0.1 && (seconds > 0 || unit == 1 || number == 0)) {
                    return true;
                }
            }
        }
        return false;
    }

    @TestFactory
    @DisplayName("the length that a reader names reaches the last picture or sample")
    Stream<DynamicTest> lengths() throws Exception {
        var cases = new ArrayList<Case<Recipe>>();
        containers().forEach((name, recipe) -> cases.add(new Case<>("made", name, recipe)));
        for (var name : List.of("apple-hls-bipbop-adv-fmp4-a1-main.mp4", "apple-hls-bipbop-adv-fmp4-v2-main.mp4")) {
            cases.add(new Case<>("hosted", name, Recipe.hosted(name)));
        }
        return Check.of(HostedCutTest.class).cases("late-length", cases, (recipe, run) -> {
            var file = Corpus.file(recipe);
            long named;
            try (var demuxer = com.github.auties00.smalt.container.Containers.openDemuxer(MediaSource.of(file))) {
                named = demuxer.durationMicros();
            }
            var packets = new String(run.judge(Oracle.Tool.FFPROBE, "-v", "error", "-show_entries", "packet=pts_time,duration_time",
                    "-of", "csv=p=0", file.toString()), StandardCharsets.UTF_8).lines().filter(line -> line.matches("[\\d.]+,.*"))
                    .map(line -> line.split(",")).toList();
            var first = packets.stream().mapToDouble(fields -> Double.parseDouble(fields[0])).min().orElseThrow();
            var last = packets.stream().mapToDouble(fields -> Double.parseDouble(fields[0])).max().orElseThrow();
            var base = first;
            if (file.toString().endsWith(".ts")) {
                // Smalt counts the times of a transport stream from its first packet
                last -= first;
                base = 0;
            }
            run.measure("seconds", List.of(named / 1e6, base, last));
            run.expect("length", named / 1e6 > last - 0.001, "the reader names " + named / 1e6 + " s, and the last packet begins at "
                    + last + " s");
        });
    }
}
