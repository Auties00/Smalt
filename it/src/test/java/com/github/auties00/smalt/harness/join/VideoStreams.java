package com.github.auties00.smalt.harness.join;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.VideoEncoder;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.h264.encoder.H264Encoder;
import com.github.auties00.smalt.video.h264.encoder.H264EncoderOptions;
import com.github.auties00.smalt.video.h264.encoder.H264PacketFormat;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoder;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoderOptions;
import com.github.auties00.smalt.video.hevc.encoder.HevcPacketFormat;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipFile;

/** The table of elementary video streams: codec x structure x encoder, and conformance vectors. */
final class VideoStreams {
    /**
     * One row of the table.
     *
     * @param codec the codec
     * @param name the structure of the stream, or the vector
     * @param recipe the file, Annex B or IVF
     * @param traits what a check needs to know of it
     */
    record Stream(Codec codec, String name, Recipe recipe, List<Trait> traits) {
        boolean fields() {
            return traits.contains(Trait.FIELDS);
        }
    }

    enum Trait {
        /** The pictures are fields, which HM writes one by one. */
        FIELDS,
        /** Made for the comparison of codecs: one key frame every 12 pictures, no reordering. */
        PLAIN,
        /** Several slices a picture in the Baseline profile, whose slices may come in any order. */
        ANY_SLICE_ORDER
    }

    private VideoStreams() {
        throw new AssertionError();
    }

    static List<Case<Stream>> cases(Trait... traits) {
        return all().stream().filter(stream -> stream.traits().containsAll(Arrays.asList(traits)))
                .map(stream -> new Case<>(stream.codec().name().toLowerCase(Locale.ROOT), stream.name(), stream))
                .toList();
    }

