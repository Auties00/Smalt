package com.github.auties00.smalt.desktop.harness.reader;

import com.github.auties00.smalt.desktop.sound.SmaltAudioFormats;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Harmless;
import com.github.auties00.smalt.testkit.harness.Reading;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.testkit.harness.Samples;
import com.github.auties00.smalt.testkit.harness.Sounds;
import com.github.auties00.smalt.testkit.harness.Unusual;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.UnsupportedAudioFileException;
import javax.sound.sampled.spi.AudioFileReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.ServiceLoader;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Java Sound with Smalt's providers: the files it writes, as a file, to a stream and by a conversion, read by ffprobe,
 * ffmpeg and metaflac, and its description of the files of other tools against theirs.
 */
@Tag("harness")
@Tag("harness-reader")
@DisplayName("Second reader: Java Sound")
class SoundReaderTest {
    /** A way to write a file. */
    private enum Way {FILE, STREAM, CONVERSION}

    /**
     * One written file.
     *
     * @param type the file type
     * @param codec ffmpeg's name of the codec it holds
     * @param way the way
     * @param rate the sample rate
     * @param channels the number of channels
     * @param bits the depth of the input
     * @param frames the samples of each channel
     */
    record Written(AudioFileFormat.Type type, String codec, Way way, int rate, int channels, int bits, int frames) {
    }

    private static final List<List<String>> SPEAKERS = List.of(List.of("FC"), List.of("FL", "FR"),
            List.of("FL", "FR", "FC"), List.of("FL", "FR", "BL", "BR"), List.of("FL", "FR", "FC", "BL", "BR"),
            List.of("FL", "FR", "FC", "LFE", "BL", "BR"), List.of("FL", "FR", "FC", "LFE", "BC", "SL", "SR"),
            List.of("FL", "FR", "FC", "LFE", "BL", "BR", "SL", "SR"));

    private static List<Case<Written>> written() {
        var cases = new ArrayList<Case<Written>>();
        var types = List.of(
                new Written(SmaltAudioFormats.OGG_OPUS, "opus", null, 48_000, 2, 16, 0),
                new Written(SmaltAudioFormats.OGG, "vorbis", null, 44_100, 2, 16, 0),
                new Written(SmaltAudioFormats.FLAC, "flac", null, 44_100, 2, 16, 0),
                new Written(SmaltAudioFormats.MP3, "mp3", null, 44_100, 2, 16, 0),
                new Written(SmaltAudioFormats.MPEG4, "aac", null, 48_000, 2, 16, 0),
                new Written(SmaltAudioFormats.AAC, "aac", null, 48_000, 2, 16, 0),
                new Written(SmaltAudioFormats.AMR, "amr_wb", null, 16_000, 1, 16, 0),
                new Written(SmaltAudioFormats.AMR, "amr_nb", null, 8000, 1, 16, 0),
                new Written(SmaltAudioFormats.MATROSKA, "opus", null, 48_000, 2, 16, 0),
                new Written(SmaltAudioFormats.WEBM, "opus", null, 48_000, 2, 16, 0),
                new Written(SmaltAudioFormats.CAF, "alac", null, 44_100, 2, 16, 0),
                new Written(SmaltAudioFormats.RF64, "pcm", null, 44_100, 2, 16, 0),
                new Written(AudioFileFormat.Type.AIFC, "pcm", null, 44_100, 2, 16, 0));
        for (var type : types) {
            for (var way : Way.values()) {
                if (way == Way.CONVERSION && encoding(type) == null) {
                    continue;
                }
                var lossless = List.of("flac", "alac", "pcm").contains(type.codec());
                var amr = type.codec().startsWith("amr");
                add(cases, type, way, type.rate(), type.channels(), 16, type.rate() + 37);
                for (var frames : List.of(1, 1151, 1152, 1153, 10 * type.rate())) {
                    if (frames == 1 && type.codec().equals("mp3")) {
                        // ffmpeg takes no MP3 of a single frame; LAME decodes it
                        continue;
                    }
                    add(cases, type, way, type.rate(), type.channels(), 16, frames);
                }
                if (lossless) {
                    for (var bits : List.of(8, 24, 32)) {
                        add(cases, type, way, type.rate(), type.channels(), bits, type.rate() + 37);
                    }
                }
                if (!amr) {
                    for (var channels : List.of(1, 3, 4, 5, 6, 7, 8)) {
                        if (channels > 2 && type.codec().equals("mp3")) {
                            // ISO/IEC 11172-3 has two channels: the writer mixes, as every encoder of it does
                            continue;
                        }
                        add(cases, type, way, type.rate(), channels, 16, type.rate() + 37);
                    }
                    for (var rate : List.of(8000, 32_000, 96_000)) {
                        // Opus has the one rate it is coded at
                        if ((rate != 96_000 || lossless) && !type.codec().equals("opus")) {
                            add(cases, type, way, rate, type.channels(), 16, rate + 37);
                        }
                    }
                }
            }
        }
        return cases;
    }

