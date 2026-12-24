package com.github.auties00.smalt.harness.quality;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.IntegerAudioBuffer;
import com.github.auties00.smalt.audio.alac.AlacEncoder;
import com.github.auties00.smalt.audio.alac.AlacEncoderOptions;
import com.github.auties00.smalt.audio.flac.FlacEncoder;
import com.github.auties00.smalt.audio.flac.FlacEncoderOptions;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.audio.PerceptualDistortion;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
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
    private static final int REBUILT_FROM = 9_500;
    private static final int REBUILT_TO = 13_000;

    /**
     * The most the reference may be off the level of the original, in dB, to be a measure: half the power. It leaves
     * the band out at its lowest rate, and where a sound has next to nothing there, no encoder rebuilds that little.
     */
    private static final int REBUILT = 3;

    /** How far below its mask noise is not heard whatever the model of the masking misses, in dB. */
    private static final double INAUDIBLE = 15;

    private record Input(AudioCoder coder, String id, Recipe sound) {
    }

    private record Lossless(String codec, int level, String id, Recipe sound) {
    }

    /** What ffmpeg's decode of one file sounds like next to the original. */
    private record Heard(double size, int samples, PerceptualDistortion distortion, Spectra spectra, double echo) {
        Curve.Point point(AudioCoder coder) {
            return new Curve.Point(size, coder.judged() == AudioCoder.Judged.LEVELS
                    ? List.of(-spectra.distance()) : List.of(-spectra.distance(), -distortion.nmr(),
                    -100 * distortion.disturbedFrames(), -echo).subList(0, Double.isNaN(echo) ? 3 : 4));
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
        var coder = input.coder;
        Skip.unless(!coder.needsWindows() || System.getProperty("os.name", "").startsWith("Windows"),
                "platform:windows", "aac_mf, the HE-AAC reference, is the encoder of Windows");
        // the decoder of Windows decodes these packets as Smalt's does; no other outside decoder is installed
        Skip.unless(!input.id.equals("audio:aac/usac/" + Sounds.CENTERED), "oracle:ffmpeg-usac", "ffmpeg 8.0.1 refuses"
                + " some USAC packets whose channels are equal: Not yet implemented");
        var original = Sounds.floats(Files.readAllBytes(Corpus.file(input.sound)));
        var clicks = input.id.endsWith("/" + Sounds.CLICKS);
        var ours = SideBySide.map(coder.settings(), setting -> {
            var file = Scratch.directory("quality").resolve("sound-" + setting + ".mka");
            coder.encode(original, setting, file);
            return heard(coder, file, original, clicks, run);
        });
        var references = new ArrayList<Path>();
        for (var setting : coder.settings()) {
            references.add(Corpus.file(coder.reference(input.sound, setting)));
        }
        var theirs = SideBySide.map(references, file -> heard(coder, file, original, clicks, run));
        run.expect("complete", ours.stream().allMatch(heard -> heard.samples >= Sounds.SAMPLES), "ffmpeg decodes "
                + ours.stream().map(heard -> heard.samples).toList() + " samples after the delay, fewer than "
                + Sounds.SAMPLES);
        var noise = coder.judged() != AudioCoder.Judged.LEVELS;
        Rules.qualities(run, input.id, new Curve(ours.stream().map(heard -> heard.point(coder)).toList()),
                new Curve(theirs.stream().map(heard -> heard.point(coder)).toList()),
                // a mean ratio hides a few bad moments: the share of the frames with audible noise shows them
                noise ? List.of("spectrum", "nmr", "disturbed", "echo").subList(0, clicks ? 4 : 3)
                        : List.of("spectrum"),
                Double.POSITIVE_INFINITY, INAUDIBLE, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY);

        // and it rewards leaving out the band that is hard to code
        run.measure("bandwidth", ours.stream().map(heard -> heard.spectra.bandwidth()).toList());
        run.measure("bandwidth.reference", theirs.stream().map(heard -> heard.spectra.bandwidth()).toList());
        var narrower = 0.0;
        for (var i = 0; i < ours.size(); i++) {
            narrower = Math.max(narrower, 1 - ours.get(i).spectra.bandwidth() / theirs.get(i).spectra.bandwidth());
        }
        Rules.within(run, input.id, "bandwidth.less", 100 * narrower, "% narrower than the reference");
        if (coder.rebuilds()) {
            level(input, ours, theirs, run);
        }
    }

    /** States that the band that is rebuilt is as loud as in the sound of the reference encoder. */
    private static void level(Input input, List<Heard> ours, List<Heard> theirs, CaseRun run) throws Exception {
        var levels = ours.stream().map(heard -> heard.spectra.level(REBUILT_FROM, REBUILT_TO)).toList();
        var references = theirs.stream().map(heard -> heard.spectra.level(REBUILT_FROM, REBUILT_TO)).toList();
        run.measure("levels", levels.toString());
        run.measure("levels.reference", references.toString());
        var differences = new ArrayList<Double>();
        for (var i = 0; i < levels.size(); i++) {
            // false for NaN, a sound without anything in the band
            if (Math.abs(references.get(i)) <= REBUILT) {
                differences.add(levels.get(i) - references.get(i));
            }
        }
        run.measure("levels.compared", differences.size());
        if (levels.stream().allMatch(level -> level.isNaN())) {
            run.measure("level.none", "the sound has nothing in this band");
            return;
        }
        run.expect("level.compared", differences.size() >= 2, "the reference rebuilds the band at " + differences.size()
                + " rates only, so nothing is judged: " + references);
        if (!differences.isEmpty()) {
            Rules.within(run, input.id, "level", Math.abs(differences.stream().mapToDouble(value -> value).average()
                    .orElseThrow()), "dB off the level of the reference in the band that is rebuilt: " + differences);
            Rules.within(run, input.id, "level.rate", differences.stream().mapToDouble(Math::abs).max().orElseThrow(),
                    "dB off the level of the reference at one rate: " + differences);
        }
    }

    /** Has ffmpeg measure the packets of a file and decode it, and compares the decode with the original. */
    private static Heard heard(AudioCoder coder, Path file, float[] original, boolean clicks, CaseRun run)
            throws Exception {
        var decoded = Sounds.floats(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-xerror", "-c:a", coder.decoder(),
                "-i", file.toString(), "-ac", "2", "-ar", Integer.toString(Sounds.RATE), "-f", "f32le", "-"));
        var lag = lag(original, decoded);
        return new Heard(packets(file, run), decoded.length / 2 - lag, PerceptualDistortion.measureInterleaved(
                original, decoded, 2, lag, Sounds.RATE), Spectra.compare(original, decoded, lag),
                clicks ? echo(original, decoded, lag) : Double.NaN);
    }

    /**
     * Returns the noise in the 2 to 10 ms before each click relative to the sound there, in dB, averaged over the
     * clicks: the frames of the noise-to-mask ratio are too long to hear it.
     */
    private static double echo(float[] original, float[] decoded, int lag) {
        var sum = 0.0;
        var clicks = 0;
        for (var channel = 0; channel < 2; channel++) {
            for (var click = 1; Sounds.onset(channel, click) < Sounds.SAMPLES; click++, clicks++) {
                var noise = 0.0;
                var sound = 0.0;
                for (var i = Sounds.onset(channel, click) - Sounds.RATE / 100;
                        i < Sounds.onset(channel, click) - Sounds.RATE / 500; i++) {
                    var before = original[2 * i + channel];
                    var difference = decoded[2 * (i + lag) + channel] - before;
                    noise += difference * difference;
                    sound += before * before;
                }
                sum += 10 * StrictMath.log10((noise + 1e-12) / (sound + 1e-12));
            }
        }
        return sum / clicks;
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
    @DisplayName("a lossless file holds every sample and is not larger than the reference encoder's at the same level")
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
            var packets = new ArrayList<Packet>();
            var track = AudioTrack.builder().id(1).codec(input.codec.equals("flac") ? Codec.FLAC : Codec.ALAC)
                    .timeBase(new Rational(1, Sounds.RATE)).sampleRate(Sounds.RATE).layout(ChannelLayout.STEREO)
                    .bitsPerSample(16);
            if (input.codec.equals("flac")) {
                try (var encoder = new FlacEncoder(FlacEncoderOptions.ofCompressionLevel(input.level).toBuilder()
                        .format(Sounds.RATE, ChannelLayout.STEREO).bitsPerSample(16).build())) {
                    Codecs.encode(encoder, new IntegerAudioBuffer(ChannelLayout.STEREO, Sounds.RATE, 16, planes,
                            planes[0].length), packets::add);
                    Codecs.finish(encoder, packets::add);
                    encoder.codecConfig().ifPresent(track::codecConfig);
                }
            } else {
                // this encoder takes floating-point samples only, which hold 16 bits exactly
                var samples = new float[2][planes[0].length];
                for (var i = 0; i < samples[0].length; i++) {
                    samples[0][i] = planes[0][i] / 32768f;
                    samples[1][i] = planes[1][i] / 32768f;
                }
                try (var encoder = new AlacEncoder(AlacEncoderOptions.of(Sounds.RATE, ChannelLayout.STEREO, 16))) {
                    Codecs.encode(encoder, new AudioBuffer(ChannelLayout.STEREO, Sounds.RATE, samples,
                            samples[0].length), packets::add);
                    Codecs.finish(encoder, packets::add);
                    encoder.codecConfig().ifPresent(track::codecConfig);
                }
            }
            var file = Scratch.directory("quality").resolve("lossless.mka");
            AudioCoder.write(track.build(), packets, file);
            // a smaller file is no gain if it lost samples
            run.expect("exact", Arrays.equals(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-xerror", "-c:a",
                    input.codec, "-i", file.toString(), "-c:a", "pcm_s16le", "-f", "s16le", "-"), interleaved(planes)),
                    "ffmpeg does not decode the samples that were coded");
            var ours = packets.stream().mapToLong(Packet::size).sum();
            run.measure("size", ours);
            run.measure("size.reference", theirs);
            Rules.within(run, input.id, "larger", 100.0 * ours / theirs - 100, "% larger than the reference");
        });
    }

    private static void add(List<Case<Lossless>> cases, String codec, int level, String name, Recipe sound) {
        var format = codec + "/level-" + level;
        cases.add(new Case<>(format, name, new Lossless(codec, level, "lossless:" + format + "/" + name, sound)));
    }

    /** Returns the samples of the channels as 16-bit words, interleaved. */
    private static byte[] interleaved(int[][] planes) {
        var bytes = ByteBuffer.allocate(4 * planes[0].length).order(ByteOrder.LITTLE_ENDIAN);
        for (var i = 0; i < planes[0].length; i++) {
            bytes.putShort((short) planes[0][i]).putShort((short) planes[1][i]);
        }
        return bytes.array();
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
