package com.github.auties00.smalt.harness.reader;

import com.github.auties00.smalt.audio.AudioEncoders;
import com.github.auties00.smalt.audio.AudioWriter;
import com.github.auties00.smalt.audio.AudioWriterOptions;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.IntegerAudioBuffer;
import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.PlainSound;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Harmless;
import com.github.auties00.smalt.testkit.harness.Reading;
import com.github.auties00.smalt.testkit.harness.Sounds;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.transcode.OutputContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Every container, codec, layout, rate and depth through {@link AudioWriter}: ffprobe and ffmpeg read what was written.
 * What Smalt refuses, ffmpeg must refuse too, or not read back.
 */
@Tag("harness")
@Tag("harness-reader")
@DisplayName("Second reader: the audio writer")
class AudioWriterReaderTest {
    /** ffmpeg's names of the layouts tried, the channels of each in its own order. */
    private static final Map<String, List<String>> LAYOUTS = Map.ofEntries(
            Map.entry("mono", List.of("FC")),
            Map.entry("stereo", List.of("FL", "FR")),
            Map.entry("2.1", List.of("FL", "FR", "LFE")),
            Map.entry("3.0", List.of("FL", "FR", "FC")),
            Map.entry("4.0", List.of("FL", "FR", "FC", "BC")),
            Map.entry("quad", List.of("FL", "FR", "BL", "BR")),
            Map.entry("5.0", List.of("FL", "FR", "FC", "BL", "BR")),
            Map.entry("5.0(side)", List.of("FL", "FR", "FC", "SL", "SR")),
            Map.entry("5.1", List.of("FL", "FR", "FC", "LFE", "BL", "BR")),
            Map.entry("5.1(side)", List.of("FL", "FR", "FC", "LFE", "SL", "SR")),
            Map.entry("6.1", List.of("FL", "FR", "FC", "LFE", "BC", "SL", "SR")),
            Map.entry("6.1(back)", List.of("FL", "FR", "FC", "LFE", "BL", "BR", "BC")),
            Map.entry("7.0", List.of("FL", "FR", "FC", "BL", "BR", "SL", "SR")),
            Map.entry("7.1", List.of("FL", "FR", "FC", "LFE", "BL", "BR", "SL", "SR")),
            Map.entry("7.1(wide)", List.of("FL", "FR", "FC", "LFE", "BL", "BR", "FLC", "FRC")),
            Map.entry("5.1.2", List.of("FL", "FR", "FC", "LFE", "SL", "SR", "TFL", "TFR")));

    private static final List<Integer> RATES = List.of(8000, 11_025, 16_000, 22_050, 32_000, 44_100, 88_200, 96_000,
            192_000);

    /** The samples of the longest packet of a lossy codec here, a frame of HE-AAC. */
    private static final int LONGEST_PACKET = 2048;

    /** Lengths around the frames of the codecs, which need padding of every size. */
    private static final List<Integer> LENGTHS = List.of(1, 1151, 1152, 1153);

    /**
     * One file.
     *
     * @param container the container
     * @param codec the codec
     * @param layout ffmpeg's name of the layout
     * @param rate the sample rate
     * @param bits the depth of a lossless codec, or 0 for the only one it has
     * @param frames the samples of each channel
     */
    record Sound(OutputContainer container, Codec codec, String layout, int rate, int bits, int frames) {
    }

