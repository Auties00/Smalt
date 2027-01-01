package com.github.auties00.smalt.harness.extremes;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.property.Streams;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.VideoContent;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.video.VideoEncoderOptions;
import com.github.auties00.smalt.video.VideoEncoders;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.VideoWriter;
import com.github.auties00.smalt.video.VideoWriterOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Pictures with extreme times through every video encoder and the video writer: each packet has the times of its
 * picture, and what the writer accepts is in the file.
 */
@Tag("harness")
@Tag("harness-extremes")
@DisplayName("Extreme values: video encoders and the video writer")
public class WriteExtremesTest {
    private static final int SIZE = 64;

    private static final Rational MICROS = new Rational(1, 1_000_000);

    /** An encoder and the times of its pictures. */
    public record Encoded(Codec codec, boolean realtime, Timing timing) {
    }

    /** A video writer and the times of its pictures. */
    public record Written(OutputContainer container, Codec codec, Timing timing) {
    }

    private static List<Case<Encoded>> encoders() {
        var cases = new ArrayList<Case<Encoded>>();
        for (var codec : Codec.values()) {
            if (VideoEncoders.isSupported(codec)) {
                for (var realtime : List.of(false, true)) {
                    for (var timing : Timing.all()) {
                        cases.add(new Case<>(MuxExtremesTest.id(codec), timing.name() + (realtime ? "-realtime" : ""),
                                new Encoded(codec, realtime, timing)));
                    }
                }
            }
        }
        return cases;
    }

    private static List<Case<Written>> writers() {
        var cases = new ArrayList<Case<Written>>();
        for (var container : MuxExtremesTest.TIMED) {
            for (var codec : container.videoCodecs()) {
                if (VideoEncoders.isSupported(codec)) {
                    for (var timing : Timing.all()) {
                        cases.add(new Case<>(MuxExtremesTest.id(container) + "/" + MuxExtremesTest.id(codec),
                                timing.name(), new Written(container, codec, timing)));
                    }
                }
            }
        }
        return cases;
    }

    @TestFactory
    @DisplayName("an encoder gives a packet the times of its picture")
    Stream<DynamicTest> encode() throws Exception {
        return Check.of(WriteExtremesTest.class).cases("encode", encoders(), WriteExtremesTest::encode);
    }

    @TestFactory
    @DisplayName("the video writer stores a time as it is or refuses it at once")
    Stream<DynamicTest> write() throws Exception {
        return Check.of(WriteExtremesTest.class).cases("write", writers(), WriteExtremesTest::write);
    }

    /** States the rules for one encoder. */
    public static void encode(Encoded input, CaseRun run) throws Exception {
        var options = VideoEncoderOptions.of(SIZE, SIZE, new Rational(25, 1), 200_000).toBuilder().threads(1)
                .realtime(input.realtime()).build();
        var packets = new ArrayList<Packet>();
        var accepted = new ArrayList<long[]>();
        VideoTrack track;
        try (var encoder = VideoEncoders.create(input.codec(), options)) {
            var base = encoder.timeBase();
            var ticks = Math.max(1, new Rational(1, 25).rescale(1, base));
            for (var rank = 0; rank < Timing.FRAMES; rank++) {
                var at = input.timing().at(rank, ticks);
                var lasts = input.timing().lasts(rank, ticks);
                try {
                    Codecs.encode(encoder, new VideoFrame(Streams.picture(SIZE, SIZE, rank, 7), at, lasts, false),
                            packets::add);
                } catch (IllegalArgumentException | MediaException refused) {
                    // an encoder hands the times on, in 64 bits
                    run.expect("refused.value", false, "picture " + rank + " at " + at + " for " + lasts
                            + " is refused: " + refused);
                    break;
                }
                accepted.add(new long[]{at, lasts});
            }
            Codecs.finish(encoder, packets::add);
            var described = VideoTrack.builder().id(1).codec(input.codec()).timeBase(MICROS).width(encoder.width())
                    .height(encoder.height()).frameRate(new Rational(25, 1));
            encoder.codecConfig().ifPresent(described::codecConfig);
            track = described.build();
        } catch (MediaException | RuntimeException failed) {
            run.expect("finish", false, "after " + accepted.size() + " pictures: " + failed);
            return;
        }
        run.expect("count", packets.size() == accepted.size(), packets.size() + " packets of " + accepted.size()
                + " pictures");
        if (packets.size() == accepted.size()) {
            content(input, track, packets, run);
        }
        var shown = packets.stream().sorted(Comparator.comparingLong(Packet::pts)).toList();
        for (var index = 0; index < Math.min(shown.size(), accepted.size()); index++) {
            var packet = shown.get(index);
            if (packet.pts() != accepted.get(index)[0] || packet.duration() != accepted.get(index)[1]) {
                run.expect("times", false, "picture " + index + " at " + accepted.get(index)[0] + " for "
                        + accepted.get(index)[1] + " gives a packet at " + packet.pts() + " for " + packet.duration());
                break;
            }
        }
        for (var index = 0; index < packets.size(); index++) {
            var packet = packets.get(index);
            if (packet.dts() > packet.pts() || index > 0 && packet.dts() <= packets.get(index - 1).dts()) {
                run.expect("decoding-times", false, "packet " + index + " is decoded at " + packet.dts()
                        + " and shown at " + packet.pts() + (index > 0 ? ", the one before decoded at "
                        + packets.get(index - 1).dts() : ""));
                break;
            }
        }
    }

