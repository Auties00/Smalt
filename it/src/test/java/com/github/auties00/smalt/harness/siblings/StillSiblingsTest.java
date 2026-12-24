package com.github.auties00.smalt.harness.siblings;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.avif.AvifEncoder;
import com.github.auties00.smalt.image.avif.AvifEncoderOptions;
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.image.heic.HeicCodec;
import com.github.auties00.smalt.image.heic.HeicEncoder;
import com.github.auties00.smalt.image.heic.HeicEncoderOptions;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * The still encoders behind {@link Images}, and HEIC over its two codecs: every size a format allows can be written,
 * and what one of them keeps, takes or does by itself and another does not goes into the report.
 */
@Tag("harness")
@Tag("harness-siblings")
@DisplayName("Siblings match: still encoders")
class StillSiblingsTest {
    @TestFactory
    @DisplayName("still encoders answer the same calls alike")
    Stream<DynamicTest> stills() throws Exception {
        var formats = Arrays.stream(ImageFormat.values()).filter(Images::isEncodable).toList();
        return Check.of(StillSiblingsTest.class).cases("contract", List.of(new Case<>("still-encoder", "all", formats)),
                StillSiblingsTest::contract);
    }

    @TestFactory
    @DisplayName("HEIC codes a picture alike over HEVC and H.264")
    Stream<DynamicTest> heic() throws Exception {
        return Check.of(StillSiblingsTest.class).cases("contract", List.of(new Case<>("heic", "hevc-avc",
                List.of(HeicCodec.HEVC, HeicCodec.AVC))), StillSiblingsTest::heic);
    }

    @TestFactory
    @DisplayName("animation writers and readers answer the same calls alike")
    Stream<DynamicTest> animations() throws Exception {
        var formats = Arrays.stream(ImageFormat.values()).filter(Images::isAnimationEncodable).toList();
        return Check.of(StillSiblingsTest.class).cases("contract", List.of(new Case<>("animation", "all", formats)),
                StillSiblingsTest::animation);
    }

    private static byte[] animate(ImageFormat format, int frames, long micros) throws Exception {
        var out = new ByteArrayOutputStream();
        try (var sink = MediaSink.of(out); var writer = Images.openAnimationWriter(format, 32, 32, sink)) {
            for (var frame = 0; frame < frames; frame++) {
                writer.write(picture(32, 32 - 2 * frame, false, 32), micros);
            }
            writer.finish();
        }
        return out.toByteArray();
    }

    private static void animation(List<ImageFormat> formats, CaseRun run) throws Exception {
        var members = new Members<>(run, formats);
        members.require("frames", List.of("3"), format -> {
            var frames = 0;
            try (var reader = Images.openAnimation(MediaSource.of(animate(format, 3, 40_000)))) {
                while (reader.read() != null) {
                    frames++;
                }
            }
            return Integer.toString(frames);
        });
        members.require("probed", List.of("animated, 3 frames"), format -> {
            var info = Images.probe(animate(format, 3, 40_000));
            return (info.animated() ? "animated, " : "still, ") + info.frameCount() + " frames";
        });
        members.require("negative-duration", List.of("IllegalArgumentException"), format -> {
            animate(format, 1, -1);
            return "taken";
        });
        members.report("one-frame", format -> {
            try (var reader = Images.openAnimation(MediaSource.of(animate(format, 1, 40_000)))) {
                return reader.frameCount() + " frame of " + reader.read().durationMicros() + " us";
            }
        });
        members.report("seekable", format -> {
            try (var reader = Images.openAnimation(MediaSource.of(animate(format, 3, 40_000)))) {
                return Boolean.toString(reader.isSeekable());
            }
        });
        members.report("zero-duration", format -> {
            animate(format, 2, 0);
            return "taken";
        });
    }

    /** A picture whose upper half is flat and whose lower half is noise: what adaptive quantization treats apart. */
    private static RgbaPicture picture(int width, int height, boolean alpha) {
        return picture(width, height / 2, alpha, height);
    }

    /** As above, flat down to a row. */
    private static RgbaPicture picture(int width, int flat, boolean alpha, int height) {
        var pixels = new byte[width * height * 4];
        var random = new Random(9);
        for (var index = 0; index < width * height; index++) {
            var busy = index >= width * flat;
            for (var channel = 0; channel < 3; channel++) {
                pixels[index * 4 + channel] = (byte) (busy ? random.nextInt(256) : 100 + index % width * 20 / width);
            }
            pixels[index * 4 + 3] = (byte) (alpha ? index % 256 : 255);
        }
        return RgbaPicture.of(width, height, width * 4, pixels, alpha);
    }

