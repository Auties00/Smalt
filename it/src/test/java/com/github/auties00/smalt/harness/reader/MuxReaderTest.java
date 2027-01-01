package com.github.auties00.smalt.harness.reader;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.metadata.TrackTags;
import com.github.auties00.smalt.property.Streams;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Harmless;
import com.github.auties00.smalt.testkit.harness.Reading;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackDisposition;
import com.github.auties00.smalt.track.VideoCrop;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.transcode.OutputContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Every codec in every container Smalt's muxers write, with every field of the track set to a value no default has: the
 * file is read by ffprobe and decoded by ffmpeg.
 */
@Tag("harness")
@Tag("harness-reader")
@DisplayName("Second reader: the muxers")
class MuxReaderTest {
    /**
     * One stream in one container.
     *
     * @param container the container
     * @param codec the codec
     */
    record Muxed(OutputContainer container, Codec codec) {
    }

    private static List<Case<Muxed>> single() {
        var cases = new ArrayList<Case<Muxed>>();
        for (var container : OutputContainer.values()) {
            for (var codec : Codec.values()) {
                if (container.supports(codec) && codec != Codec.UNKNOWN_AUDIO) {
                    cases.add(new Case<>(name(container), codec.name().toLowerCase(Locale.ROOT),
                            new Muxed(container, codec)));
                }
            }
        }
        return cases;
    }

    static String name(OutputContainer container) {
        return container.name().toLowerCase(Locale.ROOT);
    }

    @TestFactory
    @DisplayName("a track is read as it was written, by its fields and its packets")
    Stream<DynamicTest> tracks() throws Exception {
        return Check.of(MuxReaderTest.class).cases("mux", single(), MuxReaderTest::track);
    }