    /** States that the packets hold the pictures, whatever times they have: in a file each gets a usual one. */
    private static void content(Encoded input, VideoTrack track, List<Packet> packets, CaseRun run) throws Exception {
        var file = Scratch.directory("extremes").resolve("encode-" + input.hashCode() + ".mkv");
        Files.deleteIfExists(file);
        if (track.codecConfig().isEmpty() && (input.codec() == Codec.H264 || input.codec() == Codec.HEVC)) {
            // an encoder for real time keeps its parameter sets in the packets: they are a stream of their own
            var stream = file.resolveSibling(file.getFileName() + (input.codec() == Codec.H264 ? ".h264" : ".hevc"));
            var bytes = new ByteArrayOutputStream();
            packets.forEach(packet -> bytes.writeBytes(packet.data()));
            Files.write(stream, bytes.toByteArray());
            Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-v", "error", "-y", "-r", "25", "-i", stream.toString(), "-c",
                    "copy", file.toString()));
            Files.delete(stream);
        } else {
            var shown = packets.stream().map(Packet::pts).sorted().toList();
            // the decoding times of the encoder are judged above; these only have to grow, before the picture is shown
            try (var sink = MediaSink.of(file); var muxer = Containers.openMuxer(OutputContainer.MATROSKA, sink)) {
                muxer.addTrack(track);
                for (var index = 0; index < packets.size(); index++) {
                    var packet = packets.get(index);
                    muxer.writePacket(packet.withTrackId(1).withTiming((packets.size() + shown.indexOf(packet.pts())) * 40_000L,
                            index * 40_000L, 40_000L));
                }
                muxer.finish();
            }
        }
        VideoContent.judge(run, file, sources(packets.size()), input.codec() != Codec.MJPEG);
        Files.delete(file);
    }

    private static List<YuvPicture> sources(int count) {
        return IntStream.range(0, count).mapToObj(rank -> Streams.picture(SIZE, SIZE, rank, 7)).toList();
    }

    /** States the rules for one video writer. */
    public static void write(Written input, CaseRun run) throws Exception {
        var file = Scratch.directory("extremes").resolve("write-" + input.hashCode() + "." + input.container()
                .extension());
        Files.deleteIfExists(file);
        var options = VideoWriterOptions.builder().codec(input.codec()).size(SIZE, SIZE).frameRate(new Rational(25, 1))
                .threads(1).timeBase(MICROS).build();
        var ticks = 40_000L;
        var reordered = input.codec() == Codec.H264 || input.codec() == Codec.HEVC;
        var accepted = new ArrayList<Packet>();
        var refusal = false;
        try (var sink = new BoundedSink(file); var writer = VideoWriter.open(sink, input.container(), options)) {
            for (var rank = 0; rank < Timing.FRAMES; rank++) {
                var at = input.timing().at(rank, ticks);
                var lasts = input.timing().lasts(rank, ticks);
                try {
                    writer.write(Streams.picture(SIZE, SIZE, rank, 7), at, lasts);
                } catch (IllegalArgumentException | MediaException refused) {
                    var extreme = at < 0 || at > Timing.FRAMES * 2L * ticks || lasts != ticks;
                    run.measure("refused", rank + ": " + refused);
                    run.expect("refused.call", extreme, "picture " + rank + " of a usual time is refused: " + refused);
                    // VideoWriter documents that it takes no time before zero
                    var storable = input.timing().storable(input.container().format(), MICROS, ticks, reordered);
                    run.expect("refused.value", at < 0 || !storable, "the container stores every one of these times: "
                            + refused);
                    refusal = true;
                    break;
                }
                accepted.add(new Packet(0, new byte[0], at, Packet.NO_TIMESTAMP, lasts, false));
            }
            if (accepted.isEmpty()) {
                // nothing was written: whether an empty file can be finished is another question
                run.reached("refused");
                return;
            }
            writer.finish();
            sink.finish();
        } catch (BoundedSink.Overflow | OutOfMemoryError overflow) {
            // finish() gathers what it is going to write
            run.expect("bounded", false, "after " + accepted.size() + " packets: " + overflow);
            Files.deleteIfExists(file);
            return;
        } catch (MediaException | RuntimeException failed) {
            run.expect(refusal ? "usable" : "finish", false, "after " + accepted.size() + " accepted pictures: "
                    + failed);
            run.expect("empty-file", Files.exists(file) && Files.size(file) > 0, "the file is lost");
            return;
        }
        Judges.shown(run, input.container().format(), TrackKind.VIDEO, file, Judges.written(accepted, MICROS,
                !reordered), MICROS);
        VideoContent.judge(run, file, sources(accepted.size()), input.codec() != Codec.MJPEG);
        Files.delete(file);
    }
}