    private static DecodedImage trip(ImageFormat format, Picture picture, ImageEncoderOptions options)
            throws Exception {
        return Images.decode(Images.encode(picture, format, options));
    }

    private static void contract(List<ImageFormat> formats, CaseRun run) throws Exception {
        var members = new Members<>(run, formats);
        var plain = ImageEncoderOptions.defaults();
        // ICO alone has a list of sizes, up to 256
        for (var size : new int[][]{{1, 1}, {1, 7}, {7, 1}, {17, 33}, {255, 3}}) {
            var name = size[0] + "x" + size[1];
            members.require("size-" + name, List.of(name), format -> {
                var image = trip(format, picture(size[0], size[1], false), plain);
                return image.picture().width() + "x" + image.picture().height();
            });
        }
        members.require("null-picture", List.of("NullPointerException"), format -> {
            Images.encode(null, format);
            return "taken";
        });
        members.report("alpha", format -> trip(format, picture(32, 32, true), plain).picture() instanceof RgbaPicture
                rgba && !rgba.hasAlpha() ? "lost" : "kept or in another form");
        members.report("16-bit", format -> {
            var pixels = new short[32 * 32 * 4];
            for (var index = 0; index < pixels.length; index++) {
                pixels[index] = (short) (index * 61);
            }
            var data = Images.encode(Rgba16Picture.of(32, 32, 32 * 4, pixels, false), format, plain);
            var deep = Images.decode(data, ImageDecoderOptions.builder()
                    .highBitDepth(true).build()).picture();
            return deep instanceof Rgba16Picture rgba ? rgba.bitDepth() + " bits" : deep.getClass().getSimpleName();
        });
        members.report("exif", format -> trip(format, picture(32, 32, false), ImageEncoderOptions.builder().exif(exif())
                .build()).exif().isPresent() ? "kept" : "lost");
        members.report("xmp", format -> trip(format, picture(32, 32, false), ImageEncoderOptions.builder().xmp(XMP
                .getBytes(StandardCharsets.UTF_8)).build()).xmp().isPresent() ? "kept" : "lost");
        members.report("color-profile", format -> trip(format, picture(32, 32, false), ImageEncoderOptions.builder()
                .colorProfile(ColorProfile.displayP3()).build()).colorProfile().isPresent() ? "kept" : "lost");
        members.report("orientation", format -> trip(format, picture(32, 16, false), ImageEncoderOptions.builder()
                .orientation(Orientation.ofRotation(90, false)).build()).orientation() == Orientation.ofRotation(90,
                false) ? "kept" : "lost");
        members.report("lossless", format -> {
            var picture = picture(32, 32, false);
            var read = trip(format, picture, ImageEncoderOptions.lossless()).picture();
            return read instanceof RgbaPicture rgba && Arrays.equals(rgba.pixels(), picture.pixels()) ? "exact"
                    : "not exact";
        });
        for (var quality : List.of(0, 100)) {
            members.report("quality-" + quality, format -> {
                trip(format, picture(32, 32, false), ImageEncoderOptions.ofQuality(quality));
                return "taken";
            });
        }
    }

    private static final String XMP = "<x:xmpmeta xmlns:x='adobe:ns:meta/'><rdf:RDF xmlns:rdf='http://www.w3.org/1999/"
            + "02/22-rdf-syntax-ns#'><rdf:Description rdf:about='' xmlns:dc='http://purl.org/dc/elements/1.1/' "
            + "dc:format='image/x'/></rdf:RDF></x:xmpmeta>";

    /** Returns an EXIF block with one tag, the maker of the camera (EXIF 3.0 section 4.6.4). */
    private static byte[] exif() {
        return ByteBuffer.allocate(32).put("MM".getBytes(StandardCharsets.US_ASCII)).putShort((short) 42).putInt(8)
                .putShort((short) 1).putShort((short) 0x010F).putShort((short) 2).putInt(4).put(new byte[]{'A', 'c',
                        'm', 0}).putInt(0).array();
    }