    private static void track(Muxed muxed, CaseRun run) throws Exception {
        var container = muxed.container();
        Skip.unless(Sources.exists(muxed.codec()), "input:no-stream", "no tool here writes " + muxed.codec());
        var source = Sources.stream(container, muxed.codec());
        var stream = new Streams.Encoded(described(source.track()), source.packets());
        var tags = tags(stream.track());
        var file = Scratch.directory("reader").resolve("mux-" + name(container) + "-" + muxed.codec().name()
                .toLowerCase(Locale.ROOT) + "." + container.extension());
        write(container, file, List.of(stream), tags);
        if (Sources.opaque(muxed.codec()) && container.format() == ContainerFormat.MATROSKA) {
            SecondJudge.frames(run, stream, file);
            if (muxed.codec() != Codec.DATA) {
                // mkvmerge lists no track of metadata
                SecondJudge.state(run, container, stream, tags, file);
            }
            return;
        }
        if (container.format() == ContainerFormat.WAV && !muxed.codec().isPcm()) {
            // Multimedia Programming Interface 1.0, "Fact Chunk": required for every format but PCM
            run.expect("fact.known", Harmless.fact(file) >= 0, "the file has no fact chunk");
        }
        if (muxed.codec() == Codec.WMA_VOICE) {
            // no tool here writes it, and ffprobe reads no file whose first packet its decoder refuses
            run.expect("bytes", java.util.Arrays.equals(joined(stream, muxed.codec()), data(file)), "the data chunk"
                    + " does not hold the packets");
            return;
        }
        if (container == OutputContainer.TTML) {
            document(run, stream, file);
            return;
        }
        var reading = Reading.of(run, file);
        var index = reading.stream(switch (stream.track()) {
            case VideoTrack ignored -> "video";
            case AudioTrack ignored -> "audio";
            case DataTrack ignored -> muxed.codec() == Codec.DATA ? "data" : "subtitle";
        }, 0);
        if (index < 0 && muxed.codec() == Codec.TTML && container == OutputContainer.MPEG_TS) {
            // ffprobe knows no TTML there and shows a stream of data
            // and each document is in a segment (ETSI EN 303 560 section 5.2.2): their times are what it can judge
            index = reading.stream("data", 0);
            run.expect("stream", index >= 0, "ffprobe finds no stream of data");
            var tables = new String(run.ask(com.github.auties00.smalt.testkit.Oracle.Tool.TSTABLES, "--tid", "2", file
                    .toString()).stdout(), java.nio.charset.StandardCharsets.UTF_8);
            run.expect("registration", tables.toLowerCase(Locale.ROOT).contains("ttml"), "TSDuck finds no descriptor of"
                    + " TTML");
            if (index >= 0) {
                TrackRules.packets(run, container, stream, reading, index, true);
            }
            return;
        }
        if (index < 0 && muxed.codec() == Codec.AV1 && container == OutputContainer.MPEG_TS) {
            // ffprobe reads no AV1 in a transport stream: GPAC's own of the same pictures is the judge
            var plain = Scratch.directory("reader").resolve("mux-av1-plain.mp4");
            write(OutputContainer.MP4, plain, List.of(stream), tags);
            SecondJudge.transportStream(run, file, plain, stream.packets().stream().map(packet -> TrackRules.seconds(
                    stream.track().timeBase(), packet.pts())).toList());
            return;
        }
        if (index < 0 && muxed.codec() == Codec.WEBVTT && container.format() == ContainerFormat.MP4) {
            // ffprobe reads no WebVTT in ISO base media (ISO/IEC 14496-30): MP4Box is its only judge
            run.expect("stream", SecondJudge.describe(run, file).contains("text:wvtt"), "MP4Box finds no WebVTT");
            SecondJudge.state(run, container, stream, tags, file);
            return;
        }
        run.expect("stream", index >= 0, "ffprobe finds no stream of the kind");
        if (index < 0) {
            return;
        }
        var carved = stream.track() instanceof AudioTrack ? Carved.of(container, muxed.codec(), file) : null;
        if (reading.text(index, "codec_name") == null && carved != null) {
            // the audio writer check judges the payload of these too
            TrackRules.equal(run, "tag", carved.tag(), reading.text(index, "codec_tag_string"));
            carved.state(run);
            var audio = (AudioTrack) stream.track();
            var lasts = Math.round(stream.packets().stream().mapToLong(com.github.auties00.smalt.track.Packet::duration)
                    .sum() * TrackRules.seconds(audio.timeBase(), 1) * audio.sampleRate());
            carved.played(run, TrackRules.priming(audio), lasts - TrackRules.priming(audio), 0);
            run.expect("bytes", java.util.Arrays.equals(joined(stream, muxed.codec()), java.nio.file.Files.readAllBytes(
                    carved.payload())), "the data chunk does not hold the packets");
            return;
        }
        if (stream.track() instanceof DataTrack && reading.text(index, "codec_name") == null) {
            // ffprobe has no name for these subtitles, in files of mkvmerge either, which names them itself
            TrackRules.packets(run, container, stream, reading, index, Transformed.is(container, muxed.codec()));
            SecondJudge.state(run, container, stream, tags, file);
            return;
        }
        if (!TrackRules.named(run, container, reading, index)) {
            return;
        }
        TrackRules.track(run, container, stream.track(), tags, reading, index);
        if (muxed.codec() == Codec.MOV_TEXT) {
            // the time between two cues is filled with empty samples (3GPP TS 26.245 section 5.16)
            var cues = reading.packets(index).stream().filter(packet -> packet.size() > 2).toList();
            run.expect("packets", cues.size() == stream.packets().size(), "written " + stream.packets().size()
                    + " cues, ffprobe reads " + cues.size());
        } else if (container.format() == ContainerFormat.WAV && muxed.codec().name().startsWith("WMA_")) {
            // ffprobe reads several blocks of a WAV at a time, in files of ffmpeg too
            run.expect("bytes", java.util.Arrays.equals(joined(stream, muxed.codec()), data(file)), "the data chunk"
                    + " does not hold the packets");
        } else if (!muxed.codec().isPcm()) {
            TrackRules.packets(run, container, stream, reading, index, Transformed.is(container, muxed.codec()));
        }
        if (container.format() == ContainerFormat.OGG && muxed.codec() == Codec.VP8) {
            SecondJudge.granules(run, reading, index, file);
        }
        if (container.format() == ContainerFormat.WAV && !muxed.codec().isPcm() && !Sources.opaque(muxed.codec())) {
            var played = Math.round(reading.packets(index).stream().mapToDouble(Reading.Packet::duration).filter(
                    Double::isFinite).sum() * reading.value(index, "sample_rate"));
            run.expect("fact", played == 0 || Harmless.fact(file) < 0 || Math.abs(played - Harmless.fact(file)) <= 1,
                    "the fact chunk says " + Harmless.fact(file) + ", the packets hold " + played);
        }
        if (Sources.opaque(muxed.codec())) {
            // what a tool says about bytes without a meaning says nothing about the file
            SecondJudge.state(run, container, stream, tags, file);
            return;
        }
        Reading.expectQuiet(run, "warning", reading.warnings(), with(stream.track() instanceof DataTrack ? List.of()
                : Control.warnings(container, muxed.codec(), stream.track() instanceof AudioTrack audio
                ? audio.layout().orElseThrow().channels() == 1 ? "mono" : "stereo" : null), Harmless.of(reading,
                file)));
        stored(run, container, stream, index, file);
        if (container.format() == ContainerFormat.AIFF && "pcm_s16le".equals(reading.text(index, "codec_name"))
                && muxed.codec() != Codec.PCM_S16LE) {
            // the audio writer check asks the reference encoder of FLAC about the samples of these files
            return;
        }
        if (!Sources.opaque(muxed.codec())) {
            Content.state(run, container, stream, reading, index, file);
        }
        SecondJudge.state(run, container, stream, tags, file);
    }