    private static void add(List<Case<Written>> cases, Written type, Way way, int rate, int channels, int bits,
                            int frames) {
        cases.add(new Case<>(type.type().toString().toLowerCase(Locale.ROOT).replace(' ', '-') + "/" + type.codec(),
                way.name().toLowerCase(Locale.ROOT) + "-" + rate + "Hz-" + channels + "ch-" + bits + "bit-" + frames,
                new Written(type.type(), type.codec(), way, rate, channels, bits, frames)));
    }

    /** {@return the encoding whose converted stream is a file of the type, or {@code null}} */
    private static AudioFormat.Encoding encoding(Written written) {
        var name = switch (written.codec()) {
            case "opus" -> written.type() == SmaltAudioFormats.OGG_OPUS ? "OPUS" : null;
            case "aac" -> written.type() == SmaltAudioFormats.AAC ? "AAC" : null;
            case "vorbis", "flac", "mp3", "amr_nb", "amr_wb" -> written.codec().toUpperCase(Locale.ROOT);
            default -> null;
        };
        return name == null ? null : new AudioFormat.Encoding(name);
    }

    @TestFactory
    @DisplayName("a written file is read as what was written")
    Stream<DynamicTest> write() throws Exception {
        return Check.of(SoundReaderTest.class).cases("sound-write", written(), SoundReaderTest::write);
    }