    private static List<Case<Sound>> sounds() {
        var cases = new ArrayList<Case<Sound>>();
        for (var container : OutputContainer.values()) {
            if (container.audioCodecs().isEmpty() || container == OutputContainer.OGG_FLAC) {
                // the last is Ogg for FLAC only, the same file format
                continue;
            }
            for (var codec : Codec.values()) {
                if (codec.kind() != TrackKind.AUDIO || !AudioEncoders.isSupported(codec)) {
                    continue;
                }
                var amr = codec == Codec.AMR_NB || codec == Codec.AMR_WB;
                var rate = codec == Codec.AMR_NB ? 8000 : codec == Codec.AMR_WB ? 16_000 : 48_000;
                var layout = amr ? "mono" : "stereo";
                var base = new Sound(container, codec, layout, rate, 0, rate + 37);
                add(cases, base, "defaults");
                if (!container.supports(codec)) {
                    // one question is enough for a codec the container does not take
                    continue;
                }
                for (var other : LAYOUTS.keySet()) {
                    // the depth of PCM does not change how its channels are described
                    if (!other.equals(layout) && !amr && (!codec.isPcm() || codec.name().startsWith("PCM_S16")
                            || other.equals("5.1"))) {
                        add(cases, new Sound(container, codec, other, rate, 0, rate + 37), other);
                    }
                }
                for (var other : RATES) {
                    // Opus and AMR have one rate, whatever the sound was recorded at
                    if (other != rate && !amr && codec != Codec.OPUS && (!codec.isPcm() || codec.name()
                            .startsWith("PCM_S16"))) {
                        add(cases, new Sound(container, codec, layout, other, 0, other + 37), other + "Hz");
                    }
                }
                for (var length : LENGTHS) {
                    // ffmpeg takes no MP3 file of a single frame; LAME decodes it
                    if (!codec.isPcm() && (length > 1 || container != OutputContainer.MP3)) {
                        add(cases, new Sound(container, codec, layout, rate, 0, length), length + "-samples");
                    }
                }
                if (codec == Codec.FLAC || codec == Codec.ALAC) {
                    for (var bits : List.of(8, 20, 24, 32)) {
                        add(cases, new Sound(container, codec, layout, rate, bits, rate + 37), bits + "-bit");
                    }
                }
            }
        }
        return cases;
    }

    private static void add(List<Case<Sound>> cases, Sound sound, String name) {
        cases.add(new Case<>(MuxReaderTest.name(sound.container()) + "/" + sound.codec().name()
                .toLowerCase(Locale.ROOT), name, sound));
    }

    @TestFactory
    @DisplayName("a file is read as it was written, or ffmpeg cannot write it either")
    Stream<DynamicTest> files() throws Exception {
        return Check.of(AudioWriterReaderTest.class).cases("audio-writer", sounds(), AudioWriterReaderTest::file);
    }

