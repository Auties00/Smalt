package com.github.auties00.smalt.harness.quality;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.IntegerAudioBuffer;
import com.github.auties00.smalt.audio.alac.AlacEncoder;
import com.github.auties00.smalt.audio.alac.AlacEncoderOptions;
import com.github.auties00.smalt.audio.flac.FlacEncoder;
import com.github.auties00.smalt.audio.flac.FlacEncoderOptions;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.audio.PerceptualDistortion;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Recipe;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/** Every audio encoder against the reference encoder of its format, both decoded by ffmpeg. */
@Tag("harness")
@Tag("harness-quality")
@DisplayName("Quality: audio")
class AudioQualityTest {
    /** The longest delay of an encoder and a decoder together that is looked for, in samples. */
    private static final int LONGEST_DELAY = 8000;

    /** The samples two sounds are aligned by. */
    private static final int ALIGNED = 8192;

    /**
     * The bands spectral band replication rebuilds at every rate here, in hertz: above the core's 5 to 9 kHz and below
     * the top of the lowest rate.
     */
    private static final int REPLICATED_FROM = 9_500;
    private static final int REPLICATED_TO = 13_000;

    private record Input(AudioCoder coder, String id, Recipe sound) {
    }

    private record Lossless(String codec, int level, String id, Recipe sound) {
    }

    /** What ffmpeg's decode of one file sounds like next to the original. */
    private record Heard(double size, PerceptualDistortion distortion, Spectra spectra) {
        Curve.Point point() {
            return new Curve.Point(size, List.of(-distortion.nmr(), -spectra.distance()));
        }
    }

    @TestFactory
    @DisplayName("at equal size a sound has no more audible noise than the reference encoder's, and no band is lost")
    Stream<DynamicTest> lossy() throws Exception {
        var cases = new ArrayList<Case<Input>>();
        for (var coder : AudioCoder.all()) {
            for (var sound : Sounds.all().entrySet()) {
                cases.add(new Case<>(coder.format(), sound.getKey(), new Input(coder, "audio:" + coder.format() + "/"
                        + sound.getKey(), sound.getValue())));
            }
        }
        return Check.of(AudioQualityTest.class).cases("audio", cases, AudioQualityTest::lossy);
    }

    private static void lossy(Input input, CaseRun run) throws Exception {
        var original = Sounds.floats(Files.readAllBytes(Corpus.file(input.sound)));
        var file = Scratch.directory("quality").resolve("sound.mka");
        var ours = new ArrayList<Heard>();
        var theirs = new ArrayList<Heard>();
        for (var setting : input.coder.settings()) {
            input.coder.encode(original, setting, file);
            ours.add(heard(input.coder, file, original, run));
            theirs.add(heard(input.coder, Corpus.file(input.coder.reference(input.sound, setting)), original, run));
        }
        Rules.qualities(run, input.id, new Curve(ours.stream().map(Heard::point).toList()),
                new Curve(theirs.stream().map(Heard::point).toList()), "nmr", "spectrum");

        // a mean hides a few bad moments, and rewards leaving out the band that is hard to code
        run.measure("disturbed", ours.stream().map(heard -> heard.distortion.disturbedFrames()).toList());
        run.measure("disturbed.reference", theirs.stream().map(heard -> heard.distortion.disturbedFrames()).toList());
        run.measure("bandwidth", ours.stream().map(heard -> heard.spectra.bandwidth()).toList());
        run.measure("bandwidth.reference", theirs.stream().map(heard -> heard.spectra.bandwidth()).toList());
        var disturbed = 0.0;
        var narrower = 0.0;
        for (var i = 0; i < ours.size(); i++) {
            disturbed = Math.max(disturbed, ours.get(i).distortion.disturbedFrames()
                    - theirs.get(i).distortion.disturbedFrames());
            narrower = Math.max(narrower, 1 - ours.get(i).spectra.bandwidth() / theirs.get(i).spectra.bandwidth());
        }
        Rules.within(run, input.id, "disturbed.more", 100 * disturbed, "% more frames with audible noise");
        Rules.within(run, input.id, "bandwidth.less", 100 * narrower, "% narrower than the reference");
        if (input.coder.replicated()) {
            var levels = ours.stream().map(heard -> heard.spectra.level(REPLICATED_FROM, REPLICATED_TO)).toList();
            run.measure("levels", levels);
            run.measure("levels.reference", theirs.stream().map(heard -> heard.spectra.level(REPLICATED_FROM,
                    REPLICATED_TO)).toList());
            Rules.within(run, input.id, "level", levels.stream().mapToDouble(Math::abs).max().orElseThrow(),
                    "dB off the level of the original in the band that is rebuilt: " + levels);
        }
    }

