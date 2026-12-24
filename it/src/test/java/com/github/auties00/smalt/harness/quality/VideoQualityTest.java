package com.github.auties00.smalt.harness.quality;

import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Recipe;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Every video encoder against the reference encoder of its format, at the speed of the same class. ffmpeg decodes the
 * streams of both and measures both against the source.
 */
@Tag("harness")
@Tag("harness-quality")
@DisplayName("Quality: video")
class VideoQualityTest {
    /**
     * The quality above which a difference is not counted, in dB of PSNR: a mean squared error of one level in 8 bits,
     * where what is lost is the rounding of the samples.
     */
    private static final double VISIBLE = 48.13;

    /** The rate control's buffer of every encoder here at its defaults, in seconds. */
    private static final double BUFFER = 1;

    /** What a second pass, which knows the clip, may miss its bitrate by. */
    private static final double SECOND_PASS = 0.05;

    /** The bitrates of the rate control cases in bits per second: about 0.09 and 0.22 bits a pixel. */
    private static final int LOW = 200_000;
    private static final int HIGH = 500_000;

    private record Input(VideoCoder coder, String id, Recipe clip) {
    }

    private record Rate(VideoCoder coder, String id, VideoCoder.Aim.Bitrate aim) {
    }

    /** The luma PSNR in dB and the luma SSIM of each frame. */
    private record Frames(List<Double> psnr, List<Double> ssim) {
        double psnr(int from, int to) {
            return psnr.subList(from, to).stream().mapToDouble(value -> value).average().orElseThrow();
        }

        /** {@return the mean SSIM on a scale of decibels, {@code -10 log10(1 - ssim)}} */
        double structure() {
            var mean = ssim.stream().mapToDouble(value -> value).average().orElseThrow();
            return -10 * Math.log10(Math.max(1 - mean, 1e-6));
        }
    }

    @TestFactory
    @DisplayName("at equal quality a clip is not much larger than the reference encoder's")
    Stream<DynamicTest> curves() throws Exception {
        var cases = new ArrayList<Case<Input>>();
        for (var coder : VideoCoder.all()) {
            for (var clip : Clips.videos().entrySet()) {
                cases.add(new Case<>(coder.format(), clip.getKey(), new Input(coder, "video:" + coder.format() + "/"
                        + clip.getKey(), clip.getValue())));
            }
        }
        return Check.of(VideoQualityTest.class).cases("video", cases, (input, run) -> {
            var coder = input.coder;
            var source = Corpus.file(input.clip);
            var clip = Clips.frames(source);
            var ours = SideBySide.map(coder.qualities(), quality -> {
                var stream = stream(coder, "q" + quality);
                coder.encode(clip, new VideoCoder.Aim.Quality(quality), stream);
                return point(coder, stream, source, clip.size(), run);
            });
            var references = new ArrayList<Path>();
            for (var quality : coder.references()) {
                references.add(Corpus.file(coder.reference(input.clip, new VideoCoder.Aim.Quality(quality))));
            }
            var theirs = SideBySide.map(references, stream -> point(coder, stream, source, clip.size(), run));
            Rules.rates(run, input.id, new Curve(ours), new Curve(theirs), "psnr", "ssim");
        });
    }

    @TestFactory
    @DisplayName("at a bitrate, no part of a mixed clip falls far behind while bits are left")
    Stream<DynamicTest> bitrates() throws Exception {
        var cases = new ArrayList<Case<Rate>>();
        var codecs = new HashSet<String>();
        for (var coder : VideoCoder.all()) {
            // the rate control is the same at every speed, so the first of each codec, its fastest, stands for all
            if (codecs.add(coder.codec())) {
                add(cases, coder, LOW, false);
                add(cases, coder, HIGH, false);
                add(cases, coder, HIGH, true);
            }
        }
        return Check.of(VideoQualityTest.class).cases("bitrate", cases, VideoQualityTest::bitrate);
    }

    private static void add(List<Case<Rate>> cases, VideoCoder coder, int bitrate, boolean twoPass) {
        var name = bitrate / 1000 + "k-" + (twoPass ? "two-pass" : "one-pass");
        cases.add(new Case<>(coder.format(), name, new Rate(coder, "bitrate:" + coder.format() + "/" + name,
                new VideoCoder.Aim.Bitrate(bitrate, twoPass))));
    }

