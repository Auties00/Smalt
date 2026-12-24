package com.github.auties00.smalt.harness.siblings;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Timecode;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AmbientViewingEnvironment;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.Chromaticity;
import com.github.auties00.smalt.image.ContentColorVolume;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.property.Streams;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.testkit.image.PictureDump;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.BarData;
import com.github.auties00.smalt.video.FieldOrder;
import com.github.auties00.smalt.video.FramePacking;
import com.github.auties00.smalt.video.FrameSideData;
import com.github.auties00.smalt.video.OmnidirectionalVideo;
import com.github.auties00.smalt.video.PanScan;
import com.github.auties00.smalt.video.VideoDecoder;
import com.github.auties00.smalt.video.VideoDecoderOptions;
import com.github.auties00.smalt.video.VideoDecoders;
import com.github.auties00.smalt.video.VideoEncoder;
import com.github.auties00.smalt.video.VideoEncoderOptions;
import com.github.auties00.smalt.video.VideoEncoders;
import com.github.auties00.smalt.video.VideoFrame;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Random;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * The video codecs behind {@link VideoEncoder} and {@link VideoDecoder}: the same calls get the documented answers from
 * each, siblings mark the same damage, and what one keeps or takes and another does not goes into the report.
 */
@Tag("harness")
@Tag("harness-siblings")
@DisplayName("Siblings match: video codecs")
class VideoSiblingsTest {
    private static final int SIZE = 64;

    private static final int FRAMES = 8;

    private static final String MARKED = "no wrong picture without a mark";

    private static final List<Codec> ALL = List.of(Codec.H264, Codec.HEVC, Codec.VP8, Codec.VP9, Codec.AV1);

    /** Codecs whose streams number their pictures, so that a decoder can tell that one is missing (7.4.3, 7.4.7.1). */
    private static final List<Codec> NUMBERED = List.of(Codec.H264, Codec.HEVC);

    @TestFactory
    @DisplayName("encoders answer the same calls alike")
    Stream<DynamicTest> encoders() throws Exception {
        var cases = List.of(new Case<>("video-encoder", "contract", ALL));
        return Check.of(VideoSiblingsTest.class).cases("contract", cases, VideoSiblingsTest::encoder);
    }

    @TestFactory
    @DisplayName("decoders answer the same calls alike and mark the same damage")
    Stream<DynamicTest> decoders() throws Exception {
        return Check.of(VideoSiblingsTest.class).cases("damage", List.of(
                new Case<>("video-decoder", "h264-hevc", NUMBERED),
                new Case<>("video-decoder", "vp8-vp9-av1", List.of(Codec.VP8, Codec.VP9, Codec.AV1))),
                VideoSiblingsTest::decoder);
    }

    @TestFactory
    @DisplayName("what a frame carries beside its picture")
    Stream<DynamicTest> sideData() throws Exception {
        var cases = List.of(new Case<>("video-encoder", "side-data", ALL));
        return Check.of(VideoSiblingsTest.class).cases("side-data", cases, VideoSiblingsTest::sideData);
    }

    private static VideoEncoderOptions.Builder options() {
        return VideoEncoderOptions.of(SIZE, SIZE, new Rational(25, 1), 200_000).toBuilder().threads(1);
    }

    private static VideoFrame frame(VideoEncoder encoder, int index) {
        return frame(encoder, index, encoder.width(), encoder.height());
    }

    private static VideoFrame frame(VideoEncoder encoder, int index, int width, int height) {
        var ticks = new Rational(1, 25).rescale(1, encoder.timeBase());
        return new VideoFrame(Streams.picture(width, height, index, 7), index * ticks, ticks, false);
    }

    /** What to do with an encoder of a codec, and what came of it. */
    @FunctionalInterface
    private interface Use {
        String apply(VideoEncoder encoder, List<Packet> packets) throws Exception;
    }

    private static String use(Codec codec, Consumer<VideoEncoderOptions.Builder> settings, Use use) throws Exception {
        var options = options();
        settings.accept(options);
        try (var encoder = VideoEncoders.create(codec, options.build())) {
            return use.apply(encoder, new ArrayList<>());
        }
    }

