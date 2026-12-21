package com.github.auties00.smalt.internal.sei;

import com.github.auties00.smalt.image.AmbientViewingEnvironment;
import com.github.auties00.smalt.image.Chromaticity;
import com.github.auties00.smalt.image.ContentColorVolume;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.FramePacking;
import com.github.auties00.smalt.video.OmnidirectionalVideo;
import com.github.auties00.smalt.video.OmnidirectionalVideo.Equirectangular;
import com.github.auties00.smalt.video.OmnidirectionalVideo.GeneralizedCubemap;
import com.github.auties00.smalt.video.OmnidirectionalVideo.RegionWisePacking;
import com.github.auties00.smalt.video.OmnidirectionalVideo.SphereRotation;
import com.github.auties00.smalt.video.OmnidirectionalVideo.Viewports;
import com.github.auties00.smalt.video.VideoFrame;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Random;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The checks the H.264 and HEVC decoders share for the Rec. ITU-T H.274 viewing SEI messages they carry (payload
 * types 148, 149, 150, 151, 153, 154, 155, 156 and 204): messages are written here with the syntax of H.264/H.265
 * Annex D (which is that of H.274) and inserted into encoder streams with {@link SeiWriter#insert}. The expected
 * values are computed from the syntax values with the units of the semantics, independently of the decoder; the
 * ambient viewing environment is also checked against ffprobe, which reports it on the frames whose access unit
 * carries one.
 */
public final class ViewingSeiCases {
    private static final double DEGREE = 1.0 / 65536;

    private ViewingSeiCases() {
    }

    /** Writes an ambient viewing environment payload. */
    public static byte[] ambient(long illuminance, int x, int y) {
        return new SeiWriter.Bits().u(32, illuminance).u(16, x).u(16, y).bytes();
    }

    private static AmbientViewingEnvironment ambientValue(long illuminance, int x, int y) {
        return new AmbientViewingEnvironment(illuminance * 0.0001, new Chromaticity(x * 0.00002, y * 0.00002));
    }

    /** Writes a content colour volume payload with every value present. */
    private static byte[] volume(boolean persist) {
        return new SeiWriter.Bits().flag(false).flag(persist).flag(true).flag(true).flag(true).flag(true).u(2, 0)
                .u(32, 15_000).u(32, 30_000).u(32, 7_500).u(32, 3_000).u(32, 32_000).u(32, 16_500)
                .u(32, 100).u(32, 9_000_000).u(32, 1_000_000).bytes();
    }

    private static final ContentColorVolume VOLUME = new ContentColorVolume(List.of(
            new ContentColorVolume.Coordinate(15_000 * 0.00002, 30_000 * 0.00002),
            new ContentColorVolume.Coordinate(7_500 * 0.00002, 3_000 * 0.00002),
            new ContentColorVolume.Coordinate(32_000 * 0.00002, 16_500 * 0.00002)), OptionalDouble.of(100 * 1e-7),
            OptionalDouble.of(9_000_000 * 1e-7), OptionalDouble.of(1_000_000 * 1e-7));

    /** Writes a cancelling payload of a message whose first bit is its cancel flag. */
    private static byte[] cancel() {
        return new SeiWriter.Bits().flag(true).bytes();
    }

    /** Writes a sample aspect ratio information payload. */
    public static byte[] aspect(boolean persist, int idc, int width, int height) {
        var bits = new SeiWriter.Bits().flag(false).flag(persist).u(8, idc);
        if (idc == 255) {
            bits.u(16, width).u(16, height);
        }
        return bits.bytes();
    }

    /** Writes an equirectangular projection payload, with guard bands when {@code type} is not negative. */
    private static byte[] equirectangular(boolean persist, int type, int left, int right) {
        var bits = new SeiWriter.Bits().flag(false).flag(persist).flag(type >= 0).u(2, 0);
        if (type >= 0) {
            bits.u(3, type).u(8, left).u(8, right);
        }
        return bits.bytes();
    }

    /** Writes a sphere rotation payload, the angles in units of 2^-16 degrees. */
    private static byte[] rotation(boolean persist, int yaw, int pitch, int roll) {
        return new SeiWriter.Bits().flag(false).flag(persist).u(6, 0).u(32, yaw).u(32, pitch).u(32, roll).bytes();
    }

    /** Writes a region-wise packing payload of two regions, the second with guard bands. */
    private static byte[] regionWisePacking(boolean persist) {
        return new SeiWriter.Bits().flag(false).flag(persist).flag(false).u(5, 0).u(8, 2)
                .u(32, 256).u(32, 128).u(16, 128).u(16, 96)
                .u(4, 0).u(3, 0).flag(false).u(32, 128).u(32, 128).u(32, 0).u(32, 0)
                .u(16, 64).u(16, 96).u(16, 0).u(16, 0)
                .u(4, 0).u(3, 5).flag(true).u(32, 128).u(32, 128).u(32, 0).u(32, 128)
                .u(16, 64).u(16, 96).u(16, 0).u(16, 64)
                .u(8, 2).u(8, 2).u(8, 0).u(8, 0).flag(true).u(3, 1).u(3, 2).u(3, 3).u(3, 0).u(3, 0).bytes();
    }

    private static final RegionWisePacking PACKING = new RegionWisePacking(false, 256, 128, 128, 96, List.of(
            new RegionWisePacking.Region(0, 128, 128, 0, 0, 64, 96, 0, 0, Optional.empty()),
            new RegionWisePacking.Region(5, 128, 128, 0, 128, 64, 96, 0, 64, Optional.of(
                    new RegionWisePacking.RegionGuardBands(2, 2, 0, 0, true, List.of(1, 2, 3, 0))))));

    /** Writes an omnidirectional viewport payload; each viewport is azimuth, elevation, tilt and the two ranges. */
    private static byte[] viewports(int id, boolean persist, long[]... viewports) {
        var bits = new SeiWriter.Bits().u(10, id).flag(false).flag(persist).u(4, viewports.length - 1);
        for (var viewport : viewports) {
            for (var value : viewport) {
                bits.u(32, value);
            }
        }
        return bits.bytes();
    }

    private static final Viewports VIEWPORTS = new Viewports(3, List.of(
            new Viewports.Viewport(10, -20, 0, 90, 60), new Viewports.Viewport(-170, 80, 5, 360, 180)));

    private static byte[] viewports() {
        return viewports(3, true, new long[]{10 << 16, -20 << 16, 0, 90 << 16, 60 << 16},
                new long[]{-170 << 16, 80 << 16, 5 << 16, 360L << 16, 180 << 16});
    }

    /** Writes a generalized cubemap projection payload of six faces with packing type 0 and mapping function 0. */
    private static byte[] cubemap(boolean persist) {
        var bits = new SeiWriter.Bits().flag(false).flag(persist).u(3, 0).u(2, 0);
        for (var face = 0; face < 6; face++) {
            bits.u(3, 5 - face).u(2, face % 4);
        }
        return bits.flag(false).bytes();
    }

    private static final GeneralizedCubemap CUBEMAP = new GeneralizedCubemap(0, 0, List.of(
            new GeneralizedCubemap.Face(5, 0, 0, false, 0, false), new GeneralizedCubemap.Face(4, 1, 0, false, 0, false),
            new GeneralizedCubemap.Face(3, 2, 0, false, 0, false), new GeneralizedCubemap.Face(2, 3, 0, false, 0, false),
            new GeneralizedCubemap.Face(1, 0, 0, false, 0, false), new GeneralizedCubemap.Face(0, 1, 0, false, 0, false)),
            Optional.empty());

    private static Object[] message(int type, byte[] payload) {
        return new Object[]{type, payload};
    }

    /**
     * Checks the persistence, cancellation and ignore rules on an 8-picture stream without reordering whose
     * pictures 0 and 4 are IDR pictures.
     *
     * @param hevc whether the stream is HEVC
     * @param clean the stream
     * @param decode decodes a stream into its frames
     */
    public static void persistence(boolean hevc, byte[] clean, Throwing.Function<byte[], List<VideoFrame>> decode)
            throws Exception {
        var first = ambientValue(1_000_000, 15_635, 16_450);
        var second = ambientValue(3_140_000, 15_000, 16_000);
        var checkerboard = SeiWriter.framePacking(hevc, 0, 0, false, 1, false, false, false, false, false, false,
                new int[]{0, 0, 0, 0}, 0, false);
        var messages = new HashMap<Integer, List<Object[]>>();
        messages.put(0, List.<Object[]>of(message(148, ambient(1_000_000, 15_635, 16_450)), message(149, volume(true)),
                message(150, equirectangular(true, 2, 8, 6)), message(154, rotation(true, -90 * 65536 - 32768,
                        45 * 65536, 1)), message(155, regionWisePacking(true)), message(156, viewports())));
        messages.put(1, List.<Object[]>of(message(204, aspect(false, 2, 0, 0))));
        messages.put(2, List.<Object[]>of(message(149, cancel()), message(154, cancel())));
        messages.put(3, List.<Object[]>of(message(148, ambient(3_140_000, 15_000, 16_000)), message(150, cancel()),
                message(153, cubemap(false))));
        messages.put(5, List.<Object[]>of(message(45, checkerboard), message(150, equirectangular(false, -1, 0, 0))));
        // an omnidirectional viewport with a reserved identifier is ignored
        messages.put(6, List.<Object[]>of(message(150, equirectangular(false, -1, 0, 0)), message(156, viewports(600, true,
                new long[]{0, 0, 0, 1 << 16, 1 << 16}))));
        var stream = SeiWriter.insert(clean, hevc, true, picture -> messages.containsKey(picture)
                ? List.of(SeiWriter.nal(hevc, messages.get(picture))) : List.of());
        var frames = decode.apply(stream).stream().map(VideoFrame::sideData).toList();
        assertEquals(8, frames.size());
        var guarded = new Equirectangular(Optional.of(new Equirectangular.GuardBands(2, 8, 6)));
        var rotation = new SphereRotation(-90.5, 45, DEGREE);
        var full = omni(guarded, rotation, PACKING, VIEWPORTS);
        var ambients = new AmbientViewingEnvironment[]{first, first, first, second, null, null, null, null};
        var volumes = new ContentColorVolume[]{VOLUME, VOLUME, null, null, null, null, null, null};
        var aspects = new Rational[]{null, new Rational(12, 11), null, null, null, null, null, null};
        var omnis = new OmnidirectionalVideo[]{full, full, omni(guarded, null, PACKING, VIEWPORTS),
                omni(CUBEMAP, null, PACKING, VIEWPORTS), null, null,
                omni(new Equirectangular(Optional.empty()), null, null, null), null};
        for (var i = 0; i < frames.size(); i++) {
            var frame = frames.get(i);
            assertEquals(Optional.ofNullable(ambients[i]), frame.ambientViewing(), "ambient viewing of frame " + i);
            assertEquals(Optional.ofNullable(volumes[i]), frame.contentColorVolume(), "color volume of frame " + i);
            assertEquals(Optional.ofNullable(aspects[i]), frame.sampleAspectRatio(), "sample aspect of frame " + i);
            assertEquals(Optional.ofNullable(omnis[i]), frame.omnidirectional(), "omnidirectional of frame " + i);
        }
        // a checkerboard arrangement is not one under which a projection applies
        assertEquals(FramePacking.Arrangement.CHECKERBOARD, frames.get(5).framePacking().orElseThrow().arrangement());
    }

    /**
     * Returns a stream with a NAL unit inserted before the first slice of every picture.
     *
     * @param clean the stream
     * @param hevc whether the stream is HEVC
     * @param unit the NAL unit, its header included
     * @return the stream
     */
    public static byte[] insertEach(byte[] clean, boolean hevc, byte[] unit) {
        return SeiWriter.insert(clean, hevc, false, picture -> List.of(unit));
    }

    /** Writes a cubemap projection payload (payload type 151): its cancel flag and its persistence flag. */
    private static byte[] cubemapProjection(boolean persist) {
        return new SeiWriter.Bits().flag(false).flag(persist).bytes();
    }

    /**
     * Checks that the cubemap projection message (payload type 151) is reported with its persistence and
     * cancellation, and gives way to an equirectangular projection, on an 8-picture stream without reordering whose
     * pictures 0 and 4 are IDR pictures.
     *
     * @param hevc whether the stream is HEVC
     * @param clean the stream
     * @param decode decodes a stream into its frames
     */
    public static void cubemapProjection(boolean hevc, byte[] clean,
                                         Throwing.Function<byte[], List<VideoFrame>> decode) throws Exception {
        var messages = new HashMap<Integer, List<Object[]>>();
        messages.put(0, List.<Object[]>of(message(151, cubemapProjection(true))));
        messages.put(2, List.<Object[]>of(message(151, cancel())));
        messages.put(5, List.<Object[]>of(message(151, cubemapProjection(false))));
        messages.put(6, List.<Object[]>of(message(150, equirectangular(false, -1, 0, 0)),
                message(151, cubemapProjection(false))));
        var stream = SeiWriter.insert(clean, hevc, true, picture -> messages.containsKey(picture)
                ? List.of(SeiWriter.nal(hevc, messages.get(picture))) : List.of());
        var frames = decode.apply(stream).stream().map(VideoFrame::sideData).toList();
        assertEquals(8, frames.size());
        var cubemap = omni(new OmnidirectionalVideo.Cubemap(), null, null, null);
        var omnis = new OmnidirectionalVideo[]{cubemap, cubemap, null, null, null, cubemap,
                omni(new Equirectangular(Optional.empty()), null, null, null), null};
        for (var i = 0; i < frames.size(); i++) {
            assertEquals(Optional.ofNullable(omnis[i]), frames.get(i).omnidirectional(), "omnidirectional of frame " + i);
        }
    }

    private static OmnidirectionalVideo omni(OmnidirectionalVideo.Projection projection, SphereRotation rotation,
                                             RegionWisePacking packing, Viewports viewports) {
        return new OmnidirectionalVideo(Optional.of(projection), Optional.ofNullable(rotation),
                Optional.ofNullable(packing), Optional.ofNullable(viewports));
    }

    /**
     * Checks that messages that apply to one picture only follow their picture into output order on a stream with
     * B frames: picture {@code i} in decoding order carries a sample aspect ratio of {@code (i + 1):1} without
     * persistence, and the order of the ratios of the output frames must be the display order ffprobe gives.
     *
     * @param hevc whether the stream is HEVC
     * @param clean the stream, with reordering
     * @param scratch writes a stream to a scratch file for ffprobe
     * @param decode decodes a stream into its frames
     */
    public static void outputOrder(boolean hevc, byte[] clean, Throwing.Function<byte[], Path> scratch,
                                   Throwing.Function<byte[], List<VideoFrame>> decode) throws Exception {
        var stream = SeiWriter.insert(clean, hevc, true,
                picture -> List.of(SeiWriter.nal(hevc, 204, aspect(false, 255, picture + 1, 1))));
        var probe = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-show_frames", "-show_entries", "frame=pkt_pos", "-of", "csv=p=0", scratch.apply(stream).toString())),
                StandardCharsets.UTF_8);
        var positions = probe.lines().filter(line -> !line.isBlank())
                .map(line -> Long.parseLong(line.split(",")[0].trim())).toList();
        var sorted = positions.stream().sorted().toList();
        var frames = decode.apply(stream);
        assertEquals(positions.size(), frames.size());
        var reordered = false;
        for (var i = 0; i < frames.size(); i++) {
            var decodeIndex = sorted.indexOf(positions.get(i));
            reordered |= decodeIndex != i;
            assertEquals(Optional.of(new Rational(decodeIndex + 1, 1)), frames.get(i).sideData().sampleAspectRatio(),
                    "frame " + i);
        }
        assertTrue(reordered, "the stream reorders its pictures");
    }

    /**
     * Checks the ambient viewing environment against ffprobe on a 9-picture stream without reordering whose pictures
     * 0, 3 and 6 are IDR pictures. The first coded video sequence carries an environment on pictures 0 and 1, the
     * second none, the third one on its IDR picture (H.264 and H.265 require one on the first picture of a sequence
     * that carries any). Every environment ffprobe reports for a frame of the first or third sequence must be the one
     * Smalt reports, and each environment lasts in decoding order to the end of its sequence.
     *
     * <p>The frames of the second sequence are left out of the comparison: ffmpeg 8.0's HEVC decoder keeps reporting
     * the last environment of the previous sequence on them, while H.265 says the message persists "until the end of
     * the CLVS" (as H.264 says for the coded video sequence and H.274 for VVC); its H.264 decoder reports nothing on
     * them, as Smalt does.
     *
     * @param hevc whether the stream is HEVC
     * @param clean the stream
     * @param scratch writes a stream to a scratch file for ffprobe
     * @param decode decodes a stream into its frames
     */
    public static void ambientMatchesFfprobe(boolean hevc, byte[] clean, Throwing.Function<byte[], Path> scratch,
                                             Throwing.Function<byte[], List<VideoFrame>> decode) throws Exception {
        Map<Integer, long[]> carried = Map.of(0, new long[]{1_000_000, 15_635, 16_450},
                1, new long[]{2_500_000, 31_270, 32_900}, 6, new long[]{12_345, 50_000, 1});
        var stream = SeiWriter.insert(clean, hevc, true, picture -> carried.containsKey(picture)
                ? List.of(SeiWriter.nal(hevc, 148, ambient(carried.get(picture)[0], (int) carried.get(picture)[1],
                (int) carried.get(picture)[2]))) : List.of());
        var probe = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-show_frames", "-show_entries", "frame=pkt_pos:frame_side_data", "-of", "flat",
                scratch.apply(stream).toString())), StandardCharsets.UTF_8);
        var reported = new HashMap<Integer, AmbientViewingEnvironment>();
        var values = new HashMap<String, String>();
        for (var line : probe.lines().toList()) {
            var equals = line.indexOf('=');
            if (equals > 0) {
                values.put(line.substring(0, equals), line.substring(equals + 1).replace("\"", ""));
            }
        }
        for (var frame = 0; values.containsKey("frames.frame." + frame + ".pkt_pos"); frame++) {
            for (var side = 0; ; side++) {
                var prefix = "frames.frame." + frame + ".side_data_list.side_data." + side + ".";
                var type = values.get(prefix + "side_data_type");
                if (type == null) {
                    break;
                }
                if (type.equals("Ambient viewing environment")) {
                    reported.put(frame, new AmbientViewingEnvironment(ratio(values.get(prefix + "ambient_illuminance")),
                            new Chromaticity(ratio(values.get(prefix + "ambient_light_x")),
                                    ratio(values.get(prefix + "ambient_light_y")))));
                }
            }
        }
        assertTrue(reported.keySet().containsAll(carried.keySet()), "ffprobe reports the carried environments");
        var frames = decode.apply(stream);
        assertEquals(9, frames.size());
        var compared = 0;
        for (var entry : reported.entrySet()) {
            var index = entry.getKey();
            if (index / 3 == 1) {
                continue;
            }
            var expected = entry.getValue();
            var actual = frames.get(index).sideData().ambientViewing().orElseThrow();
            assertEquals(expected.illuminance(), actual.illuminance(), 1e-9, "illuminance of frame " + index);
            assertEquals(expected.ambientLight().x(), actual.ambientLight().x(), 1e-9, "light x of frame " + index);
            assertEquals(expected.ambientLight().y(), actual.ambientLight().y(), 1e-9, "light y of frame " + index);
            compared++;
        }
        assertTrue(compared >= carried.size());
        assertEquals(frames.get(1).sideData().ambientViewing(), frames.get(2).sideData().ambientViewing(),
                "the environment lasts to the end of its coded video sequence");
        for (var i = 3; i < 6; i++) {
            assertTrue(frames.get(i).sideData().ambientViewing().isEmpty(), "a sequence without one: frame " + i);
        }
        for (var i = 7; i < 9; i++) {
            assertEquals(frames.get(6).sideData().ambientViewing(), frames.get(i).sideData().ambientViewing());
        }
    }

    private static double ratio(String fraction) {
        var parts = fraction.split("/");
        return Double.parseDouble(parts[0]) / Double.parseDouble(parts[1]);
    }

    /**
     * Inserts random payloads of the viewing message types into a stream and checks the decoder neither throws nor
     * loses a frame.
     *
     * @param hevc whether the stream is HEVC
     * @param clean the stream
     * @param decode decodes a stream into its frames
     */
    public static void randomPayloads(boolean hevc, byte[] clean, Throwing.Function<byte[], List<VideoFrame>> decode)
            throws Exception {
        var expected = decode.apply(clean).size();
        int[] types = {148, 149, 150, 151, 153, 154, 155, 156, 204};
        var random = new Random(hevc ? 265 : 264);
        for (var round = 0; round < 40; round++) {
            var stream = SeiWriter.insert(clean, hevc, false, picture -> {
                var messages = new ArrayList<Object[]>();
                for (var type : types) {
                    var payload = new byte[random.nextInt(40)];
                    random.nextBytes(payload);
                    messages.add(message(type, payload));
                }
                return List.of(SeiWriter.nal(hevc, messages));
            });
            var frames = decode.apply(stream);
            assertEquals(expected, frames.size(), "round " + round);
            assertFalse(frames.stream().anyMatch(frame -> frame.picture() == null));
        }
    }
}