    private static void file(Sound sound, CaseRun run) throws Exception {
        var names = LAYOUTS.get(sound.layout());
        var layout = new ChannelLayout(names.stream().map(AudioWriterReaderTest::speaker).toList());
        var container = sound.container();
        var depth = sound.bits() != 0 ? sound.bits() : depth(sound.codec());
        var file = Scratch.directory("reader").resolve(("audio-" + MuxReaderTest.name(container) + "-" + sound.codec()
                + "-" + sound.layout() + "-" + sound.rate() + "-" + sound.bits() + "-" + sound.frames())
                .replaceAll("[^A-Za-z0-9.-]", "_") + "." + container.extension());
        var planes = Sounds.sweeps(names, sound.rate(), sound.frames(), depth);
        // stated, so that the writer does not mix or resample what it cannot code
        var options = AudioWriterOptions.builder().codec(sound.codec()).sampleRate(sound.rate()).layout(layout)
                .outputSampleRate(sound.rate()).outputLayout(layout);
        if (sound.bits() != 0) {
            options.bitsPerSample(sound.bits());
        }
        if (container.format() == ContainerFormat.MP4 || container.format() == ContainerFormat.MATROSKA
                || container.format() == ContainerFormat.MPEG_TS) {
            options.language("fin");
        }
        var tagged = container.format() != ContainerFormat.MPEG_TS;
        com.github.auties00.smalt.track.AudioTrack track;
        try {
            var tags = MediaTags.builder().set(StandardTag.TITLE, "The title").set(StandardTag.ARTIST, "The artist")
                    .build();
            try {
                track = write(file, container, tagged ? options.tags(tags).build() : options.build(), planes, depth);
            } catch (MediaException.Unsupported refused) {
                if (!tagged || !refused.getMessage().contains("tags")) {
                    throw refused;
                }
                // ffmpeg writes a title into every one of these formats but AMR, which has no place for one
                run.expect("tags", container.format() == ContainerFormat.AMR, "the writer refuses a title: " + refused);
                tagged = false;
                track = write(file, container, options.tags(MediaTags.empty()).build(), planes, depth);
            }
        } catch (MediaException.Unsupported | IllegalArgumentException refused) {
            refused(sound, names, run, refused.toString());
            return;
        }
        if (track == null) {
            refused(sound, names, run, "coded at another rate or in another layout than asked for");
            return;
        }
        if (container == OutputContainer.CAF && sound.codec() == Codec.OPUS && names.size() > 2) {
            // ffmpeg reads no CAF of these: the packets are judged in an Ogg file, and the chunk that names the
            // speakers by nothing
            var payload = Carved.opus(file);
            var ogg = Reading.of(run, payload);
            TrackRules.equal(run, "channels", Integer.toString(names.size()), ogg.text(0, "channels"));
            var heard = ogg.decode(run, payload, 0);
            run.measure("undecided.layout", "ffprobe reads no such CAF");
            Sounds.state(run, Sounds.scaled(planes, depth), TrackRules.foldedNames(names), heard.samples(),
                    TrackRules.foldedNames(ogg.speakers(0)), true, -1);
            return;
        }
        // the strict reading of an AudioSpecificConfig: without it ffmpeg takes 7.1 with wide fronts for plain 7.1
        // a transport stream of a few packets has to be named, there is too little of it to be recognized
        var strict = container.format() == ContainerFormat.MPEG_TS ? sound.codec() == Codec.AAC
                ? new String[]{"-f", "mpegts", "-strict", "1"} : new String[]{"-f", "mpegts"}
                : sound.codec() == Codec.AAC ? new String[]{"-strict", "1"} : new String[0];
        Reading reading;
        try {
            reading = Reading.of(run, file, strict);
        } catch (IllegalStateException failed) {
            Skip.when(failed.getMessage().contains("If you want to help"), "input:no-judge", "ffmpeg does not implement"
                    + " this form of " + sound.codec());
            throw failed;
        }
        Skip.when(reading.warnings().stream().anyMatch(line -> line.contains("is not implemented")), "input:no-judge",
                "ffmpeg does not implement this form of " + sound.codec());
        if (container.format() == ContainerFormat.AIFF && "pcm_s16le".equals(reading.text(0, "codec_name"))
                && sound.codec() != Codec.PCM_S16LE) {
            // ffmpeg takes every little endian AIFF-C for 16 bits; the reference encoder of FLAC reads its size
            run.expect("read-by-ffmpeg", false, "ffmpeg reads " + sound.codec() + " as 16-bit samples");
            var copy = file.resolveSibling(file.getFileName() + ".flac");
            if (names.size() > 2) {
                // flac reads no AIFF of more than two channels
                return;
            }
            run.ask(Oracle.Tool.FLAC, "-f", "-o", copy.toString(), file.toString());
            var read = Reading.of(run, copy);
            TrackRules.equal(run, "depth", Integer.toString(depth), read.text(0, "bits_per_raw_sample"));
            Sounds.state(run, Sounds.scaled(planes, depth), names, read.decode(run, copy, 0).samples(), null, true, 0);
            return;
        }
        var index = reading.stream("audio", 0);
        run.expect("stream", index >= 0, "ffprobe finds no audio");
        if (index < 0) {
            return;
        }
        var carved = Carved.of(container, sound.codec(), file);
        if (reading.text(index, "codec_name") == null && carved != null) {
            // ffprobe knows the fields of the container and not its tag: the payload is judged by itself
            TrackRules.equal(run, "tag", carved.tag(), reading.text(index, "codec_tag_string"));
            carved.state(run);
            TrackRules.equal(run, "sample-rate", Integer.toString(sound.rate()), reading.text(index, "sample_rate"));
            TrackRules.equal(run, "channels", Integer.toString(names.size()), reading.text(index, "channels"));
            var payload = Reading.of(run, carved.payload());
            TrackRules.codec(run, container, sound.codec(), payload.text(0, "codec_name"));
            double[][] samples;
            try {
                samples = carved.trimmed(payload.decode(run, carved.payload(), 0).samples());
            } catch (IllegalStateException failed) {
                Skip.when(failed.getMessage().contains("not implemented"), "input:no-judge", "ffmpeg does not implement"
                        + " this form of " + sound.codec());
                throw failed;
            }
            Sounds.state(run, Sounds.scaled(planes, depth), TrackRules.foldedNames(names), samples,
                    TrackRules.foldedNames(payload.speakers(0)), true, sound.codec() == Codec.AMR_WB ? Sounds.SPEECH
                            : -1);
            return;
        }
        if (!TrackRules.named(run, container, reading, index)) {
            return;
        }
        if (container.format() == ContainerFormat.MP4 && container != OutputContainer.FRAGMENTED_MP4) {
            SecondJudge.edits(run, reading, file);
        }
        var control = new ArrayList<>(Control.warnings(container, sound.codec(), sound.layout()));
        control.addAll(Harmless.of(reading, file));
        Reading.expectQuiet(run, "warning", reading.warnings(), control);
        TrackRules.codec(run, container, sound.codec(), reading.text(index, "codec_name"));
        TrackRules.equal(run, "sample-rate", Integer.toString(sound.rate()), reading.text(index, "sample_rate"));
        TrackRules.layout(run, layout, reading, index);
        var lossless = sound.codec() == Codec.FLAC || sound.codec() == Codec.ALAC || sound.codec().isPcm();
        if (sound.bits() != 0) {
            // ALAC has 16, 20, 24 and 32 bits: a smaller sample fits in the next size
            run.expect("depth", reading.value(index, "bits_per_raw_sample") >= sound.bits(), "written " + sound.bits()
                    + ", ffprobe reads " + reading.text(index, "bits_per_raw_sample"));
        }
        if (container.format() == ContainerFormat.MP4 || container.format() == ContainerFormat.MATROSKA
                || container.format() == ContainerFormat.MPEG_TS) {
            TrackRules.equal(run, "language", "fin", reading.text(index, "tags", "language"));
        }
        if (tagged) {
            tag(run, reading, index, "title", "The title");
            // ffprobe names the AUTH chunk of an AIFF by its own name
            tag(run, reading, index, container.format() == ContainerFormat.AIFF ? "author" : "artist", "The artist");
        }
        var lead = TrackRules.lead(container, new com.github.auties00.smalt.property.Streams.Encoded(track,
                List.of()));
        if (container.format() != ContainerFormat.MPEG_TS && !reading.packets(index).isEmpty()
                && !Double.isNaN(reading.packets(index).getFirst().pts())) {
            // the first sample that was written is presented at zero, so the priming lies before it
            var first = reading.packets(index).getFirst();
            // an edit of one sample: ffprobe gives the packet that holds it the time zero, so the edit list is read
            var start = sound.frames() == 1 && !lossless && container.format() == ContainerFormat.MP4
                    ? -com.github.auties00.smalt.testkit.harness.Fragments.edit(file) : first.pts();
            // ffprobe counts back from the first granule position of a Vorbis stream and gives the first packet a
            // duration, which has none (Vorbis I section 4.3.8)
            var early = container.format() == ContainerFormat.OGG && sound.codec() == Codec.VORBIS ? first.duration()
                    : 0;
            run.expect("start", Math.abs(start + lead) <= reading.tick(index) + 1e-6 || Math.abs(start + lead + early)
                    <= reading.tick(index) + 1e-6, "the first packet is at " + start
                    + " s, the priming takes " + lead + " s");
        }
        if (sound.frames() == 1 && !lossless && container.format() == ContainerFormat.MP4) {
            // ffmpeg cuts at whole packets there and plays nothing or a packet: the edit list says it
            if (container == OutputContainer.FRAGMENTED_MP4) {
                // the duration of the packet in its fragment says where the sound ends
                run.expect("end", PlainSound.stated(file, "mp4/" + reading.text(index, "codec_name"), sound.rate()) == 1,
                        "the file does not state the one sample");
                return;
            }
            TrackRules.near(run, "edit", 1.0 / sound.rate(), reading.value(index, "duration"), reading.tick(index)
                    + 1e-6);
            return;
        }
        var decoded = reading.decode(run, file, index, strict);
        if (container.format() == ContainerFormat.WAV && !sound.codec().isPcm()) {
            // the fact chunk counts what a decoder gives (Multimedia Programming Interface 1.0, "Fact Chunk")
            TrackRules.equal(run, "fact", Integer.toString(decoded.frames()), Integer.toString(Harmless.fact(file)));
        }
        Reading.expectQuiet(run, "warning", decoded.warnings(), control);
        var written = Sounds.scaled(planes, depth);
        var samples = reading.presented(file, index, decoded.samples(), sound.frames());
        var speakers = TrackRules.foldedNames(reading.speakers(index));
        if (speakers == null && sound.codec() == Codec.AAC && samples.length > 2) {
            speakers = TrackRules.foldedNames(Sounds.elements(names));
        }
        if (container == OutputContainer.FRAGMENTED_MP4 && !lossless && samples[0].length > sound.frames()
                && samples[0].length < sound.frames() + LONGEST_PACKET) {
            // ffmpeg plays the last packet whole, whose duration in its fragment says where the sound ends
            var stated = PlainSound.stated(file, "mp4/" + reading.text(index,
                    "codec_name"), sound.rate());
            run.expect("end", stated == sound.frames(), "the file states " + stated + " samples, coded were " + sound.frames());
            samples = Arrays.stream(samples).map(plane -> Arrays.copyOf(plane, sound.frames()))
                    .toArray(double[][]::new);
        }
        if (!trims(container, sound.codec())) {
            // the packets hold what was written and the priming of the encoder before it
            run.expect("length", samples[0].length >= sound.frames() + TrackRules.priming(track), "written "
                    + sound.frames() + " samples behind " + TrackRules.priming(track) + ", decoded only "
                    + samples[0].length);
            // nothing in these files says it so that a player follows: listed as a difference
            run.expect("whole-packets", samples[0].length == sound.frames(), samples[0].length + " samples, of "
                    + sound.frames() + " that count");
        }
        Sounds.state(run, written, TrackRules.foldedNames(names), samples, speakers, trims(container, sound.codec()),
                lossless ? step(sound.codec()) : sound.codec() == Codec.AMR_NB || sound.codec() == Codec.AMR_WB
                        ? Sounds.SPEECH : -1);
    }