    private static void bitrate(Rate input, CaseRun run) throws Exception {
        var coder = input.coder;
        var source = Corpus.file(Clips.mix());
        var clip = Clips.frames(source);
        var parts = Clips.MIX.size();
        var seconds = (double) clip.size() / Clips.RATE;
        var target = input.aim.bits() * seconds / 8;
        var stream = stream(coder, "rate");
        coder.encode(clip, input.aim, stream);
        var size = coder.size(stream);
        var ours = measure(coder, stream, source, clip.size(), run);

        // at a constant quality the bits go where the content needs them: what a rate control should come close to
        var references = new ArrayList<Path>();
        for (var quality : ladder(coder)) {
            references.add(Corpus.file(coder.reference(Clips.mix(), new VideoCoder.Aim.Quality(quality))));
        }
        var points = SideBySide.map(references, file -> new Curve.Point(coder.size(file), parts(measure(coder, file,
                source, clip.size(), run), parts)));
        var reference = new Curve(points);

        run.measure("target", target);
        run.measure("size", size);
        // what one pass spends too much the buffer has to hold at the end of the clip
        var allowed = input.aim.twoPass() ? SECOND_PASS : BUFFER / seconds;
        run.expect("bitrate", size <= target * (1 + allowed), String.format(Locale.ROOT,
                "%d bytes, more than the %.0f asked for and %.0f%% (%s)", size, target, 100 * allowed,
                input.aim.twoPass() ? "a second pass knows the clip" : "a buffer of one second"));
        // no rate control reaches that everywhere: where the reference's own falls behind it, too, that is the measure
        var rated = Corpus.file(coder.reference(Clips.mix(), input.aim));
        run.measure("size.reference", coder.size(rated));
        var own = parts(measure(coder, rated, source, clip.size(), run), parts);
        var unspent = 1 - size / target;
        var worst = Double.NEGATIVE_INFINITY;
        var starved = Double.NEGATIVE_INFINITY;
        var gaps = new ArrayList<Double>();
        for (var part = 0; part < parts; part++) {
            var most = Math.min(VISIBLE, own.get(part));
            var quality = Math.min(VISIBLE, parts(ours, parts).get(part));
            var gap = Math.min(most, reference.quality(part, size)) - quality;
            gaps.add(rounded(gap));
            worst = Math.max(worst, gap);
            starved = Math.max(starved, Math.min(most, reference.quality(part, target)) - quality);
        }
        run.measure("parts", Clips.MIX);
        run.measure("parts.psnr", parts(ours, parts).stream().map(VideoQualityTest::rounded).toList());
        run.measure("parts.reference", own.stream().map(VideoQualityTest::rounded).toList());
        run.measure("parts.gap", gaps);
        Rules.within(run, input.id, "part", worst, "dB behind the reference at the same total size in one part of "
                + Clips.MIX + ": " + gaps);
        run.measure("unspent", rounded(unspent));
        run.measure("starved", rounded(starved));
        run.expect("unspent", unspent <= limit(input, "unspent") || starved <= limit(input, "starved"),
                String.format(Locale.ROOT, "%.0f%% of the bits unspent while a part is %.1f dB behind what the"
                        + " reference reaches with them", 100 * unspent, starved));
    }

    private static double rounded(double value) {
        return Math.round(value * 1000) / 1000.0;
    }

    private static double limit(Rate input, String rule) throws Exception {
        return Rules.limit(input.id, rule);
    }

    private static List<Double> parts(Frames frames, int parts) {
        var means = new ArrayList<Double>();
        for (var part = 0; part < parts; part++) {
            means.add(frames.psnr(part * Clips.PART, (part + 1) * Clips.PART));
        }
        return means;
    }

    /** Returns the settings of the reference encoder over a wide range of sizes. */
    private static List<Integer> ladder(VideoCoder coder) {
        return switch (coder.codec()) {
            case "h264", "hevc" -> List.of(18, 24, 30, 36, 42, 48);
            default -> List.of(5, 15, 25, 35, 45, 55, 63);
        };
    }

    private static Path stream(VideoCoder coder, String name) throws Exception {
        return Scratch.directory("quality").resolve(name + "." + coder.extension());
    }

    private static Curve.Point point(VideoCoder coder, Path stream, Path source, int frames, CaseRun run)
            throws Exception {
        var measured = measure(coder, stream, source, frames, run);
        return new Curve.Point(coder.size(stream), List.of(measured.psnr(0, frames), measured.structure()));
    }

    /** Has ffmpeg decode a stream and compare every frame with that of the source. */
    private static Frames measure(VideoCoder coder, Path stream, Path source, int frames, CaseRun run)
            throws Exception {
        // the frames pair by their order, since a raw stream has no times. Each filter prints a line for a frame; the
        // first ends with the shorter input and the second with the longer, so that both counts show a wrong one
        var lines = new String(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-xerror", "-threads", "1", "-c:v",
                coder.decoder(), "-i", stream.toString(), "-i", source.toString(), "-filter_complex_threads", "1",
                "-filter_complex",
                "[0:v]" + Clips.SAMPLES + ",split[a][b];[1:v]" + Clips.SAMPLES + ",split[c][d];"
                        + "[a][c]psnr=stats_file=-:shortest=1[x];[b][d]ssim=stats_file=-[y]",
                "-map", "[x]", "-map", "[y]", "-fps_mode", "passthrough", "-f", "null", "-"),
                StandardCharsets.UTF_8);
        var measured = new Frames(new ArrayList<>(), new ArrayList<>());
        for (var line : Pattern.compile("psnr_y:(\\S+)| Y:(\\S+)").matcher(lines).results().toList()) {
            if (line.group(1) != null) {
                // identical frames have no finite PSNR
                measured.psnr.add(line.group(1).equals("inf") ? 100 : Double.parseDouble(line.group(1)));
            } else {
                measured.ssim.add(Double.parseDouble(line.group(2)));
            }
        }
        if (measured.psnr.size() != frames || measured.ssim.size() != frames) {
            throw new IllegalStateException("ffmpeg compared " + measured.psnr.size() + " and " + measured.ssim.size()
                    + " frames of " + frames + " of " + stream);
        }
        return measured;
    }
}