    static List<Stream> all() {
        var rows = new ArrayList<Stream>();
        x264(rows, "plain", "yuv420p", "keyint=12:min-keyint=12:scenecut=0:bframes=0", Trait.PLAIN);
        x264(rows, "closed-gop", "yuv420p", "keyint=12:min-keyint=12:scenecut=0:bframes=2");
        x264(rows, "open-gop", "yuv420p", "keyint=12:min-keyint=12:scenecut=0:bframes=2:open-gop=1");
        x264(rows, "open-gop-pyramid", "yuv420p",
                "keyint=12:min-keyint=12:scenecut=0:bframes=5:b-adapt=0:b-pyramid=normal:ref=4:open-gop=1");
        x264(rows, "intra-refresh", "yuv420p", "keyint=12:intra-refresh=1:scenecut=0:bframes=0");
        x264(rows, "intra-refresh-b-frames", "yuv420p", "keyint=12:intra-refresh=1:scenecut=0:bframes=2:ref=3");
        x264(rows, "slices", "yuv420p", "keyint=12:min-keyint=12:scenecut=0:bframes=2:slices=4");
        x264(rows, "interlaced-mbaff", "yuv420p", "keyint=12:min-keyint=12:scenecut=0:bframes=2:tff=1:open-gop=1");
        x264(rows, "10-bit", "yuv420p10le", "keyint=12:min-keyint=12:scenecut=0:bframes=2:open-gop=1");
        x264(rows, "10-bit-4:2:2-intra-refresh", "yuv422p10le",
                "keyint=12:intra-refresh=1:scenecut=0:bframes=0");
        // Baseline: constrained baseline forbids what the test of the slice order needs, which clears that flag
        rows.add(new Stream(Codec.H264, "baseline-slices", content("h264", "yuv420p", "-c:v", "libx264", "-profile:v",
                "baseline", "-x264-params", "keyint=12:min-keyint=12:scenecut=0:slices=4"),
                List.of(Trait.ANY_SLICE_ORDER)));

        x265(rows, "plain", "yuv420p", "keyint=12:min-keyint=12:scenecut=0:bframes=0:open-gop=0", Trait.PLAIN);
        x265(rows, "closed-gop", "yuv420p", "keyint=12:min-keyint=12:scenecut=0:bframes=3:open-gop=0");
        x265(rows, "open-gop", "yuv420p", "keyint=12:min-keyint=12:scenecut=0:bframes=3:open-gop=1");
        x265(rows, "open-gop-pyramid", "yuv420p",
                "keyint=12:min-keyint=12:scenecut=0:bframes=5:b-adapt=0:b-pyramid=1:ref=4:open-gop=1");
        x265(rows, "intra-refresh", "yuv420p", "keyint=12:intra-refresh=1:scenecut=0:bframes=0");
        x265(rows, "temporal-layers", "yuv420p",
                "keyint=16:min-keyint=16:scenecut=0:bframes=3:b-adapt=0:temporal-layers=3:open-gop=0");
        x265(rows, "slices", "yuv420p", "keyint=12:min-keyint=12:scenecut=0:bframes=2:slices=2:open-gop=1");
        x265(rows, "10-bit", "yuv420p10le", "keyint=12:min-keyint=12:scenecut=0:bframes=3:open-gop=1");
        x265(rows, "10-bit-intra-refresh", "yuv420p10le", "keyint=12:intra-refresh=1:scenecut=0:bframes=0");

        // x265 does not promise exact pictures at its recovery points; Smalt's encoders do, for a decoder to keep
        rows.add(new Stream(Codec.H264, "smalt-intra-refresh", smalt("h264", "h264 intra refresh 10", () ->
                new H264Encoder(176, 320, H264EncoderOptions.builder().frameRate(new Rational(25, 1)).intraRefresh(10)
                        .packetFormat(H264PacketFormat.ANNEX_B).build())), List.of()));
        rows.add(new Stream(Codec.HEVC, "smalt-intra-refresh", smalt("hevc", "hevc intra refresh 5", () ->
                new HevcEncoder(176, 320, HevcEncoderOptions.builder().frameRate(new Rational(25, 1)).intraRefresh(5)
                        .packetFormat(HevcPacketFormat.ANNEX_B).build())), List.of()));

        ivf(rows, Codec.VP8, "plain", "yuv420p", List.of(Trait.PLAIN), "-c:v", "libvpx", "-g", "12", "-keyint_min",
                "12", "-auto-alt-ref", "0", "-lag-in-frames", "0");
        ivf(rows, Codec.VP8, "alternate-references", "yuv420p", List.of(), "-c:v", "libvpx", "-g", "12",
                "-auto-alt-ref", "1", "-lag-in-frames", "16", "-b:v", "150k");
        ivf(rows, Codec.VP8, "error-resilient-partitions", "yuv420p", List.of(), "-c:v", "libvpx", "-g", "12",
                "-error-resilient", "partitions", "-slices", "4");
        ivf(rows, Codec.VP9, "plain", "yuv420p", List.of(Trait.PLAIN), "-c:v", "libvpx-vp9", "-g", "12",
                "-keyint_min", "12", "-auto-alt-ref", "0", "-lag-in-frames", "0");
        ivf(rows, Codec.VP9, "alternate-references", "yuv420p", List.of(), "-c:v", "libvpx-vp9", "-g", "12",
                "-auto-alt-ref", "1", "-lag-in-frames", "16", "-b:v", "150k");
        ivf(rows, Codec.VP9, "error-resilient", "yuv420p", List.of(), "-c:v", "libvpx-vp9", "-g", "12",
                "-error-resilient", "default");
        ivf(rows, Codec.VP9, "10-bit", "yuv420p10le", List.of(), "-c:v", "libvpx-vp9", "-g", "12");
        ivf(rows, Codec.AV1, "plain", "yuv420p", List.of(Trait.PLAIN), "-c:v", "libaom-av1", "-cpu-used", "8", "-g",
                "12", "-keyint_min", "12", "-lag-in-frames", "0");
        ivf(rows, Codec.AV1, "pyramid", "yuv420p", List.of(), "-c:v", "libaom-av1", "-cpu-used", "8", "-g", "12",
                "-lag-in-frames", "19");
        ivf(rows, Codec.AV1, "forward-key-frames", "yuv420p", List.of(), "-c:v", "libaom-av1", "-cpu-used", "8",
                "-g", "16", "-lag-in-frames", "19", "-aom-params", "enable-fwd-kf=1");
        ivf(rows, Codec.AV1, "tiles", "yuv420p", List.of(), "-c:v", "libaom-av1", "-cpu-used", "8", "-g", "12",
                "-tiles", "2x2");
        ivf(rows, Codec.AV1, "10-bit", "yuv420p10le", List.of(), "-c:v", "libaom-av1", "-cpu-used", "8", "-g", "12");
        ivf(rows, Codec.AV1, "svt-open-gop", "yuv420p", List.of(), "-c:v", "libsvtav1", "-preset", "10", "-g", "17",
                "-svtav1-params", "irefresh-type=1");

        for (var name : List.of("AVCv1-NRF_MW_E", "AVCv1-MR1_BT_A", "AVCv1-MR3_TANDBERG_B", "AVCv1-MIDR_MW_D",
                "AVCv1-SL1_SVA_B", "AVCv1-CVSEFDFT3_Sony_E", "AVCv1-Sharp_MP_Field_1_B", "AVCv1-Sharp_MP_PAFF_1r2",
                "AVCv1-cavlc_mot_picaff0_full_B", "AVCv1-CAPAMA3_Sand_F", "AVCv1-MR6_BT_B", "AVCv1-MR9_BT_B",
                "FRExt-HCAFF1_HHI_B", "FRExt-HCAMFF1_HHI_B", "FRExt-Hi422FR1_SONY_A")) {
            rows.add(new Stream(Codec.H264, name, member("h264-" + name + ".zip", "h264"), List.of()));
        }
        for (var name : List.of("RAP_A_docomo_6", "RAP_B_Bossen_2", "NUT_A_ericsson_5", "TSCL_A_VIDYO_5",
                "NoOutPrior_A_Qualcomm_1", "NoOutPrior_B_Qualcomm_1", "RPS_A_docomo_5", "RPS_B_qualcomm_5",
                "RPS_E_qualcomm_5", "LTRPSPS_A_Qualcomm_1", "POC_A_Bossen_3", "CAINIT_A_SHARP_4",
                "SLPPLP_A_VIDYO_2", "TILES_B_Cisco_1", "ENTP_C_Qualcomm_1", "CONFWIN_A_Sony_1",
                "INITQP_B_Main10_Sony_1")) {
            rows.add(new Stream(Codec.HEVC, name, member("hevc-v1-" + name + ".zip", "hevc"), List.of()));
        }
        for (var name : List.of("av1-1-b8-22-svc-L1T2", "av1-1-b8-04-cdfupdate", "av1-1-b8-06-mfmv")) {
            rows.add(new Stream(Codec.AV1, name, Recipe.hosted("av1-" + name + ".ivf"), List.of()));
        }
        rows.add(new Stream(Codec.AV1, "switch-frame", Recipe.hosted("av1-fate-switch_frame.ivf"), List.of()));
        return List.copyOf(rows);
    }

