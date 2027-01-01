package com.github.auties00.smalt.desktop.harness.edits;

import com.github.auties00.smalt.desktop.sound.SmaltAudioFormats;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.Recipe;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioSystem;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Whether the number of samples and their depth survive a write through Java Sound, to a {@code File} and to an
 * {@code OutputStream}, by the reading of ffmpeg and of the format's own tool.
 */
@Tag("harness")
@Tag("harness-edits")
@DisplayName("Edits: writing sound through Java Sound")
class JavaSoundSurvivalTest {
    /** A length that is no multiple of the frame size of a codec, so that every one of them pads. */
    private static final int SAMPLES = 50_001;

    private static final int RATE = 48_000;

    private static final List<AudioFileFormat.Type> TYPES = List.of(SmaltAudioFormats.OGG, SmaltAudioFormats.OGG_OPUS,
            SmaltAudioFormats.FLAC, SmaltAudioFormats.MP3, SmaltAudioFormats.AAC, SmaltAudioFormats.MPEG4,
            SmaltAudioFormats.MATROSKA, SmaltAudioFormats.WEBM, SmaltAudioFormats.CAF, SmaltAudioFormats.RF64);

    /** The formats that code integers of 24 bits without loss (README of smalt-desktop). */
    private static final Set<String> LOSSLESS = Set.of("FLAC", "CAF", "RF64");

    private record Input(AudioFileFormat.Type type, int bits, boolean stream) {
    }

    @TestFactory
    @DisplayName("a file has as many samples as were written, and says so where its format can")
    Stream<DynamicTest> samples() throws Exception {
        var cases = new ArrayList<Case<Input>>();
        for (var type : TYPES) {
            for (var bits : new int[]{16, 24}) {
                for (var stream : new boolean[]{false, true}) {
                    cases.add(new Case<>(type.toString().toLowerCase(java.util.Locale.ROOT).replace(' ', '-'), bits
                            + "-bit/" + (stream ? "output-stream" : "file"), new Input(type, bits, stream)));
                }
            }
        }
        return Check.of(JavaSoundSurvivalTest.class).cases("sound-write", cases, JavaSoundSurvivalTest::write);
    }

    /** A tone that rises on the left and another that falls on the right, so that each side and each moment differs. */
    private static Recipe source(int bits) {
        return Recipe.ffmpeg("wav", "-f", "lavfi", "-i", "aevalsrc=0.4*sin(2*PI*(300*t+400*t*t))|0.4*sin(2*PI*(2500*t"
                + "-700*t*t)):s=" + RATE + ":d=2,atrim=end_sample=" + SAMPLES, "-c:a", "pcm_s" + bits + "le");
    }

    private static void write(Input input, CaseRun run) throws Exception {
        var source = Corpus.file(source(input.bits()));
        var target = Files.createTempFile(Scratch.directory("edits"), "sound", "." + input.type().getExtension());
        try {
            try (var stream = AudioSystem.getAudioInputStream(source.toFile())) {
                if (stream.getFrameLength() != SAMPLES) {
                    throw new IllegalStateException("the source declares " + stream.getFrameLength() + " samples");
                }
                if (input.stream()) {
                    try (var out = Files.newOutputStream(target)) {
                        AudioSystem.write(stream, input.type(), out);
                    }
                } else {
                    AudioSystem.write(stream, input.type(), target.toFile());
                }
            }
            judge(input, target, run);
        } finally {
            Files.delete(target);
        }
    }