    /** Writes a file and returns its track, or {@code null} when the writer codes another rate or layout. */
    private static com.github.auties00.smalt.track.AudioTrack write(Path file, OutputContainer container,
                                                                    AudioWriterOptions options, int[][] planes,
                                                                    int depth) throws Exception {
        Files.deleteIfExists(file);
        try (var sink = MediaSink.of(file); var writer = AudioWriter.open(sink, container, options)) {
            if (writer.track().sampleRate() != options.sampleRate() || !writer.track().layout().orElseThrow()
                    .equals(options.layout())) {
                return null;
            }
            for (var start = 0; start < planes[0].length; start += 1000) {
                var count = Math.min(1000, planes[0].length - start);
                var block = new int[planes.length][];
                for (var channel = 0; channel < block.length; channel++) {
                    block[channel] = Arrays.copyOfRange(planes[channel], start, start + count);
                }
                writer.write(new IntegerAudioBuffer(options.layout(), options.sampleRate(), depth, block, count));
            }
            writer.finish();
            sink.finish();
            return writer.track();
        }
    }

    private static void tag(CaseRun run, Reading reading, int index, String name, String written) {
        for (var key : List.of(name, name.toUpperCase(Locale.ROOT))) {
            var read = reading.format("tags", key) != null ? reading.format("tags", key)
                    : reading.text(index, "tags", key);
            if (read != null) {
                TrackRules.equal(run, "tag", written, read);
                return;
            }
        }
        run.expect("tag", false, "ffprobe reads no " + name);
    }