    private static void x264(List<Stream> rows, String name, String format, String parameters, Trait... traits) {
        rows.add(new Stream(Codec.H264, name, content("h264", format, "-c:v", "libx264", "-x264-params", parameters),
                List.of(traits)));
    }

    private static void x265(List<Stream> rows, String name, String format, String parameters, Trait... traits) {
        // one pool: the output of x265 depends on the number of frame threads otherwise
        rows.add(new Stream(Codec.HEVC, name, content("hevc", format, "-c:v", "libx265", "-x265-params",
                "log-level=error:frame-threads=1:" + parameters), List.of(traits)));
    }

    private static void ivf(List<Stream> rows, Codec codec, String name, String format, List<Trait> traits,
                            String... options) {
        rows.add(new Stream(codec, name, content("ivf", format, options), traits));
    }

    /** Codes 1.6 s of moving content with hard edges, 176x144 at 25 frames a second. */
    private static Recipe content(String extension, String format, String... options) {
        var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", "testsrc2=size=176x144:rate=25:duration=1.6",
                "-pix_fmt", format));
        arguments.addAll(List.of(options));
        return Recipe.ffmpeg(extension, arguments.toArray(String[]::new));
    }

    /** Codes 1.6 s of the same content, 176x320, with an encoder of Smalt into Annex B. */
    private static Recipe smalt(String extension, String name, Throwing.Supplier<VideoEncoder> encoders) {
        var width = 176;
        var height = 320;
        var raw = Recipe.ffmpeg("yuv", "-f", "lavfi", "-i", "testsrc2=size=" + width + "x" + height
                + ":rate=25:duration=1.6", "-pix_fmt", "yuv420p", "-f", "rawvideo");
        return Recipe.java(name, extension, List.of(raw), (inputs, output) -> {
            try (var in = Files.newInputStream(inputs.getFirst()); var out = Files.newOutputStream(output);
                 var encoder = encoders.get()) {
                for (var i = 0; ; i++) {
                    var y = in.readNBytes(width * height);
                    if (y.length == 0) {
                        break;
                    }
                    var picture = YuvPicture.allocate(width, height, ChromaFormat.YUV420, false,
                            ColorInfo.BT601_LIMITED);
                    copy(y, picture.y(), width, picture.yStride());
                    copy(in.readNBytes(width * height / 4), picture.u(), width / 2, picture.uvStride());
                    copy(in.readNBytes(width * height / 4), picture.v(), width / 2, picture.uvStride());
                    Codecs.encode(encoder, new VideoFrame(picture, i, 1, false), packet -> out.write(packet.data()));
                }
                Codecs.finish(encoder, packet -> out.write(packet.data()));
            }
        });
    }

    private static void copy(byte[] samples, byte[] plane, int width, int stride) {
        for (var row = 0; row * width < samples.length; row++) {
            System.arraycopy(samples, row * width, plane, row * stride, width);
        }
    }

    /** Takes the bitstream out of the archive of a vector. */
    private static Recipe member(String vector, String extension) {
        return Recipe.java("bitstream of " + vector, extension, List.of(Recipe.hosted(vector)), (inputs, output) -> {
            try (var zip = new ZipFile(inputs.getFirst().toFile())) {
                var entries = zip.stream().filter(entry -> entry.getName().toLowerCase(Locale.ROOT)
                        .matches(".*\\.(264|jsv|26l|avc|jvt|h264|bit|bin|bits)")).toList();
                if (entries.size() != 1) {
                    throw new IllegalStateException(vector + " holds the bitstreams " + entries);
                }
                Files.write(output, zip.getInputStream(entries.getFirst()).readAllBytes());
            }
        });
    }
}
