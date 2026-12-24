package com.github.auties00.smalt.harness.quality;

import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.Oracle;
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

    /** The bitrates of the rate control cases in bits per second: about 0.1 and 0.25 bits a pixel. */
    private static final List<Integer> BITRATES = List.of(200_000, 500_000);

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
            var source = Corpus.file(input.clip);
            var ours = new ArrayList<Curve.Point>();
            var clip = Clips.frames(source);
            for (var stream : input.coder.encode(clip, input.coder.qualities().stream().map(VideoCoder.Aim.Quality::new)
                    .toList())) {
                ours.add(point(input.coder, stream, source, clip.size(), run));
            }
            Rules.rates(run, input.id, new Curve(ours), reference(input.coder, input.clip,
                    input.coder.references(), clip.size(), run), "psnr", "ssim");
        });
    }

    @TestFactory
    @DisplayName("at a bitrate, no part of a mixed clip falls far behind while bits are left")
    Stream<DynamicTest> bitrates() throws Exception {
        var cases = new ArrayList<Case<Rate>>();
        for (var coder : VideoCoder.all()) {
            for (var bitrate : BITRATES) {
                for (var twoPass : new boolean[]{false, true}) {
                    var name = bitrate / 1000 + "k-" + (twoPass ? "two-pass" : "one-pass");
                    cases.add(new Case<>(coder.format(), name, new Rate(coder, "bitrate:" + coder.format() + "/" + name,
                            new VideoCoder.Aim.Bitrate(bitrate, twoPass))));
                }
            }
        }
        return Check.of(VideoQualityTest.class).cases("bitrate", cases, VideoQualityTest::bitrate);
    }

    private static void bitrate(Rate input, CaseRun run) throws Exception {
        var coder = input.coder;
        var source = Corpus.file(Clips.mix());
        var clip = Clips.frames(source);
        var parts = Clips.MIX.size();
        var seconds = (double) clip.size() / Clips.RATE;
        var target = input.aim.bits() * seconds / 8;
        var stream = coder.encode(clip, List.of(input.aim)).getFirst();
        var size = coder.size(stream);
        var ours = measure(coder, stream, source, clip.size(), run);

        // at a constant quality the bits go where the content needs them: what a rate control should come close to
        var points = new ArrayList<Curve.Point>();
        for (var quality : ladder(coder)) {
            var file = Corpus.file(coder.reference(Clips.mix(), quality));
            var frames = measure(coder, file, source, clip.size(), run);
            points.add(new Curve.Point(coder.size(file), parts(frames, parts)));
        }
        var reference = new Curve(points);

        run.measure("target", target);
        run.measure("size", size);
        // a decoder's buffer absorbs what the last pictures are over; a clip cannot be further off for longer
        var allowed = input.aim.twoPass() ? SECOND_PASS : BUFFER / seconds;
        run.expect("bitrate", size <= target * (1 + allowed), String.format(Locale.ROOT,
                "%d bytes, more than %.0f and the %.0f%% a buffer of %.0f s allows", size, target, 100 * allowed,
                BUFFER));
        var unspent = 1 - size / target;
        var worst = Double.NEGATIVE_INFINITY;
        var starved = Double.NEGATIVE_INFINITY;
        var gaps = new ArrayList<Double>();
        for (var part = 0; part < parts; part++) {
            var quality = Math.min(VISIBLE, parts(ours, parts).get(part));
            var gap = Math.min(VISIBLE, reference.quality(part, size)) - quality;
            gaps.add(Math.round(gap * 100) / 100.0);
            worst = Math.max(worst, gap);
            starved = Math.max(starved, Math.min(VISIBLE, reference.quality(part, target)) - quality);
        }
        run.measure("parts", Clips.MIX);
        run.measure("parts.psnr", parts(ours, parts).stream().map(value -> Math.round(value * 100) / 100.0).toList());
        run.measure("parts.gap", gaps);
        Rules.within(run, input.id, "part", worst, "dB behind the reference at equal total size in one part of "
                + Clips.MIX + ": " + gaps);
        run.measure("unspent", Math.round(unspent * 1000) / 1000.0);
        run.measure("starved", Math.round(starved * 100) / 100.0);
        run.expect("unspent", unspent <= limit(input, "unspent") || starved <= limit(input, "starved"),
                String.format(Locale.ROOT, "%.0f%% of the bits unspent while a part is %.1f dB behind what the"
                        + " reference reaches with them", 100 * unspent, starved));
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

    private static Curve reference(VideoCoder coder, Recipe clip, List<Integer> qualities, int frames, CaseRun run)
            throws Exception {
        var points = new ArrayList<Curve.Point>();
        for (var quality : qualities) {
            points.add(point(coder, Corpus.file(coder.reference(clip, quality)), Corpus.file(clip), frames, run));
        }
        return new Curve(points);
    }

    private static Curve.Point point(VideoCoder coder, Path stream, Path source, int frames, CaseRun run)
            throws Exception {
        var measured = measure(coder, stream, source, frames, run);
        return new Curve.Point(coder.size(stream), List.of(measured.psnr(0, frames), measured.structure()));
    }

    /** Has ffmpeg decode a stream and compare every frame with that of the source. */
    private static Frames measure(VideoCoder coder, Path stream, Path source, int frames, CaseRun run)
            throws Exception {
        // the frames pair by their order, since a raw stream has no times; each filter prints a line for a frame
        var lines = new String(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-threads", "1", "-c:v", coder.decoder(),
                "-i", stream.toString(), "-i", source.toString(), "-filter_complex_threads", "1", "-filter_complex",
                "[0:v]" + Clips.SAMPLES + ",split[a][b];[1:v]" + Clips.SAMPLES + ",split[c][d];"
                        + "[a][c]psnr=stats_file=-:shortest=1[x];[b][d]ssim=stats_file=-:shortest=1[y]",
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