    private static void encoder(List<Codec> codecs, CaseRun run) throws Exception {
        var members = new Members<>(run, codecs);
        Consumer<VideoEncoderOptions.Builder> plain = builder -> {
        };
        members.require("other-size", List.of("IllegalArgumentException"), codec -> use(codec, plain,
                (encoder, packets) -> {
                    encoder.encode(frame(encoder, 0, SIZE + 16, SIZE));
                    return "taken";
                }));
        members.require("null-frame", List.of("NullPointerException"), codec -> use(codec, plain,
                (encoder, packets) -> {
                    encoder.encode(null);
                    return "taken";
                }));
        members.require("poll-first", List.of("null"), codec -> use(codec, plain, (encoder, packets) ->
                String.valueOf(encoder.poll())));
        members.require("finish-nothing", List.of("null"), codec -> use(codec, plain, (encoder, packets) -> {
            encoder.finish();
            return String.valueOf(encoder.poll());
        }));
        // an encoder that documents that it goes on gives one more packet
        members.require("after-finish", List.of("IllegalStateException", "goes on"), codec -> use(codec, plain,
                (encoder, packets) -> {
                    Codecs.encode(encoder, frame(encoder, 0), packets::add);
                    Codecs.finish(encoder, packets::add);
                    Codecs.encode(encoder, frame(encoder, 1), packets::add);
                    Codecs.finish(encoder, packets::add);
                    return packets.size() == 2 ? "goes on" : packets.size() + " packets of 2 frames";
                }));
        members.same("after-finish.same", codec -> use(codec, plain, (encoder, packets) -> {
            Codecs.encode(encoder, frame(encoder, 0), packets::add);
            Codecs.finish(encoder, packets::add);
            Codecs.encode(encoder, frame(encoder, 1), packets::add);
            return "goes on";
        }));
        members.require("bitrate-zero", List.of("IllegalArgumentException"), codec -> use(codec, builder -> builder
                .realtime(true), (encoder, packets) -> {
            encoder.setTargetBitrate(0);
            return "taken";
        }));
        for (var realtime : List.of(false, true)) {
            var suffix = realtime ? ".realtime" : ".file";
            members.require("keyframe" + suffix, List.of("a key frame at 3"), codec -> use(codec, builder -> builder
                    .realtime(realtime).noPeriodicKeyframes(), (encoder, packets) -> {
                for (var index = 0; index < FRAMES; index++) {
                    if (index == 3) {
                        encoder.requestKeyframe();
                    }
                    Codecs.encode(encoder, frame(encoder, index), packets::add);
                }
                Codecs.finish(encoder, packets::add);
                var ticks = new Rational(1, 25).rescale(1, encoder.timeBase());
                var keys = packets.stream().filter(Packet::keyframe).map(packet -> packet.pts() / ticks).toList();
                return keys.equals(List.of(0L, 3L)) ? "a key frame at 3" : "key frames at " + keys;
            }));
            members.require("bitrate-change" + suffix, List.of("follows"), codec -> {
                // the interface leaves open how fast an encoder follows: in the second second after it, it has to have
                // half of what the same encoder codes that had the second rate from the start
                var whole = lastSecond(codec, realtime, 600_000, 600_000);
                var changed = lastSecond(codec, realtime, 64_000, 600_000);
                return changed >= whole / 2 ? "follows" : changed + " bits in the last second, " + whole
                        + " at that rate from the start";
            });
        }
        for (var depth : List.of(10, 12)) {
            members.report("bit-depth-" + depth, codec -> use(codec, builder -> builder.bitDepth(depth),
                    (encoder, packets) -> "taken"));
        }
        for (var chroma : List.of(ChromaFormat.YUV422, ChromaFormat.YUV444, ChromaFormat.MONOCHROME)) {
            members.report("chroma-" + chroma, codec -> use(codec, builder -> builder.chromaFormat(chroma),
                    (encoder, packets) -> "taken"));
        }
        members.report("alpha", codec -> use(codec, builder -> builder.alpha(true), (encoder, packets) -> "taken"));
        members.report("quality", codec -> use(codec, builder -> builder.quality(70), (encoder, packets) -> "taken"));
        for (var side : List.of(1, 2, 15, 17, 8192, 16_384)) {
            members.report("width-" + side, codec -> use(codec, builder -> builder.size(side, 64),
                    (encoder, packets) -> "taken"));
        }
        // the picture an application resizes to
        members.report("odd-size", codec -> use(codec, builder -> builder.size(63, 49), (encoder, packets) -> {
            var picture = ImageOps.crop(Streams.picture(64, 50, 0, 7), 0, 0, 63, 49);
            Codecs.encode(encoder, new VideoFrame(picture, 0, 1, false), packets::add);
            Codecs.finish(encoder, packets::add);
            return packets.size() + " packet";
        }));
    }