    /** States that a TTML file is a well-formed document with the text of the one written: no tool here reads them. */
    private static void document(CaseRun run, Streams.Encoded stream, Path file) throws Exception {
        var builder = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder();
        var written = new StringBuilder();
        var times = new ArrayList<String>();
        for (var packet : stream.packets()) {
            var document = builder.parse(new java.io.ByteArrayInputStream(packet.data())).getDocumentElement();
            written.append(document.getTextContent());
            times.addAll(times(document));
        }
        var root = builder.parse(file.toFile()).getDocumentElement();
        var read = root.getTextContent();
        run.expect("times", !times.isEmpty() && times.equals(times(root)), "written " + times + ", the file has "
                + times(root));
        run.expect("text", read.replaceAll("\\s+", " ").strip().equals(written.toString().replaceAll("\\s+", " ")
                .strip()), "written '" + written + "', the file has '" + read + "'");
    }

    private static final java.util.regex.Pattern CLOCK = java.util.regex.Pattern.compile(
            "(\\d+):(\\d+):(\\d+(?:\\.\\d+)?)|(\\d+(?:\\.\\d+)?)(h|m|s|ms)");

    /** {@return the milliseconds from which and to which every element with a time is shown (TTML2 section 12.3.1)} */
    private static List<String> times(org.w3c.dom.Element document) {
        var times = new ArrayList<String>();
        var elements = document.getElementsByTagName("*");
        for (var index = 0; index < elements.getLength(); index++) {
            var element = (org.w3c.dom.Element) elements.item(index);
            if (element.hasAttribute("begin") || element.hasAttribute("end")) {
                times.add(milliseconds(element.getAttribute("begin")) + "-" + milliseconds(element.getAttribute(
                        "end")));
            }
        }
        return times;
    }

    private static String milliseconds(String time) {
        var matcher = CLOCK.matcher(time);
        if (!matcher.matches()) {
            return "'" + time + "'";
        }
        var seconds = matcher.group(1) != null ? Integer.parseInt(matcher.group(1)) * 3600 + Integer.parseInt(matcher
                .group(2)) * 60 + Double.parseDouble(matcher.group(3)) : Double.parseDouble(matcher.group(4))
                * switch (matcher.group(5)) {
                    case "h" -> 3600;
                    case "m" -> 60;
                    case "s" -> 1;
                    default -> 0.001;
                };
        return Long.toString(Math.round(seconds * 1000));
    }

