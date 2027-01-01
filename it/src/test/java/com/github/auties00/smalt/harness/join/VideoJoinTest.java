package com.github.auties00.smalt.harness.join;

import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.track.Codec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Starts every kind of video stream anywhere and loses, cuts, damages and swaps its packets. */
@Tag("harness")
@Tag("harness-join")
@DisplayName("Start anywhere, lose anything: video decoders")
public class VideoJoinTest {
    // How many packets a fault is tried on besides those around the key frames.
    private static final int PLACES = 10;

    @TestFactory
    @DisplayName("a stream that starts late shows what ffmpeg shows, and no wrong frame as a good one")
    Stream<DynamicTest> late() throws Exception {
        return test("video-late", (video, stream, run) -> VideoRules.faults(run, video, stream,
                Fault.places(video, 40, video.packets.size() - 2).stream().map(index -> Fault.cut(video, index))
                        .toList(), true));
    }

    @TestFactory
    @DisplayName("a lost packet spoils no frame in silence")
    Stream<DynamicTest> lost() throws Exception {
        return test("video-lost", faults(Fault::drop));
    }

    @TestFactory
    @DisplayName("a packet cut short spoils no frame in silence")
    Stream<DynamicTest> cutShort() throws Exception {
        return test("video-short", faults(Fault::truncate));
    }

    @TestFactory
    @DisplayName("a damaged packet spoils no frame in silence")
    Stream<DynamicTest> damaged() throws Exception {
        return test("video-damaged", faults(Fault::damage));
    }

    @TestFactory
    @DisplayName("two swapped packets spoil no frame in silence")
    Stream<DynamicTest> swapped() throws Exception {
        return test("video-swapped", faults(Fault::swap));
    }

    @TestFactory
    @DisplayName("what no other picture refers to can be left out")
    Stream<DynamicTest> thinned() throws Exception {
        return Check.of(VideoJoinTest.class).cases("video-thinned", VideoStreams.cases().stream().filter(input ->
                List.of("closed-gop", "open-gop-pyramid", "temporal-layers", "AVCv1-NRF_MW_E", "AVCv1-SL1_SVA_B",
                        "TSCL_A_VIDYO_5", "av1-1-b8-22-svc-L1T2").contains(input.name())).toList(), (stream, run) -> {
            var video = read(stream, run);
            var kept = video.packets.stream().filter(packet -> !packet.unit().droppable()).toList();
            var left = new ArrayList<Long>();
            video.frames.forEach((pts, shown) -> {
                if (!video.packets.get(shown.packet()).unit().droppable()) {
                    left.add(pts);
                }
            });
            run.measure("dropped", video.packets.size() - kept.size());
            if (kept.size() == video.packets.size()) {
                throw new IllegalStateException("nothing to leave out");
            }
            var decoded = Decoded.of(video.codec, CodedVideo.packets(kept), 1);
            run.expect("thinned.exact", decoded.error() == null && decoded.failures() == 0
                    && decoded.frames().stream().map(Decoded.Frame::pts).toList().equals(left)
                    && decoded.frames().stream().allMatch(frame -> VideoRules.exact(video, frame)),
                    "without " + (video.packets.size() - kept.size()) + " pictures nothing refers to: "
                            + VideoRules.picture(video, decoded));
            run.expect("thinned.unmarked", decoded.frames().stream().noneMatch(Decoded.Frame::damaged),
                    "pictures nothing refers to are missed: " + VideoRules.picture(video, decoded));
        });
    }

    @TestFactory
    @DisplayName("the slices of a Baseline picture may come in any order")
    Stream<DynamicTest> slices() throws Exception {
        return Check.of(VideoJoinTest.class).cases("video-slice-order",
                VideoStreams.cases(VideoStreams.Trait.ANY_SLICE_ORDER), (stream, run) -> {
            var video = read(stream, run);
            var packets = new ArrayList<CodedVideo.Coded>();
            for (var packet : video.packets) {
                var units = new ArrayList<byte[]>();
                var slices = new ArrayList<byte[]>();
                for (var unit : packet.unit().units()) {
                    if (AccessUnits.coded(unit, false)) {
                        slices.addFirst(unit);
                    } else if (AccessUnits.type(unit, false) == 7) {
                        // H.264 A.2.1: constraint_set1_flag promises, among others, that the slices are in order
                        var set = unit.clone();
                        set[2] &= (byte) ~0x40;
                        units.add(set);
                    } else {
                        units.add(unit);
                    }
                }
                units.addAll(slices);
                packets.add(video.with(packet, units));
            }
            var decoded = Decoded.of(video.codec, CodedVideo.packets(packets), 1);
            // ffmpeg does not support the tool; it agreed with the decode of the slices in order
            run.expect("slices.exact", decoded.error() == null && decoded.failures() == 0
                    && decoded.frames().equals(video.uncut.frames()), "with the slices of every picture reversed: "
                    + VideoRules.picture(video, decoded));
        });
    }

    // Codecs a caller handles with the same code, because their streams are damaged in the same ways.
    private record Siblings(List<Codec> codecs, Fault.Maker maker) {
    }

