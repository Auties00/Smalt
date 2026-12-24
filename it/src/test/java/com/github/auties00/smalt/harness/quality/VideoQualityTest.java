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
import java.util.stream.IntStream;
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

    /** A line of ffmpeg's statistics: the PSNR of the planes of a frame, or its SSIM. */
    private static final Pattern FRAME = Pattern.compile(
            "psnr_y:(\\S+) psnr_u:(\\S+) psnr_v:(\\S+)| Y:(\\S+)");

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

    /** For each frame the PSNR in dB of the luma and of luma and chroma together, and the SSIM of the luma. */
    private record Frames(List<Double> luma, List<Double> psnr, List<Double> ssim) {
        /** Returns the mean PSNR of some frames, none of which counts for more than a cap. */
        double psnr(int from, int to, double cap) {
            // capped one by one: a frame without an error must not make up for a ruined one
            return psnr.subList(from, to).stream().mapToDouble(value -> Math.min(value, cap)).average().orElseThrow();
        }

        /** Returns how far the worst of some frames is below their mean, in dB. */
        double dip(int from, int to) {
            return psnr(from, to, VISIBLE) - psnr.subList(from, to).stream().mapToDouble(value -> value).min()
                    .orElseThrow();
        }

        Curve.Point point(long size) {
            // the luma alone, whose losses the chroma could make up for, and both, so that the chroma counts
            return new Curve.Point(size, List.of(luma.stream().mapToDouble(value -> value).average().orElseThrow(),
                    structure(), psnr(0, psnr.size(), Clips.LOSSLESS)));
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
            var streams = SideBySide.map(coder.qualities(), quality -> {
                var stream = stream(coder, "q" + quality);
                coder.encode(clip, new VideoCoder.Aim.Quality(quality), stream);
                return stream;
            });
            var ours = SideBySide.map(streams, stream -> measure(coder, stream, source, clip.size(), run));
            var sizes = SideBySide.map(streams, coder::size);
            var references = new ArrayList<Path>();
            for (var quality : coder.references()) {
                references.add(Corpus.file(coder.reference(input.clip, new VideoCoder.Aim.Quality(quality))));
            }
            var theirs = SideBySide.map(references, stream -> measure(coder, stream, source, clip.size(), run));
            var reference = new ArrayList<Curve.Point>();
            for (var i = 0; i < theirs.size(); i++) {
                reference.add(theirs.get(i).point(coder.size(references.get(i))));
            }
            Rules.rates(run, input.id, new Curve(IntStream.range(0, ours.size()).mapToObj(i -> ours.get(i).point(
                    sizes.get(i))).toList()), new Curve(reference), "psnr", "ssim", "yuv");
            dips(run, input.id, ours.stream().mapToDouble(frames -> frames.dip(0, clip.size())).max().orElseThrow(),
                    theirs.stream().mapToDouble(frames -> frames.dip(0, clip.size())).max().orElseThrow());
        });
    }

    @TestFactory
    @DisplayName("at a bitrate, no part of a mixed clip falls far behind while bits are left")
    Stream<DynamicTest> bitrates() throws Exception {
        var cases = new ArrayList<Case<Rate>>();
        var codecs = new HashSet<String>();
        for (var coder : VideoCoder.all()) {
            // every speed at one bitrate, since the search changes what the rate control sees; the rest at the first
            // speed of each codec, the fastest
            add(cases, coder, HIGH, false);
            if (codecs.add(coder.codec())) {
                add(cases, coder, LOW, false);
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
        var theirs = measure(coder, rated, source, clip.size(), run);
        var own = parts(theirs, parts);
        var unspent = 1 - size / target;
        var worst = Double.NEGATIVE_INFINITY;
        var starved = Double.NEGATIVE_INFINITY;
        var gaps = new ArrayList<Double>();
        for (var part = 0; part < parts; part++) {
            var quality = parts(ours, parts).get(part);
            var gap = Math.min(own.get(part), reference.quality(part, size)) - quality;
            gaps.add(rounded(gap));
            worst = Math.max(worst, gap);
            starved = Math.max(starved, Math.min(own.get(part), reference.quality(part, target)) - quality);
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
        dips(run, input.id, IntStream.range(0, parts).mapToDouble(part -> ours.dip(part * Clips.PART, (part + 1)
                * Clips.PART)).max().orElseThrow(), IntStream.range(0, parts).mapToDouble(part -> theirs.dip(part
                * Clips.PART, (part + 1) * Clips.PART)).max().orElseThrow());
        Rules.unchanged(run, input.id, new Curve.Point(size, parts(ours, parts)), Clips.MIX, gaps);
    }

    /**
     * States that no frame is ruined, which a mean over the clip would hide: that the worst is not much farther below
     * the mean than the worst of the reference encoder.
     */
    private static void dips(CaseRun run, String id, double ours, double theirs) throws Exception {
        run.measure("dip.reference", rounded(theirs));
        Rules.within(run, id, "dip", ours - theirs, "dB farther below the mean is the worst frame (" + rounded(ours)
                + " dB) than that of the reference");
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
            means.add(frames.psnr(part * Clips.PART, (part + 1) * Clips.PART, VISIBLE));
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
        var measured = new Frames(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        for (var line : FRAME.matcher(lines).results().toList()) {
            if (line.group(1) != null) {
                measured.luma.add(Clips.plane(line.group(1)));
                // six parts luma and one of each chroma plane, as the video coding groups weigh them
                measured.psnr.add((6 * Clips.plane(line.group(1)) + Clips.plane(line.group(2))
                        + Clips.plane(line.group(3))) / 8);
            } else {
                measured.ssim.add(Double.parseDouble(line.group(4)));
            }
        }
        if (measured.psnr.size() != frames || measured.ssim.size() != frames) {
            throw new IllegalStateException("ffmpeg compared " + measured.psnr.size() + " and " + measured.ssim.size()
                    + " frames of " + frames + " of " + stream);
        }
        return measured;
    }
}