    /** Has ffmpeg measure the packets of a file and decode it, and compares the decode with the original. */
    private static Heard heard(AudioCoder coder, Path file, float[] original, CaseRun run) throws Exception {
        var decoded = Sounds.floats(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-c:a", coder.decoder(), "-i",
                file.toString(), "-ac", "2", "-ar", Integer.toString(Sounds.RATE), "-f", "f32le", "-"));
        var lag = lag(original, decoded);
        return new Heard(packets(file, run), PerceptualDistortion.measureInterleaved(original, decoded, 2, lag,
                Sounds.RATE), Spectra.compare(original, decoded, lag));
    }

    /** Returns the bytes of the packets of a file. */
    private static long packets(Path file, CaseRun run) throws Exception {
        return new String(run.judge(Oracle.Tool.FFPROBE, "-v", "error", "-show_entries", "packet=size", "-of",
                "csv=p=0", file.toString()), StandardCharsets.US_ASCII).lines()
                .mapToLong(line -> Long.parseLong(line.replace(",", "").strip())).sum();
    }

    /** Returns the sample of a decode that is the first of the original, by the loudest stretch of the original. */
    private static int lag(float[] original, float[] decoded) {
        var start = 0;
        var loudest = -1.0;
        for (var from = Sounds.RATE; from + 2 * ALIGNED + LONGEST_DELAY < Sounds.SAMPLES; from += ALIGNED) {
            var energy = 0.0;
            for (var i = 2 * from; i < 2 * (from + ALIGNED); i++) {
                energy += original[i] * original[i];
            }
            if (energy > loudest) {
                loudest = energy;
                start = from;
            }
        }
        var lag = 0;
        var best = Double.NEGATIVE_INFINITY;
        // a container may tell the decoder to drop the delay, but never more
        for (var candidate = 0; candidate < LONGEST_DELAY; candidate++) {
            var product = 0.0;
            var energy = 1e-12;
            for (var i = 0; i < ALIGNED && 2 * (start + candidate + i) + 1 < decoded.length; i++) {
                var before = original[2 * (start + i)] + original[2 * (start + i) + 1];
                var after = decoded[2 * (start + candidate + i)] + decoded[2 * (start + candidate + i) + 1];
                product += before * after;
                energy += after * after;
            }
            if (product / Math.sqrt(energy) > best) {
                best = product / Math.sqrt(energy);
                lag = candidate;
            }
        }
        return lag;
    }

    @TestFactory
    @DisplayName("a lossless file is not larger than the reference encoder's at the same level")
    Stream<DynamicTest> lossless() throws Exception {
        var cases = new ArrayList<Case<Lossless>>();
        for (var sound : Sounds.all().entrySet()) {
            for (var level : List.of(0, 5, 8)) {
                add(cases, "flac", level, sound.getKey(), sound.getValue());
            }
            add(cases, "alac", 0, sound.getKey(), sound.getValue());
        }
        return Check.of(AudioQualityTest.class).cases("lossless", cases, (input, run) -> {
            var planes = Sounds.words(Corpus.file(Sounds.integers(input.sound)));
            long theirs;
            if (input.codec.equals("flac")) {
                // ffprobe leaves the metadata of the file out
                theirs = packets(Corpus.file(Recipe.tool(Oracle.Tool.FLAC, "flac", List.of(Sounds.wav(input.sound)),
                        "--silent", "--force", "-" + input.level, "-o", "{out}", "{0}")), run);
            } else {
                theirs = applePackets(Corpus.file(Recipe.tool(Oracle.Tool.ALACENC, "packets",
                        List.of(Sounds.integers(input.sound)), "{0}", "2", "16", Integer.toString(Sounds.RATE), "4096",
                        "0", "{out}")));
            }
            var ours = new long[1];
            var buffer = new IntegerAudioBuffer(ChannelLayout.STEREO, Sounds.RATE, 16, planes, planes[0].length);
            try (var encoder = input.codec.equals("flac")
                    ? new FlacEncoder(FlacEncoderOptions.ofCompressionLevel(input.level).toBuilder().format(Sounds.RATE,
                            ChannelLayout.STEREO).bitsPerSample(16).build())
                    : new AlacEncoder(AlacEncoderOptions.of(Sounds.RATE, ChannelLayout.STEREO, 16))) {
                Codecs.encode(encoder, buffer, packet -> ours[0] += packet.size());
                Codecs.finish(encoder, packet -> ours[0] += packet.size());
            }
            run.measure("size", ours[0]);
            run.measure("size.reference", theirs);
            Rules.within(run, input.id, "larger", 100.0 * ours[0] / theirs - 100, "% larger than the reference");
        });
    }

    private static void add(List<Case<Lossless>> cases, String codec, int level, String name, Recipe sound) {
        var format = codec + "/level-" + level;
        cases.add(new Case<>(format, name, new Lossless(codec, level, "lossless:" + format + "/" + name, sound)));
    }

    /** Returns the bytes of the packets smalt-alacenc wrote, each after its length, after the magic cookie. */
    private static long applePackets(Path file) throws Exception {
        var data = ByteBuffer.wrap(Files.readAllBytes(file));
        data.position(4 + data.getInt());
        var size = 0L;
        while (data.hasRemaining()) {
            var length = data.getInt();
            size += length;
            data.position(data.position() + length);
        }
        return size;
    }
}