    private static void write(Written written, CaseRun run) throws Exception {
        var speakers = SPEAKERS.get(written.channels() - 1);
        var planes = Sounds.sweeps(speakers, written.rate(), written.frames(), written.bits());
        var width = written.bits() / 8;
        var bytes = new byte[written.frames() * written.channels() * width];
        for (var frame = 0; frame < written.frames(); frame++) {
            for (var channel = 0; channel < written.channels(); channel++) {
                for (var index = 0; index < width; index++) {
                    bytes[(frame * written.channels() + channel) * width + index] = (byte) (planes[channel][frame]
                            >> 8 * index);
                }
            }
        }
        var format = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, written.rate(), written.bits(),
                written.channels(), written.channels() * width, written.rate(), false);
        var input = new AudioInputStream(new ByteArrayInputStream(bytes), format, written.frames());
        var file = Scratch.directory("reader").resolve("sound-" + written.hashCode() + "." + written.type()
                .getExtension());
        Files.deleteIfExists(file);
        try {
            create(written, input, file);
        } catch (IllegalArgumentException | java.io.IOException refused) {
            // AudioSystem offers the type for the format, and the writer finds out later that it cannot
            run.expect("refusal", false, "the writer took the format and fails: " + refused);
            return;
        }
        Reading reading;
        try {
            reading = Reading.of(run, file);
        } catch (IllegalStateException unreadable) {
            var filled = filled(file);
            run.expect("read", false, "ffprobe does not read the file: " + unreadable.getMessage().lines()
                    .reduce((first, last) -> last).map(line -> line.substring(line.lastIndexOf(": ") + 2)).orElse("")
                    + (filled ? "; its header states 0 frames and sizes of 0" : ""));
            if (!filled) {
                return;
            }
            // with the numbers in their places everything else is judged as in any file
            reading = Reading.of(run, file);
        }
        judge(written, planes, speakers, reading, file, run);
    }

    /** Fills in the sizes and the frames of an AIFF-C file that states 0 for all of them; returns whether it was one. */
    private static boolean filled(Path file) throws java.io.IOException {
        var bytes = java.nio.ByteBuffer.wrap(Files.readAllBytes(file));
        var name = new String(bytes.array(), StandardCharsets.ISO_8859_1);
        if (!name.startsWith("FORM\0\0\0\0AIFC")) {
            return false;
        }
        var common = -1;
        for (var at = 12; at + 8 <= bytes.limit(); at += 8 + bytes.getInt(at + 4) + (bytes.getInt(at + 4) & 1)) {
            if (name.startsWith("COMM", at) && bytes.getInt(at + 10) == 0) {
                common = at;
            } else if (name.startsWith("SSND", at) && common > 0 && bytes.getInt(at + 4) == 0) {
                var data = bytes.limit() - at - 16;
                bytes.putInt(4, bytes.limit() - 8).putInt(at + 4, 8 + data).putInt(common + 10, data / (bytes.getShort(
                        common + 8) * ((bytes.getShort(common + 14) + 7) / 8)));
                Files.write(file, bytes.array());
                return true;
            }
        }
        return false;
    }

    private static void create(Written written, AudioInputStream input, Path file) throws Exception {
        if (written.way() == Way.CONVERSION) {
            try (var converted = AudioSystem.getAudioInputStream(encoding(written), input)) {
                Files.write(file, converted.readAllBytes());
            }
        } else if (written.way() == Way.FILE) {
            AudioSystem.write(input, written.type(), file.toFile());
        } else {
            var out = new ByteArrayOutputStream();
            AudioSystem.write(input, written.type(), out);
            Files.write(file, out.toByteArray());
        }
    }

    private static void judge(Written written, int[][] planes, List<String> speakers, Reading reading, Path file,
                              CaseRun run) throws Exception {
        var index = reading.stream("audio", 0);
        run.expect("stream", index >= 0, "ffprobe finds no audio");
        if (index < 0) {
            return;
        }
        var control = new ArrayList<>(Harmless.of(reading, file));
        control.addAll(own(written));
        if (written.codec().equals("mp3") && written.way() != Way.FILE) {
            // the Xing header has the first place and is known at the end: LAME and ffmpeg write none into a pipe
            control.add("Estimating duration from bitrate, this may be inaccurate");
        }
        Reading.expectQuiet(run, "warning", reading.warnings(), control);
        var name = reading.text(index, "codec_name");
        // ALAC has no floats and up to 24 bits here: the CAF of deeper samples is PCM, as the README says
        run.expect("codec", name.startsWith(written.codec()) || written.codec().equals("alac") && written.bits() == 32
                && name.startsWith("pcm"), "written " + written.codec() + ", ffprobe reads " + name);
        run.expect("rate", Integer.toString(written.rate()).equals(reading.text(index, "sample_rate")), "written "
                + written.rate() + ", ffprobe reads " + reading.text(index, "sample_rate"));
        run.expect("channels", Integer.toString(written.channels()).equals(reading.text(index, "channels")),
                "written " + written.channels() + ", ffprobe reads " + reading.text(index, "channels"));
        var trimmed = !List.of("AAC", "AMR").contains(written.type().toString())
                // the LAME tag at the start of an MP3 is known at its end
                && !(written.codec().equals("mp3") && written.way() != Way.FILE);
        var lossless = List.of("flac", "alac", "pcm").contains(written.codec());
        var decoded = reading.decode(run, file, index);
        Reading.expectQuiet(run, "warning", decoded.warnings(), control);
        if (decoded.samples().length == written.channels()) {
            // the channels of a Java Sound format have no names: where the file names them, each must be the one the
            // default layout of its number has at that place, else they must be in order
            var named = reading.speakers(index);
            var known = named != null && java.util.Set.copyOf(folded(named)).equals(java.util.Set.copyOf(folded(
                    speakers)));
            var expected = Sounds.scaled(planes, written.bits());
            var samples = reading.presented(file, index, decoded.samples(), written.frames());
            // where the file names the channels, the names are those of the layout Java Sound gives their number
            // ffprobe does not name the channels of a program config element, whose order the rule channel holds
            run.expect("speakers", known || named == null && (written.channels() <= 2 || written.codec().equals("aac")
                    && written.channels() == 7), "written " + speakers + ", ffprobe reads " + named);
            var order = known ? folded(named) : named == null && written.codec().equals("aac") && samples.length > 2
                    ? folded(Sounds.elements(speakers)) : null;
            Sounds.state(run, expected, folded(speakers), samples, order, trimmed,
                    lossless ? 0 : written.codec().startsWith("amr") ? Sounds.SPEECH : -1);
        }
        if (written.codec().equals("flac")) {
            var info = new String(run.judge(Oracle.Tool.METAFLAC, "--show-total-samples", "--show-md5sum",
                    "--show-bps", file.toString()), StandardCharsets.UTF_8).split("\\s+");
            run.expect("sample-count", info[0].equals(Integer.toString(written.frames())), "the stream has "
                    + written.frames() + " samples, the header says " + info[0]);
            run.expect(written.way() == Way.FILE ? "md5" : "md5.stream", !info[1].matches("0+"),
                    "the header has no MD5");
            run.expect("depth", info[2].equals(Integer.toString(written.bits())), "written " + written.bits()
                    + " bits, the header says " + info[2]);
        }
    }

    private static final java.util.Map<String, List<String>> OWN = new java.util.concurrent.ConcurrentHashMap<>();

    /** {@return what ffmpeg says about its own Opus in the container of a file} */
    private static List<String> own(Written written) throws Exception {
        if (!written.codec().equals("opus")) {
            return List.of();
        }
        var extension = written.type().getExtension();
        var known = OWN.get(extension);
        if (known == null) {
            var file = Scratch.directory("reader").resolve("own." + extension);
            Oracle.run(Oracle.Tool.FFMPEG, java.time.Duration.ofMinutes(1), List.of("-v", "error", "-y", "-f", "lavfi",
                    "-i", "sine=300:r=48000:d=0.5", "-ac", "2", "-c:a", "libopus", file.toString()));
            known = Reading.warnings(Oracle.execute(Oracle.Tool.FFMPEG, java.time.Duration.ofMinutes(1), null, List.of(
                    "-v", "warning", "-i", file.toString(), "-f", "null", "-")).stderr());
            OWN.put(extension, known);
        }
        return known;
    }

    /** {@return speakers with a lone pair of surrounds as the back pair, whichever name a tool gives it} */
    private static List<String> folded(List<String> speakers) {
        return speakers.contains("BL") ? speakers : speakers.stream().map(speaker -> speaker.equals("SL") ? "BL"
                : speaker.equals("SR") ? "BR" : speaker).toList();
    }

    @TestFactory
    @DisplayName("a file is taken by one provider and described as ffprobe describes it")
    Stream<DynamicTest> describe() throws Exception {
        var cases = new ArrayList<Case<Recipe>>();
        for (var sample : Samples.audio()) {
            cases.add(new Case<>(sample.format(), sample.options(), sample.seconds(Samples.SHORT)));
        }
        cases.addAll(Unusual.files());
        return Check.of(SoundReaderTest.class).cases("sound-describe", cases, (recipe, run) -> {
            try {
                describe(Corpus.file(recipe), run);
            } catch (java.io.IOException failed) {
                // whether a reader of the JDK threw it, or one of Smalt
                run.expect(failed.getStackTrace().length > 0 && java.util.Arrays.stream(failed.getStackTrace())
                        .noneMatch(
                        frame -> frame.getClassName().startsWith("com.github.auties00.smalt.")
                                && !frame.getClassName().contains(".harness.")) ? "system.jdk" : "system", false,
                        "AudioSystem fails with " + failed);
            }
        });
    }

    private static final Pattern MAPPED = Pattern.compile("Stream #0:(\\d+)(?:\\[[^\\]]*\\])?(?:\\([^)]*\\))? -> #0:0");

    private static void describe(Path file, CaseRun run) throws Exception {
        var takers = new ArrayList<String>();
        for (var reader : ServiceLoader.load(AudioFileReader.class)) {
            try {
                reader.getAudioFileFormat(file.toFile());
                takers.add(reader.getClass().getSimpleName());
            } catch (UnsupportedAudioFileException declined) {
                // another provider's
            } catch (java.io.IOException failed) {
                // AudioSystem ends its search here, so that no later provider is asked
                run.measure("failed." + reader.getClass().getSimpleName(), failed.toString());
                run.expect("providers.asked", reader.getClass().getName().startsWith("com.sun."), failed.toString());
            }
        }
        run.measure("providers", takers);
        if (takers.isEmpty() && "mp2".equals(Reading.of(run, file).text(0, "codec_name"))) {
            Skip.now("input:no-decoder", "no artifact of Smalt decodes MP2, and Java Sound offers only what it can"
                    + " play");
        }
        run.expect("providers", takers.size() == 1, "taken by " + takers + ", ffprobe reads it");
        if (takers.isEmpty()) {
            Reading.of(run, file);
            return;
        }
        var described = AudioSystem.getAudioFileFormat(file.toFile());
        var format = described.getFormat();
        var reading = Reading.of(run, file);
        // the stream ffmpeg takes when none is asked for
        var answer = run.ask(Oracle.Tool.FFMPEG, "-hide_banner", "-v", "info", "-i", file.toString(), "-vn", "-sn",
                "-dn", "-c:a", "copy", "-f", "null", "-");
        var match = MAPPED.matcher(answer.stderr());
        if (!match.find()) {
            throw new IllegalStateException("ffmpeg plays no stream of " + file + ": " + answer.stderr());
        }
        var index = Integer.parseInt(match.group(1));
        run.expect("rate", Math.abs(format.getSampleRate() - reading.value(index, "sample_rate")) < 0.5,
                format.getSampleRate() + ", ffprobe reads " + reading.text(index, "sample_rate"));
        run.expect("channels", Integer.toString(format.getChannels()).equals(reading.text(index, "channels")),
                format.getChannels() + ", ffprobe reads " + reading.text(index, "channels"));
        var ticks = reading.value(index, "duration");
        var duration = described.properties().get("duration");
        var elementary = List.of("aac", "mp3", "amr").contains(reading.format("format_name"));
        if (!Double.isNaN(ticks) && !elementary) {
            // ffprobe estimates the length of a stream of frames without an index from its bit rate
            var seconds = duration instanceof Long micros ? micros / 1e6 : described.getFrameLength() > 0
                    ? described.getFrameLength() / (double) format.getFrameRate() : Double.NaN;
            run.expect("duration.known", !Double.isNaN(seconds), "none, ffprobe reads " + ticks);
            if (!Double.isNaN(seconds)) {
                // ffprobe counts the priming of an Opus or a CAF file, which a decode leaves out
                var played = reading.presented(file, index, reading.decode(run, file, index).samples(),
                        (int) Math.round(seconds * format.getSampleRate()))[0].length / (double) format.getSampleRate();
                var tolerance = Math.max(reading.tick(index), 2e-6);
                run.expect("duration", Math.abs(seconds - ticks) <= tolerance || Math.abs(seconds - played)
                        <= tolerance, seconds + " s, ffprobe reads " + ticks + ", ffmpeg plays " + played);
            }
        }
        // the samples themselves say which track is played
        var theirs = reading.decode(run, file, index).samples();
        try (var encoded = AudioSystem.getAudioInputStream(file.toFile());
             var pcm = encoded.getFormat().getEncoding().equals(AudioFormat.Encoding.PCM_SIGNED)
                     && encoded.getFormat().getSampleSizeInBits() == 16 && !encoded.getFormat().isBigEndian()
                     ? encoded : AudioSystem.getAudioInputStream(new AudioFormat(encoded.getFormat().getSampleRate(),
                     16, encoded.getFormat().getChannels(), true, false), encoded)) {
            var bytes = pcm.readAllBytes();
            var frames = bytes.length / (2 * format.getChannels());
            var ours = new double[format.getChannels()][frames];
            for (var frame = 0; frame < frames; frame++) {
                for (var channel = 0; channel < ours.length; channel++) {
                    var position = 2 * (frame * ours.length + channel);
                    ours[channel][frame] = (bytes[position] & 0xFF | bytes[position + 1] << 8) / 32_768.0;
                }
            }
            run.measure("frames", frames);
            if (ours.length == theirs.length) {
                run.expect("same-sound", similar(ours, reading.presented(file, index, theirs, frames)),
                        "what plays is not what ffmpeg plays");
            }
            if (encoded.getFrameLength() > 0 && pcm == encoded) {
                run.expect("frame-length", encoded.getFrameLength() == theirs[0].length, encoded.getFrameLength()
                        + ", ffmpeg decodes " + theirs[0].length);
            }
        }
    }

    /** {@return whether two decodes are the same sound: the power of their difference is under a tenth} */
    private static boolean similar(double[][] ours, double[][] theirs) {
        var signal = 0.0;
        var noise = 0.0;
        for (var channel = 0; channel < ours.length; channel++) {
            for (var index = 0; index < Math.min(ours[channel].length, theirs[channel].length); index++) {
                var difference = ours[channel][index] - theirs[channel][index];
                signal += theirs[channel][index] * theirs[channel][index];
                noise += difference * difference;
            }
        }
        return noise <= signal / 10;
    }
}