    @TestFactory
    @DisplayName("sibling codecs report the same damage in the same way")
    Stream<DynamicTest> siblings() throws Exception {
        var cases = new ArrayList<Case<Siblings>>();
        for (var codecs : List.of(List.of(Codec.H264, Codec.HEVC), List.of(Codec.VP8, Codec.VP9, Codec.AV1))) {
            var format = codecs.stream().map(codec -> codec.name().toLowerCase(Locale.ROOT))
                    .collect(Collectors.joining("+"));
            cases.add(new Case<>(format, "lost", new Siblings(codecs, Fault::drop)));
            cases.add(new Case<>(format, "short", new Siblings(codecs, Fault::truncate)));
            cases.add(new Case<>(format, "late", new Siblings(codecs, Fault::cut)));
        }
        return Check.of(VideoJoinTest.class).cases("video-siblings", cases, (siblings, run) -> {
            var answers = new LinkedHashMap<Codec, Map<String, Boolean>>();
            for (var input : VideoStreams.cases(VideoStreams.Trait.PLAIN)) {
                var stream = input.input();
                if (!siblings.codecs().contains(stream.codec())) {
                    continue;
                }
                var video = read(stream, run);
                // in the middle of a group of 12 pictures, each predicted from the one before
                var fault = siblings.maker().make(video, 5);
                var decoded = Decoded.of(video.codec, CodedVideo.packets(fault.packets()), 1);
                answers.put(stream.codec(), answers(video, fault, decoded));
                run.measure(stream.codec().name(), VideoRules.picture(video, decoded));
            }
            run.expect("siblings.all", answers.size() == siblings.codecs().size(), "streams of " + answers.keySet());
            run.expect("siblings.same", answers.values().stream().distinct().count() == 1, "a caller sees " + answers);
        });
    }

    // What a caller learns of a fault in the middle of a group of pictures, in words.
    private static Map<String, Boolean> answers(CodedVideo video, Fault fault, Decoded decoded) {
        var shown = new HashMap<Integer, Decoded.Frame>();
        decoded.frames().forEach(frame -> {
            var known = video.frames.get(frame.pts());
            if (known != null) {
                shown.put(known.packet(), frame);
            }
        });
        var at = shown.get(fault.packet());
        var after = shown.get(fault.packet() + 1);
        var out = new LinkedHashMap<String, Boolean>();
        out.put("a failure is thrown", decoded.failures() > 0);
        out.put("the frame is shown", at != null);
        out.put("the frame is marked", at != null && at.damaged());
        out.put("the next frame is shown", after != null);
        out.put("the next frame is marked", after != null && after.damaged());
        out.put("the next key frame is shown unmarked", shown.containsKey(12) && !shown.get(12).damaged());
        return out;
    }

    /** {@return the codec and the name of every stream {@link #fault} takes, in its order} */
    public static java.nio.file.Path file(int stream) throws Exception {
        return Corpus.file(VideoStreams.cases().get(stream).input().recipe());
    }

    /** {@return the names of the streams} */
    public static List<String> streams() {
        return VideoStreams.cases().stream().map(input -> input.format() + "/" + input.name()).toList();
    }

    /** What {@link #fault} does to a stream. */
    public enum Change {
        /** It starts late. */
        LATE,
        /** A packet is lost. */
        LOST,
        /** A packet is cut short. */
        SHORT,
        /** Bytes of a packet change. */
        DAMAGED,
        /** Two packets change places. */
        SWAPPED
    }

    private static final Map<Integer, CodedVideo> VIDEOS = new HashMap<>();

    /**
     * States the rules of this class for one fault of one stream.
     *
     * @param run the run
     * @param stream the index of the stream among {@link #streams}
     * @param change what is done to it
     * @param place where, from 0 for the first packet up to 1
     * @param listed whether ffmpeg is asked which frames there are
     */
    public static void fault(CaseRun run, int stream, Change change, double place, boolean listed) throws Exception {
        var input = VideoStreams.cases().get(stream).input();
        var video = VIDEOS.get(stream);
        if (video == null) {
            video = CodedVideo.read(input.codec(), Corpus.file(input.recipe()));
            VIDEOS.put(stream, video);
        }
        // a picture that is wrong or gone without a fault as well would not be one that the fault took
        VideoRules.uncut(run, video, input);
        var last = video.packets.size() - (change == Change.LATE ? 2 : 3);
        var index = Math.min(last, 1 + (int) (place * last));
        VideoRules.faults(run, video, input, List.of(switch (change) {
            case LATE -> Fault.cut(video, index);
            case LOST -> Fault.drop(video, index);
            case SHORT -> Fault.truncate(video, index);
            case DAMAGED -> Fault.damage(video, index);
            case SWAPPED -> Fault.swap(video, index);
        }), listed);
    }

    private interface Body {
        void run(CodedVideo video, VideoStreams.Stream stream, CaseRun run) throws Exception;
    }

    private static Body faults(Fault.Maker maker) {
        // the last two packets stay: the frame before the repeated key frame and that one
        return (video, stream, run) -> VideoRules.faults(run, video, stream, Fault.places(video, PLACES,
                video.packets.size() - 3).stream().map(index -> maker.make(video, index)).toList(), true);
    }

    private static Stream<DynamicTest> test(String operation, Body body) throws Exception {
        return Check.of(VideoJoinTest.class).cases(operation, VideoStreams.cases(), (stream, run) -> {
            var video = read(stream, run);
            body.run(video, stream, run);
        });
    }

    // Reads a stream and states that its decode from the start is that of the reference decoder.
    private static CodedVideo read(VideoStreams.Stream stream, CaseRun run) throws Exception {
        var video = CodedVideo.read(stream.codec(), Corpus.file(stream.recipe()));
        VideoRules.uncut(run, video, stream);
        return video;
    }
}