    /**
     * Returns whether a format says which decoded samples to leave out. ADTS (ISO/IEC 14496-3 1.A.3.2) and AMR (RFC
     * 4867 section 5) are frames without a field for it, and ISO/IEC 13818-1 has none in a transport stream.
     */
    private static boolean trims(OutputContainer container, Codec codec) {
        return codec.isPcm() || codec == Codec.FLAC || codec == Codec.ALAC
                || switch (container.format()) {
                    // and the fact chunk of a WAV counts the samples a decoder gives, the priming among them
                    case ADTS, AMR, MPEG_TS, WAV -> false;
                    default -> true;
                };
    }

    private static int depth(Codec codec) {
        return switch (codec) {
            case PCM_U8, PCM_S8 -> 8;
            case PCM_S24LE, PCM_S24BE -> 24;
            case PCM_S32LE, PCM_S32BE, PCM_S64LE, PCM_S64BE, PCM_F64LE, PCM_F64BE -> 32;
            // the 24 bits of a 32-bit float
            case PCM_F32LE, PCM_F32BE -> 24;
            default -> 16;
        };
    }

    /**
     * {@return the largest difference of a sample: none, or half a step of the companding of ITU-T G.711 at full
     * scale}
     */
    private static double step(Codec codec) {
        return codec == Codec.PCM_ALAW || codec == Codec.PCM_MULAW ? 1 / 64.0 : 0;
    }

