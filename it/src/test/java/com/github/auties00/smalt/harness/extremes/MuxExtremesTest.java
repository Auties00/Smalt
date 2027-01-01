package com.github.auties00.smalt.harness.extremes;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.property.Catalog;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.transcode.OutputContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Coded packets with extreme times through every muxer whose container stores times: each value is in the file as it
 * was written, or the call that passes it refuses it and what was written before makes a file.
 */
@Tag("harness")
@Tag("harness-extremes")
@DisplayName("Extreme values: muxers")
public class MuxExtremesTest {
    /** The containers that store when a packet is presented; the others only store packets one after the other. */
    public static final List<OutputContainer> TIMED = List.of(OutputContainer.MP4, OutputContainer.MOV,
            OutputContainer.FRAGMENTED_MP4, OutputContainer.MATROSKA, OutputContainer.WEBM, OutputContainer.MPEG_TS);

    /** Units a caller may count in: microseconds, and the clock of MPEG. */
    private static final List<Rational> BASES = List.of(new Rational(1, 1_000_000), new Rational(1, 90_000));

    /**
     * A stream with extreme times and the muxer that gets it.
     *
     * @param container the container
     * @param codec the codec
     * @param timing the times
     * @param base the unit the times count in
     */
    public record Input(OutputContainer container, Codec codec, Timing timing, Rational base) {
    }

    private static List<Case<Input>> inputs() {
        var cases = new ArrayList<Case<Input>>();
        for (var container : TIMED) {
            // H.264 has frames out of order, which take another field; the others stand for all that have none
            var codecs = new ArrayList<Codec>();
            container.videoCodecs().stream().filter(codec -> codec == Codec.H264 || codec == Codec.VP9
                    || codec == Codec.HEVC).forEach(codecs::add);
            codecs.add(container.audioCodecs().getFirst());
            for (var codec : codecs) {
                for (var base : BASES) {
                    for (var timing : Timing.all()) {
                        if (codec.kind() == TrackKind.AUDIO && (timing.longest() == 1
                                || timing.place() != Timing.MIDDLE)) {
                            // the packets of a sound would overlap, and nothing comes after the last one
                            continue;
                        }
                        if (container == OutputContainer.MPEG_TS && base.denominator() == 90_000
                                && timing.longest() > 1L << 30 && (codec != Codec.H264
                                || timing.name().matches(".*[+-]1|.*min"))) {
                            // hours of clock packets, a file of up to 450 MB each: once is enough
                            continue;
                        }
                        cases.add(new Case<>(id(container) + "/" + id(codec), timing.name() + "-of-"
                                + base.denominator(), new Input(container, codec, timing, base)));
                    }
                }
            }
        }
        return cases;
    }

    public static String id(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    @TestFactory
    @DisplayName("a time is stored as it is or refused at once")
    Stream<DynamicTest> mux() throws Exception {
        return Check.of(MuxExtremesTest.class).cases("mux", inputs(), MuxExtremesTest::mux);
    }

    private static Track timed(Track track, Rational base) {
        return switch (track) {
            case VideoTrack video -> video.toBuilder().timeBase(base).duration(-1).frameRate(new Rational(30, 1))
                    .build();
            case AudioTrack audio -> audio.toBuilder().timeBase(base).duration(-1).build();
            default -> throw new IllegalStateException("no times for " + track);
        };
    }

    /** States the rules for one stream. */
    public static void mux(Input input, CaseRun run) throws Exception {
        var stream = Catalog.stream(input.container(), input.codec());
        var track = timed(stream.track(), input.base());
        var audio = track instanceof AudioTrack;
        // the usual frame: what the codec says of a sound; of a picture a thirtieth of a second, since 40 ms is what
        // TsDemuxer puts between two parts of a stream
        var ticks = audio ? stream.track().timeBase().rescale(stream.packets().get(1).duration(), input.base())
                : input.base().denominator() / 30;
        var count = Timing.FRAMES;
        var packets = input.timing().apply(stream.packets().subList(0, count).stream().map(packet -> packet
                .withTrackId(track.id())).toList(), ticks, audio,
                input.container() == OutputContainer.MPEG_TS);
        var file = Scratch.directory("extremes").resolve("mux-" + input.hashCode() + "." + input.container()
                .extension());
        Files.deleteIfExists(file);
        var written = new ArrayList<Packet>();
        var refusal = false;
        try (var sink = new BoundedSink(file); var muxer = Containers.openMuxer(input.container(), sink)) {
            muxer.addTrack(track);
            for (var packet : packets) {
                try {
                    muxer.writePacket(packet);
                } catch (IllegalArgumentException | MediaException refused) {
                    run.measure("refused", written.size() + ": " + refused);
                    var extreme = Timing.firstExtreme(packets, ticks);
                    run.expect("refused.call", written.size() == extreme, "packet " + written.size() + " is refused, "
                            + (extreme > packets.size() ? "and none is extreme" : "packet " + extreme
                            + " is the first with an extreme value") + ": " + refused);
                    var reordered = packets.stream().anyMatch(other -> other.pts() != other.dts());
                    run.expect("refused.value", !input.timing().storable(input.container().format(), input.base(),
                            ticks, reordered), "the container stores every one of these times: " + refused);
                    refusal = true;
                    break;
                }
                written.add(packet);
            }
            if (input.container() == OutputContainer.MPEG_TS) {
                run.expect("accepted", refusal || input.timing().storable(input.container().format(), input.base(),
                        ticks, false), "the muxer takes a jump past half of the clock, which no reader can"
                        + " tell from one back");
            }
            muxer.finish();
            sink.finish();
        } catch (BoundedSink.Overflow | OutOfMemoryError overflow) {
            // finish() gathers what it is going to write
            run.expect("bounded", false, "after " + written.size() + " packets: " + overflow);
            Files.deleteIfExists(file);
            return;
        } catch (MediaException | RuntimeException failed) {
            run.expect(refusal ? "usable" : "finish", false, "after " + written.size() + " accepted packets: "
                    + failed);
            run.expect("empty-file", Files.exists(file) && Files.size(file) > 0, "the file is lost");
            return;
        }
        var lasting = !audio && packets.stream().allMatch(packet -> packet.pts() == packet.dts());
        Judges.state(run, input.container().format(), track.kind(), file, Judges.written(written, input.base(),
                lasting),
                input.base());
        Files.delete(file);
    }
}