    /**
     * Codes three seconds of noise, the first at a rate and the others at another, and returns the bits of the last.
     */
    private static long lastSecond(Codec codec, boolean realtime, long before, long after) throws Exception {
        var bits = new long[1];
        // at this size every level of H.264 and HEVC allows both rates: an encoder keeps to the level it began with
        use(codec, builder -> builder.size(320, 240).bitrate(before).realtime(realtime),
                (encoder, packets) -> {
                    for (var index = 0; index < 75; index++) {
                        if (index == 25) {
                            encoder.setTargetBitrate(after);
                        }
                        Codecs.encode(encoder, frame(encoder, index), packets::add);
                    }
                    Codecs.finish(encoder, packets::add);
                    var start = new Rational(1, 25).rescale(50, encoder.timeBase());
                    bits[0] = 8L * packets.stream().filter(packet -> packet.pts() >= start)
                            .mapToInt(Packet::size).sum();
                    return "";
                });
        return bits[0];
    }

    /** One group of pictures of an outside encoder, so that everything after a lost packet leans on it. */
    private static Recipe stream(Codec codec) {
        var encoder = switch (codec) {
            case H264 -> List.of("libx264", "-bf", "0", "-refs", "1");
            case HEVC -> List.of("libx265", "-x265-params", "log-level=error:bframes=0:ref=1");
            case VP8 -> List.of("libvpx", "-auto-alt-ref", "0");
            case VP9 -> List.of("libvpx-vp9", "-auto-alt-ref", "0", "-lag-in-frames", "0");
            default -> List.of("libaom-av1", "-cpu-used", "8", "-lag-in-frames", "0");
        };
        var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", "testsrc2=size=128x128:rate=25", "-frames:v",
                "16", "-pix_fmt", "yuv420p", "-g", "100", "-c:v"));
        arguments.addAll(encoder);
        return Recipe.ffmpeg("mkv", arguments.toArray(String[]::new));
    }

    private static void decoder(List<Codec> codecs, CaseRun run) throws Exception {
        var members = new Members<>(run, codecs);
        members.require("garbage", List.of("Malformed", "Unsupported.Feature", "nothing"), codec -> decode(codec,
                packets -> packets.set(3, packets.get(3).withData(noise(packets.get(3).size())))).refused());
        Throwing.Function<Codec, String> empty = codec -> decode(codec, packets -> packets.set(3, packets.get(3)
                .withData(new byte[0]))).refused();
        if (codecs.equals(NUMBERED)) {
            members.same("empty-packet", empty);
        } else {
            // the reference decoder of VP8 takes an empty packet for a frame that was dropped, those of VP9 and AV1 do
            // not
            members.report("empty-packet", empty);
        }
        for (var kind : List.of("lost", "cut", "changed")) {
            Throwing.Function<Codec, Damage> damage = codec -> decode(codec, packets -> damage(packets, kind));
            if (codecs.equals(NUMBERED) || kind.equals("cut")) {
                members.require("damage." + kind, List.of(MARKED), codec -> damage.apply(codec).marks());
            } else {
                // nothing in these streams says that a frame is missing or that its bits were others; the join check
                // judges each codec for itself. That a packet ends too early their sizes and markers do tell
                members.report("damage." + kind, codec -> damage.apply(codec).marks());
            }
            members.report("damage." + kind + ".seen", codec -> damage.apply(codec).seen());
        }
    }

    private static void damage(List<Packet> packets, String kind) {
        var packet = packets.get(5);
        switch (kind) {
            case "lost" -> packets.remove(5);
            case "cut" -> packets.set(5, packet.withData(Arrays.copyOf(packet.data(), packet.size() / 2)));
            default -> {
                var data = packet.data().clone();
                for (var index = data.length / 2; index < data.length / 2 + 8; index++) {
                    data[index] ^= 0x55;
                }
                packets.set(5, packet.withData(data));
            }
        }
    }

    private static byte[] noise(int length) {
        var data = new byte[length];
        new Random(11).nextBytes(data);
        return data;
    }

    /** What a decoder made of a damaged stream: its exceptions, the pictures it was sent and
     * shows, and those that differ. */
    private record Damage(TreeSet<String> exceptions, int sent, int shown, int wrong, int marked) {
        String refused() {
            return exceptions.isEmpty() ? "nothing" : String.join(" and ", exceptions);
        }

        String marks() {
            return marked == wrong ? MARKED : "wrong pictures shown as good";
        }

        /** Returns what else a caller sees. */
        String seen() {
            return (shown < sent ? "pictures left out" : "every picture") + ", " + (exceptions.isEmpty()
                    ? "nothing reported" : "an exception");
        }
    }

    private static Damage decode(Codec codec, Consumer<List<Packet>> change) throws Exception {
        var packets = new ArrayList<Packet>();
        VideoTrack track;
        try (var demuxer = Containers.openDemuxer(MediaSource.of(Corpus.file(stream(codec))))) {
            track = (VideoTrack) demuxer.tracks().getFirst();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                packets.add(packet);
            }
        }
        var clean = new HashMap<Long, String>();
        decode(track, packets, frame -> clean.put(frame.pts(), PictureDump.picture(frame.picture())));
        change.accept(packets);
        var counts = new int[3];
        var exceptions = decode(track, packets, frame -> {
            counts[2]++;
            if (!PictureDump.picture(frame.picture()).equals(clean.get(frame.pts()))) {
                counts[0]++;
                counts[1] += frame.damaged() ? 1 : 0;
            }
        });
        return new Damage(exceptions, packets.size(), counts[2], counts[0], counts[1]);
    }

    private static TreeSet<String> decode(VideoTrack track, List<Packet> packets, Consumer<VideoFrame> output)
            throws Exception {
        var exceptions = new TreeSet<String>();
        try (var decoder = VideoDecoders.create(track, VideoDecoderOptions.builder().threads(1).build())) {
            for (var packet : packets) {
                try {
                    Codecs.decode(decoder, packet, output::accept);
                } catch (MediaException reported) {
                    exceptions.add(name(reported));
                    drain(decoder, output, exceptions);
                }
            }
            try {
                Codecs.finish(decoder, output::accept);
            } catch (MediaException reported) {
                exceptions.add(name(reported));
            }
        }
        return exceptions;
    }

    private static void drain(VideoDecoder decoder, Consumer<VideoFrame> output,
                              TreeSet<String> exceptions) throws Exception {
        try {
            Codecs.drain(decoder, output::accept);
        } catch (MediaException reported) {
            exceptions.add(name(reported));
        }
    }

    private static String name(MediaException reported) {
        return reported.getClass().getName().replaceAll(".*MediaException\\$", "").replace('$', '.');
    }

    /** Values a frame can carry, each with how to read it back. */
    private static Map<String, FrameSideData> values() {
        var values = new LinkedHashMap<String, FrameSideData>();
        values.put("captions", FrameSideData.builder().closedCaptions(new byte[]{(byte) 0xFC, (byte) 0x94, 0x20,
                (byte) 0xFC, 0x48, 0x69}).build());
        values.put("field-order", FrameSideData.builder().fieldOrder(FieldOrder.TOP_FIRST).build());
        values.put("frame-packing", FrameSideData.builder().framePacking(new FramePacking(
                FramePacking.Arrangement.SIDE_BY_SIDE, FramePacking.Interpretation.FRAME0_LEFT)).build());
        values.put("orientation", FrameSideData.builder().orientation(Orientation.ofRotation(90, false)).build());
        values.put("ambient-viewing", FrameSideData.builder().ambientViewing(new AmbientViewingEnvironment(314,
                new Chromaticity(0.3127, 0.329))).build());
        values.put("content-color-volume", FrameSideData.builder().contentColorVolume(new ContentColorVolume(List.of(),
                OptionalDouble.of(0.01), OptionalDouble.of(1000), OptionalDouble.of(100))).build());
        values.put("omnidirectional", FrameSideData.builder().omnidirectional(new OmnidirectionalVideo(
                Optional.of(new OmnidirectionalVideo.Equirectangular(Optional.empty())),
                Optional.empty(), Optional.empty(), Optional.empty())).build());
        values.put("hdr10-plus", FrameSideData.builder().hdr10Plus(hdr10Plus()).build());
        values.put("active-format", FrameSideData.builder().activeFormat(10).build());
        values.put("bar-data", FrameSideData.builder().barData(BarData.letterbox(8, 56)).build());
        values.put("pan-scan", FrameSideData.builder().panScan(PanScan.of(new PanScan.Rectangle(16, -16, 16, -16)))
                .build());
        values.put("time-code", FrameSideData.builder().timecodes(List.of(Timecode.parse("01:02:03:04", 25)))
                .build());
        return values;
    }

    /** Writes an HDR10+ message of one window (SMPTE ST 2094-40), without its optional parts. */
    private static byte[] hdr10Plus() {
        var bits = new BigInteger("1");
        // the T.35 header, application version, one window, target luminance, no matrix; then the window: three
        // maxima, an average, one percentile, a bright share; no matrix; no tone mapping; no saturation
        for (var field : new int[][]{{8, 0xB5}, {16, 0x3C}, {16, 1}, {8, 4}, {8, 1}, {2, 1}, {27, 400}, {1, 0},
                {17, 1000}, {17, 2000}, {17, 3000}, {17, 500}, {4, 1}, {7, 99}, {17, 900}, {10, 3}, {1, 0}, {1, 0},
                {1, 0}}) {
            bits = bits.shiftLeft(field[0]).or(BigInteger.valueOf(field[1]));
        }
        var length = bits.bitLength() - 1;
        bits = bits.shiftLeft((8 - length % 8) % 8);
        var bytes = bits.toByteArray();
        // the first byte holds the one that kept the leading zeros
        return Arrays.copyOfRange(bytes, 1, bytes.length);
    }

    private static void sideData(List<Codec> codecs, CaseRun run) throws Exception {
        var members = new Members<>(run, codecs);
        run.expect("values", values().size() > 10, "too few values to compare");
        for (var value : values().entrySet()) {
            members.report("side-data." + value.getKey(), codec -> carried(codec, value.getValue()));
        }
    }

    private static String carried(Codec codec, FrameSideData sideData) throws Exception {
        return use(codec, builder -> {
        }, (encoder, packets) -> {
            for (var index = 0; index < 3; index++) {
                var plain = frame(encoder, index);
                Codecs.encode(encoder, new VideoFrame(plain.picture(), plain.pts(), plain.duration(), false, sideData),
                        packets::add);
            }
            Codecs.finish(encoder, packets::add);
            var track = VideoTrack.builder().id(1).codec(codec).timeBase(encoder.timeBase()).width(SIZE).height(SIZE);
            encoder.codecConfig().ifPresent(track::codecConfig);
            var kept = new int[1];
            decode(track.build(), packets.stream().map(packet -> packet.withTrackId(1)).toList(), frame ->
                    kept[0] += holds(frame.sideData(), sideData) ? 1 : 0);
            return kept[0] == 3 ? "kept" : kept[0] == 0 ? "lost" : "kept by " + kept[0] + " of 3";
        });
    }

    /** Returns whether the one value of a frame that was encoded is among those of a decoded one. */
    private static boolean holds(FrameSideData read, FrameSideData written) {
        return written.closedCaptions().isPresent() && Arrays.equals(written.closedCaptions().get(),
                read.closedCaptions().orElse(null))
                || written.hdr10Plus().isPresent() && Arrays.equals(written.hdr10Plus().get(), read.hdr10Plus()
                .orElse(null))
                || same(written.fieldOrder(), read.fieldOrder()) || same(written.framePacking(), read.framePacking())
                || same(written.orientation(), read.orientation())
                || written.ambientViewing().isPresent() && read.ambientViewing().isPresent()
                || written.contentColorVolume().isPresent() && read.contentColorVolume().isPresent()
                || written.omnidirectional().isPresent() && read.omnidirectional().isPresent()
                || written.activeFormat().isPresent() && written.activeFormat().equals(read.activeFormat())
                || same(written.barData(), read.barData()) || same(written.panScan(), read.panScan())
                || !written.timecodes().isEmpty() && written.timecodes().equals(read.timecodes());
    }

    private static boolean same(Optional<?> written, Optional<?> read) {
        return written.isPresent() && written.equals(read);
    }
}