    private static byte[] data(Path file) throws java.io.IOException {
        var bytes = java.nio.file.Files.readAllBytes(file);
        var chunks = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (var position = 12; position + 8 <= bytes.length; ) {
            var size = chunks.getInt(position + 4);
            if (chunks.getInt(position) == 0x61746164) {
                return java.util.Arrays.copyOfRange(bytes, position + 8, position + 8 + size);
            }
            position += 8 + size + (size & 1);
        }
        return new byte[0];
    }

    private static byte[] joined(Streams.Encoded stream, Codec codec) {
        var bytes = new java.io.ByteArrayOutputStream();
        if (codec == Codec.AMR_WB) {
            bytes.writeBytes("#!AMR-WB\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        }
        stream.packets().forEach(packet -> bytes.writeBytes(packet.data()));
        return bytes.toByteArray();
    }

    /** States that the file itself flags the key frames: ffprobe's parser would else set them from the pictures. */
    static void stored(CaseRun run, OutputContainer container, Streams.Encoded stream, int index, Path file)
            throws Exception {
        if (stream.track() instanceof VideoTrack && stream.track().codec() != Codec.VVC) {
            var stored = Reading.of(run, file, "-fflags", "+noparse").packets(index).stream().map(Reading.Packet::key)
                    .toList();
            var written = stream.packets().stream().map(com.github.auties00.smalt.track.Packet::keyframe).toList();
            run.expect("key-frames.stored", container.format() == ContainerFormat.MPEG_TS || stored.equals(written),
                    "written " + written + ", the file says " + stored);
        }
    }

    static List<String> with(List<String> warnings, List<String> others) {
        return Stream.concat(warnings.stream(), others.stream()).toList();
    }

    @TestFactory
    @DisplayName("tracks that start late and compete for the default are read as they were written")
    Stream<DynamicTest> films() throws Exception {
        var cases = new ArrayList<Case<OutputContainer>>();
        for (var container : List.of(OutputContainer.MP4, OutputContainer.MOV, OutputContainer.FRAGMENTED_MP4,
                OutputContainer.MATROSKA, OutputContainer.WEBM, OutputContainer.MPEG_TS)) {
            cases.add(new Case<>(name(container) + "/film", "late-tracks", container));
        }
        return Check.of(MuxReaderTest.class).cases("mux", cases, MuxReaderTest::film);
    }

    private static void film(OutputContainer container, CaseRun run) throws Exception {
        var web = container == OutputContainer.WEBM;
        // the pictures start 0.36 s and the second sound 0.12 s after the first
        var streams = List.of(moved(Sources.stream(container, web ? Codec.VP9 : Codec.H264), 1, 0.36),
                moved(Sources.stream(container, web ? Codec.OPUS : Codec.AAC), 2, 0),
                moved(Sources.stream(container, web ? Codec.OPUS : Codec.AAC), 3, 0.12));
        var tags = List.of(TrackTags.of(1, "Main camera", TrackDisposition.DEFAULT),
                TrackTags.of(2, "Director's voice", TrackDisposition.COMMENTARY),
                TrackTags.of(3, "Original sound", TrackDisposition.DEFAULT));
        var file = Scratch.directory("reader").resolve("film-" + name(container) + "." + container.extension());
        write(container, file, streams, tags.toArray(TrackTags[]::new));
        var reading = Reading.of(run, file);
        run.expect("streams", reading.streams() == 3, "ffprobe finds " + reading.streams());
        Reading.expectQuiet(run, "warning", reading.warnings(), Control.warnings(container, web ? Codec.OPUS
                : Codec.AAC, "stereo"));
        var offsets = new ArrayList<Double>();
        for (var rank = 0; rank < 3; rank++) {
            var index = rank == 0 ? reading.stream("video", 0) : reading.stream("audio", rank - 1);
            if (index < 0) {
                continue;
            }
            TrackRules.track(run, container, streams.get(rank).track(), tags.get(rank), reading, index);
            offsets.add(TrackRules.packets(run, container, streams.get(rank), reading, index, Transformed.is(container,
                    streams.get(rank).track().codec())) + TrackRules.lead(container, streams.get(rank)));
        }
        // whatever the clock of the container starts at, it is one clock
        var spread = offsets.stream().mapToDouble(Double::doubleValue).max().orElse(0) - offsets.stream()
                .mapToDouble(Double::doubleValue).min().orElse(0);
        run.expect("synchronous", spread <= 0.0011, "the tracks are moved by " + offsets);
    }

    /** Gives a stream an id and a later start. */
    private static Streams.Encoded moved(Streams.Encoded stream, int id, double seconds) {
        var base = stream.track().timeBase();
        var ticks = Math.round(seconds * base.denominator() / base.numerator());
        var track = switch (stream.track()) {
            case VideoTrack video -> video.toBuilder().id(id).build();
            case AudioTrack audio -> audio.toBuilder().id(id).language(id == 2 ? "fin" : "swe").build();
            case DataTrack data -> data.toBuilder().id(id).build();
        };
        return new Streams.Encoded(track, stream.packets().stream().map(packet -> packet.withTrackId(id).withTiming(
                packet.pts() + ticks, packet.dts() == com.github.auties00.smalt.track.Packet.NO_TIMESTAMP
                        ? packet.dts() : packet.dts() + ticks, packet.duration())).toList());
    }

    /** Sets every field of a track that has no value yet to one that differs from its default. */
    static Track described(Track track) {
        return switch (track) {
            case VideoTrack video -> {
                var builder = video.toBuilder().languageTag("sv-FI").language("swe").sampleAspectRatio(
                        new Rational(40, 33)).orientation(Orientation.ROTATE_90).color(Sources.COLOR);
                if (video.codec() != Codec.RAW_VIDEO) {
                    builder.crop(new VideoCrop(2, 6, 8, 12));
                }
                yield builder.build();
            }
            case AudioTrack audio -> audio.toBuilder().languageTag("fi-SE").language("fin").build();
            case DataTrack data -> data.toBuilder().languageTag("nb-NO").language("nob").build();
        };
    }

    static TrackTags tags(Track track) {
        return switch (track) {
            case VideoTrack video -> TrackTags.of(video.id(), "Main camera", TrackDisposition.DEFAULT,
                    TrackDisposition.DUB);
            case AudioTrack audio -> TrackTags.of(audio.id(), "Director's voice", TrackDisposition.COMMENTARY);
            case DataTrack data -> TrackTags.of(data.id(), "Signs", TrackDisposition.FORCED);
        };
    }

    /** Writes streams with Smalt's muxer, their packets in decoding order, and the tags the container holds. */
    static void write(OutputContainer container, Path file, List<Streams.Encoded> streams, TrackTags... tags)
            throws Exception {
        try (var sink = MediaSink.of(file); var muxer = Containers.openMuxer(container, sink)) {
            for (var stream : streams) {
                muxer.addTrack(stream.track());
            }
            var format = container.format();
            if (format == ContainerFormat.MP4 || format == ContainerFormat.MATROSKA) {
                var all = MediaTags.builder().set(StandardTag.TITLE, "The title");
                for (var tag : tags) {
                    all.track(tag);
                }
                muxer.setTags(all.build());
            }
            var next = new int[streams.size()];
            while (true) {
                var first = -1;
                for (var index = 0; index < next.length; index++) {
                    if (next[index] < streams.get(index).packets().size()
                            && (first < 0 || time(streams, next, index) < time(streams, next, first))) {
                        first = index;
                    }
                }
                if (first < 0) {
                    break;
                }
                muxer.writePacket(streams.get(first).packets().get(next[first]++));
            }
            muxer.finish();
            sink.finish();
        }
    }

    private static double time(List<Streams.Encoded> streams, int[] next, int index) {
        var stream = streams.get(index);
        var packet = stream.packets().get(next[index]);
        return TrackRules.seconds(stream.track().timeBase(), packet.dts() != com.github.auties00.smalt.track.Packet
                .NO_TIMESTAMP ? packet.dts() : packet.pts());
    }
}