    private static byte[] decode(Path file, CaseRun run) throws Exception {
        return run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", file.toString(), "-f", "s16le", "-ac", "2", "-ar",
                Integer.toString(RATE), "-");
    }

    /** The most samples an encoder puts before the sound: the 2112 that Apple's QuickTime documentation gives for AAC. */
    private static final int PRIMING = 2112;

    /** The likeness below which a channel is not the one that was written; a coder at any usual rate is above 0.99. */
    private static final double LIKE = 0.9;

    /**
     * Compares the sound: sample for sample where the format has no loss, by the correlation of each channel elsewhere,
     * after the samples that a format without a field for them puts in front.
     */
    private static void contents(Input input, byte[] samples, Path target, CaseRun run) throws Exception {
        var source = Corpus.file(source(input.bits()));
        if (LOSSLESS.contains(input.type().toString())) {
            var digests = new ArrayList<String>();
            for (var file : List.of(source, target)) {
                digests.add(new String(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", file.toString(), "-c:a",
                        "pcm_s24le", "-f", "md5", "-"), StandardCharsets.US_ASCII));
            }
            run.expect("samples.same", digests.getFirst().equals(digests.getLast()), "not the samples written");
            return;
        }
        var written = decode(source, run);
        var extra = samples.length / 4 - SAMPLES;
        var most = 0.0;
        var shift = 0;
        for (var delay = 0; delay <= Math.clamp(extra, 0, PRIMING); delay++) {
            var like = Math.min(likeness(written, samples, delay, 0), likeness(written, samples, delay, 1));
            if (like > most) {
                most = like;
                shift = delay;
            }
        }
        windows(written, samples, shift, run);
        run.measure("likeness", most);
        run.expect("samples.alike", most >= LIKE, "the less alike channel has a correlation of " + most);
        // an encoder that cannot say how much it added adds its priming and what fills the last packet, and no more
        run.expect("samples.padding", extra >= 0 && extra <= PRIMING + PACKET, extra + " samples more than written");
    }

    /** The samples of the longest packet these formats have here: AAC, MP3, Opus at 20 ms and Vorbis have fewer. */
    private static final int PACKET = 1152;

    /** The samples of a window, a few milliseconds more than the longest block of a codec. */
    private static final int WINDOW = 2048;

    /** The samples of a gap that is looked for: no longer than half of 300, so that one of the windows is inside. */
    private static final int GAP = 128;

    /**
     * Compares the sound window by window, the first and the last included: its likeness, and its level within 3 dB, which
     * is half of its power and far more than any coder takes from a tone.
     */
    private static void windows(byte[] written, byte[] samples, int delay, CaseRun run) {
        var first = java.nio.ByteBuffer.wrap(written).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        var second = java.nio.ByteBuffer.wrap(samples).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        var bad = new ArrayList<String>();
        for (var start = 0; start < SAMPLES; start = start + WINDOW < SAMPLES && start + 2 * WINDOW > SAMPLES ? SAMPLES
                - WINDOW : start + WINDOW) {
            for (var channel = 0; channel < 2; channel++) {
                double product = 0;
                double a = 0;
                double b = 0;
                for (var i = start; i < Math.min(SAMPLES, start + WINDOW); i++) {
                    double x = first.get(2 * i + channel);
                    var at = 2 * (i + delay) + channel;
                    // a sample that is missing counts as silence
                    double y = at < second.limit() ? second.get(at) : 0;
                    product += x * y;
                    a += x * x;
                    b += y * y;
                }
                if (b < a / 2 || b > a * 2 || product / Math.sqrt(a * b) < LIKE) {
                    bad.add(start + (channel == 0 ? " left" : " right"));
                }
            }
        }
        // a gap too short for these windows: under 3 ms with a sixteenth of the power
        for (var start = 0; start + GAP <= SAMPLES; start += GAP) {
            for (var channel = 0; channel < 2; channel++) {
                double a = 0;
                double b = 0;
                for (var i = start; i < start + GAP; i++) {
                    var at = 2 * (i + delay) + channel;
                    a += Math.pow(first.get(2 * i + channel), 2);
                    b += at < second.limit() ? Math.pow(second.get(at), 2) : 0;
                }
                if (b < a / 16) {
                    bad.add(start + (channel == 0 ? " left, a gap" : " right, a gap"));
                }
            }
        }
        run.expect("samples.windows", bad.isEmpty(), "the sound differs in the windows that start at " + bad);
    }

    private static double likeness(byte[] written, byte[] samples, int delay, int channel) {
        var first = java.nio.ByteBuffer.wrap(written).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        var second = java.nio.ByteBuffer.wrap(samples).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        double product = 0;
        double a = 0;
        double b = 0;
        // one sample in five is enough to tell the tones, and keeps the search for the delay short
        for (var i = 0; i < SAMPLES && 2 * (i + delay) + channel < second.limit(); i += 5) {
            double x = first.get(2 * i + channel);
            double y = second.get(2 * (i + delay) + channel);
            product += x * y;
            a += x * x;
            b += y * y;
        }
        return a == 0 || b == 0 ? 0 : product / Math.sqrt(a * b);
    }

    private static void judge(Input input, Path target, CaseRun run) throws Exception {
        // 16-bit stereo; ffmpeg takes off the priming and padding the file declares
        var samples = decode(target, run);
        var decoded = samples.length / 4;
        run.measure("decoded", decoded);
        contents(input, samples, target, run);
        if (input.type() == SmaltAudioFormats.MPEG4) {
            // ffmpeg plays the last packet of an M4A file to its end, its own files too, whatever length the file gives it
            var packets = Json.list(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-show_packets",
                    target.toString()), "packets");
            var end = Long.parseLong(Json.at(packets.getLast(), "pts").toString()) + Long.parseLong(Json.at(
                    packets.getLast(), "duration").toString());
            run.expect("samples.declared", end == SAMPLES, "the last packet ends at sample " + end);
        } else {
            run.expect("samples.decoded", decoded == SAMPLES, SAMPLES + " samples became " + decoded);
        }
        if (input.type() == SmaltAudioFormats.FLAC) {
            var declared = new String(Oracle.run("metaflac", Duration.ofMinutes(1), null, List.of(
                    "--show-total-samples", target.toString())), StandardCharsets.US_ASCII).trim();
            run.expect("samples.declared", declared.equals(Integer.toString(SAMPLES)), "metaflac reads a total of "
                    + declared);
        }
        if (LOSSLESS.contains(input.type().toString())) {
            var stream = Json.at(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-show_streams",
                    target.toString()), "streams", 0);
            var raw = Json.at(stream, "bits_per_raw_sample");
            var coded = Json.at(stream, "bits_per_sample");
            var bits = raw != null && !raw.toString().equals("0") ? raw : coded;
            run.expect("depth", bits.toString().equals(Integer.toString(input.bits())), input.bits() + " bits became "
                    + bits);
        }
    }
}