    private static void heic(List<HeicCodec> codecs, CaseRun run) throws Exception {
        var members = new Members<>(run, codecs);
        members.require("size-1x1", List.of("1x1"), codec -> {
            var image = Images.decode(HeicEncoder.encode(picture(1, 1, false), options(codec).build()));
            return image.picture().width() + "x" + image.picture().height();
        });
        members.report("quantizer", codec -> quantizer(run, codec));
        for (var depth : List.of(10, 12)) {
            members.report("bit-depth-" + depth, codec -> {
                HeicEncoder.encode(picture(32, 32, false), options(codec).bitDepth(depth).build());
                return "taken";
            });
        }
        members.report("lossless", codec -> {
            HeicEncoder.encode(picture(32, 32, false), options(codec).lossless(true).build());
            return "taken";
        });
        members.report("alpha", codec -> Images.decode(HeicEncoder.encode(picture(32, 32, true), options(codec)
                .build())).picture() instanceof RgbaPicture rgba && !rgba.hasAlpha() ? "lost" : "kept");
        for (var chroma : List.of(ChromaFormat.YUV422,
                ChromaFormat.YUV444)) {
            members.report("chroma-" + chroma, codec -> {
                HeicEncoder.encode(picture(32, 32, false), options(codec).chromaFormat(chroma).build());
                return "taken";
            });
        }
        // the third of the family has no codec to choose
        run.expect("avif", AvifEncoder.encode(picture(1, 1, false), AvifEncoderOptions.defaults()).length > 0, "");
    }

    private static HeicEncoderOptions.Builder options(HeicCodec codec) {
        return HeicEncoderOptions.builder().codec(codec);
    }

    /**
     * Returns whether the quantizer changes within a picture at the defaults, as ffmpeg finds it: the flag of the
     * picture parameters for HEVC, the quantizers of the macroblocks for H.264.
     */
    private static String quantizer(CaseRun run, HeicCodec codec) throws Exception {
        var file = Scratch.directory("siblings").resolve("quantizer." + (codec == HeicCodec.HEVC ? "hevc" : "h264"));
        Files.write(file, elementary(HeicEncoder.encode(picture(256, 256, false), options(codec).build()), codec));
        if (codec == HeicCodec.HEVC) {
            var result = Oracle.execute(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), null, List.of("-v",
                    "verbose", "-i", file.toString(), "-c", "copy", "-bsf:v", "trace_headers", "-f", "null", "-"));
            var flag = result.stderr().lines().filter(line -> line.contains("cu_qp_delta_enabled_flag")).findFirst()
                    .orElseThrow(() -> new IllegalStateException("ffmpeg names no cu_qp_delta_enabled_flag: "
                            + result.stderr()));
            return flag.endsWith("1") ? "adapts" : "constant";
        }
        // codecview paints each block in a chroma that stands for its quantizer
        var painted = run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-export_side_data", "venc_params", "-i",
                file.toString(), "-vf", "codecview=qp=1,format=yuv420p,extractplanes=u", "-f", "rawvideo", "-");
        var quantizers = new TreeSet<Byte>();
        for (var value : painted) {
            quantizers.add(value);
        }
        run.measure("quantizers", quantizers.size());
        return quantizers.size() > 1 ? "adapts" : "constant";
    }

    /** Makes an elementary stream of the only item of a HEIC file: its parameter sets, then its slices. */
    private static byte[] elementary(byte[] heic, HeicCodec codec) {
        var out = new ByteArrayOutputStream();
        var file = ByteBuffer.wrap(heic);
        var text = new String(heic, StandardCharsets.ISO_8859_1);
        var config = text.indexOf(codec == HeicCodec.HEVC ? "hvcC" : "avcC") + 4;
        if (codec == HeicCodec.HEVC) {
            var position = config + 23;
            for (var arrays = heic[config + 22]; arrays > 0; arrays--) {
                var count = file.getShort(position + 1);
                position += 3;
                for (; count > 0; count--) {
                    position = unit(out, heic, position + 2, file.getShort(position));
                }
            }
        } else {
            var position = config + 6;
            for (var count = heic[config + 5] & 31; count > 0; count--) {
                position = unit(out, heic, position + 2, file.getShort(position));
            }
            for (var count = heic[position++]; count > 0; count--) {
                position = unit(out, heic, position + 2, file.getShort(position));
            }
        }
        var data = text.indexOf("mdat");
        var end = data - 4 + file.getInt(data - 4);
        for (var position = data + 4; position < end; ) {
            position = unit(out, heic, position + 4, file.getInt(position));
        }
        return out.toByteArray();
    }

    private static int unit(ByteArrayOutputStream out, byte[] data, int position, int length) {
        out.writeBytes(new byte[]{0, 0, 0, 1});
        out.write(data, position, length);
        return position + length;
    }
}