    static Speaker speaker(String name) {
        return Arrays.stream(Speaker.values()).filter(speaker -> TrackRules.name(speaker).equals(name)).findFirst()
                .orElseThrow();
    }

    /** States the rule that ffmpeg refuses the combination too, or does not read back what it wrote. */
    private static void refused(Sound sound, List<String> names, CaseRun run, String refused) throws Exception {
        run.measure("refused", refused);
        var encoder = encoder(sound.container(), sound.codec());
        if (encoder == null && sound.codec().isPcm()) {
            run.reached("refusal");
            return;
        }
        if (encoder == null && sound.codec() == Codec.AMR_WB) {
            // no tool here codes it, but ffmpeg copies the packets of an AMR file of Smalt, which other cases judge
            var source = Scratch.directory("reader").resolve("theirs.amr");
            var planes = Sounds.sweeps(names, sound.rate(), sound.frames(), 16);
            var layout = new ChannelLayout(names.stream().map(AudioWriterReaderTest::speaker).toList());
            write(source, OutputContainer.AMR, AudioWriterOptions.builder().codec(sound.codec()).sampleRate(sound
                    .rate()).layout(layout).outputSampleRate(sound.rate()).outputLayout(layout).build(), planes, 16);
            var copy = source.resolveSibling("theirs-copy." + sound.container().extension());
            Files.deleteIfExists(copy);
            var arguments = new ArrayList<>(List.of("-v", "error", "-y", "-i", source.toString(), "-c", "copy"));
            arguments.addAll(muxer(sound.container()));
            arguments.add(copy.toString());
            var made = Oracle.execute(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), null, arguments);
            var name = made.exitCode() != 0 || !Files.exists(copy) || Files.size(copy) == 0 ? null : Reading.of(run,
                    copy).text(0, "codec_name");
            run.measure("theirs", name == null ? "refused, or not named" : "written, read back as " + name);
            run.expect("refusal", !"amr_wb".equals(name), "ffmpeg writes it and reads it back, Smalt refuses it: "
                    + refused);
            return;
        }
        Skip.unless(encoder != null, "input:no-stream", "Smalt refuses it, and no tool here codes " + sound.codec());
        var file = Scratch.directory("reader").resolve(("theirs-" + MuxReaderTest.name(sound.container()) + "-"
                + sound.codec() + "-" + sound.layout() + "-" + sound.rate() + "-" + sound.bits())
                .replaceAll("[^A-Za-z0-9.-]", "_") + "." + sound.container().extension());
        Files.deleteIfExists(file);
        var expressions = new ArrayList<String>();
        for (var channel = 0; channel < names.size(); channel++) {
            expressions.add("0.4*sin(2*PI*" + (names.get(channel).equals("LFE") ? 50 : 210 + 70 * channel) + "*t)");
        }
        var arguments = new ArrayList<>(List.of("-v", "warning", "-y", "-f", "lavfi", "-i", "aevalsrc="
                + String.join("|", expressions) + ":s=" + sound.rate() + ":c=" + sound.layout() + ":d=1"));
        arguments.addAll(encoder);
        if (sound.bits() != 0) {
            arguments.addAll(List.of("-sample_fmt", sound.bits() == 16 ? "s16" : "s32", "-bits_per_raw_sample",
                    Integer.toString(sound.bits())));
        }
        arguments.addAll(muxer(sound.container()));
        arguments.add(file.toString());
        var result = Oracle.execute(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), null, arguments);
        if (result.exitCode() != 0 || !Files.exists(file) || Files.size(file) == 0) {
            run.checked("refusal");
            run.measure("theirs", "refused");
            return;
        }
        var reading = Reading.of(run, file);
        var index = reading.stream("audio", 0);
        var read = index < 0 ? null : reading.speakers(index);
        var same = index >= 0 && Integer.toString(sound.rate()).equals(reading.text(index, "sample_rate"))
                && Integer.toString(names.size()).equals(reading.text(index, "channels"))
                && TrackRules.codecName(sound.container(), sound.codec()).equals(reading.text(index, "codec_name"))
                // a program config element gives seven channels that ffprobe does not name
                && (read == null || TrackRules.folded(read).equals(TrackRules.folded(names)))
                && (sound.bits() == 0 || Integer.toString(sound.bits()).equals(reading.text(index,
                "bits_per_raw_sample")));
        run.measure("theirs", same ? "written and read back" : "written, read back as something else");
        run.expect(unregistered(sound.container(), sound.codec(), refused) ? "refusal.unregistered" : "refusal", !same,
                "ffmpeg writes it and reads it back, Smalt refuses it: " + refused);
    }

    /**
     * {@return whether a container has no registered way to carry a codec: Vorbis has no sample entry and no object
     * type (mp4ra.org; ffmpeg takes 0xDD of the private range), no format tag without Ogg pages, and no stream type}
     */
    static boolean unregistered(OutputContainer container, Codec codec, String refused) {
        // and it is refused for that
        return codec == Codec.VORBIS && refused.matches("(?s).*\\b" + container.name()
                + "( files)? cannot carry vorbis")
                && switch (container.format()) {
            case MP4, WAV, MPEG_TS -> true;
            default -> false;
        };
    }

    /** {@return the options that make ffmpeg code what Smalt's encoder of a codec does, or {@code null}} */
    static List<String> encoder(OutputContainer container, Codec codec) {
        var name = switch (codec) {
            case AAC -> "aac";
            case OPUS -> "libopus";
            case VORBIS -> "libvorbis";
            case MP3 -> "libmp3lame";
            case AC3 -> "ac3";
            case EAC3 -> "eac3";
            case FLAC -> "flac";
            case ALAC -> "alac";
            case AMR_NB -> "libopencore_amrnb";
            // SMPTE ST 302 carries integers of 16 to 24 bits; ffmpeg would convert the others
            default -> codec.isPcm() ? container.format() == ContainerFormat.MPEG_TS ? codec.name().matches(
                    "PCM_S(16|24)..") ? "s302m" : null : codec.name().toLowerCase(Locale.ROOT) : null;
        };
        return name == null ? null : List.of("-c:a", name, "-strict", "-2");
    }

    static List<String> muxer(OutputContainer container) {
        return switch (container) {
            case MP4 -> List.of("-f", "mp4");
            case FRAGMENTED_MP4 -> List.of("-f", "mp4", "-movflags", "frag_keyframe+empty_moov");
            case MOV -> List.of("-f", "mov");
            case M4A -> List.of("-f", "ipod");
            case MATROSKA -> List.of("-f", "matroska");
            case WEBM -> List.of("-f", "webm");
            case OGG, OGG_FLAC -> List.of("-f", "ogg");
            case MPEG_TS -> List.of("-f", "mpegts");
            default -> List.of("-f", container.name().toLowerCase(Locale.ROOT));
        };
    }
}
