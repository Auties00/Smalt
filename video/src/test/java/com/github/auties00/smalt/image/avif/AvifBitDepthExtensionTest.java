package com.github.auties00.smalt.image.avif;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.gainmap.GainMap;
import com.github.auties00.smalt.image.gainmap.GainMapChannel;
import com.github.auties00.smalt.image.gainmap.GainMapMetadata;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.internal.heif.HeifFile;
import com.github.auties00.smalt.internal.heif.HeifItem;
import com.github.auties00.smalt.internal.heif.HeifProperty;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.video.av1.internal.SequenceHeader;
import com.github.auties00.smalt.video.av1.internal.encoder.StillTesting;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the 16-bit AVIF files the encoder writes as two coded images recombined by an AVIF 1.2 sample transform
 * item ({@code sato}): the item layout and expressions of libavif's bit depth extension recipes (checked against
 * libavif's {@code weld_sato_12B_8B_q0.avif}), lossless round trips, lossy coding closer to the 16-bit source than
 * the 12-bit image alone, and the backward-compatible primary image that libavif, which ignores the transform,
 * decodes as the most significant bits of the picture.
 */
class AvifBitDepthExtensionTest {
    private static final ImageDecoderOptions WIDE = ImageDecoderOptions.builder().highBitDepth(true).build();

    private static final Duration TIMEOUT = Duration.ofMinutes(2);

    private static Yuv16Picture deep(int width, int height, int layout, long seed) {
        return (Yuv16Picture) AvifEncoderCompositionTest.picture(StillTesting.synthetic(width, height, layout, 16,
                seed), ColorInfo.JPEG);
    }

    private static AvifEncoderOptions.Builder sixteen(AvifBitDepthExtension recipe) {
        return AvifEncoderOptions.lossless().toBuilder().speed(9).bitDepth(16).bitDepthExtension(recipe);
    }

    private static short[][] planes(Yuv16Picture picture) {
        var out = new short[picture.chromaFormat().hasChroma() ? 3 : 1][];
        out[0] = copy(picture.y(), picture.yStride(), picture.width(), picture.height());
        if (out.length == 3) {
            out[1] = copy(picture.u(), picture.uvStride(), picture.chromaWidth(), picture.chromaHeight());
            out[2] = copy(picture.v(), picture.uvStride(), picture.chromaWidth(), picture.chromaHeight());
        }
        return out;
    }

    private static short[] copy(short[] plane, int stride, int width, int height) {
        var out = new short[width * height];
        for (var y = 0; y < height; y++) {
            System.arraycopy(plane, y * stride, out, y * width, width);
        }
        return out;
    }

    private static HeifItem sato(HeifFile file) {
        return file.items().stream().filter(item -> item.type().equals("sato")).findFirst().orElseThrow();
    }

    @Nested
    @DisplayName("lossless coding")
    class Lossless {
        @ParameterizedTest
        @EnumSource(AvifBitDepthExtension.class)
        @DisplayName("restore every 16-bit sample of a 4:4:4 and a 4:2:0 picture")
        void roundTrip(AvifBitDepthExtension recipe) throws IOException, MediaException.Unsupported, MediaException,
                InterruptedException {
            for (var layout : new int[]{SequenceHeader.LAYOUT_I444, SequenceHeader.LAYOUT_I420}) {
                var source = deep(97, 61, layout, 3);
                var data = AvifEncoder.encode(source, sixteen(recipe).build());
                var decoded = assertInstanceOf(Yuv16Picture.class,
                        AvifDecoder.decode(MediaSource.of(data), WIDE).picture());
                assertEquals(16, decoded.bitDepth());
                var expected = planes(source);
                var actual = planes(decoded);
                for (var plane = 0; plane < expected.length; plane++) {
                    assertArrayEquals(expected[plane], actual[plane], recipe + " plane " + plane);
                }
            }
        }

        @Test
        @DisplayName("restore a 16-bit RGBA picture, alpha included, through the identity matrix and a grid")
        void rgbaGrid() throws IOException, MediaException.Unsupported, MediaException.Malformed, MediaException,
                InterruptedException {
            var source = Rgba16Picture.allocate(150, 70, true);
            var pixels = source.pixels();
            for (var y = 0; y < 70; y++) {
                for (var x = 0; x < 150; x++) {
                    var i = y * source.stride() + 4 * x;
                    pixels[i] = (short) (x * 431 + y * 17);
                    pixels[i + 1] = (short) (y * 937);
                    pixels[i + 2] = (short) ((x ^ y) * 1021);
                    pixels[i + 3] = (short) (65535 - x * 300);
                }
            }
            var data = AvifEncoder.encode(source, AvifEncoderOptions.lossless().toBuilder().speed(9).bitDepth(16)
                    .gridTileSize(64).build());
            var file = HeifFile.parse(MediaSource.of(data), MediaLimits.DEFAULT);
            assertEquals("grid", file.primaryItem().type());
            var decoded = ImageOps.toRgba16(AvifDecoder.decode(MediaSource.of(data), WIDE).picture());
            for (var y = 0; y < 70; y++) {
                for (var x = 0; x < 150 * 4; x++) {
                    assertEquals(pixels[y * source.stride() + x], decoded.pixels()[y * decoded.stride() + x],
                            "sample " + x + "," + y);
                }
            }
        }
    }

    @Nested
    @DisplayName("file layout")
    class Layout {
        @Test
        @DisplayName("write libavif's sato payload and item layout for the overlapping 12 and 8-bit recipe")
        void matchesLibavif() throws IOException, MediaException.Malformed, MediaException.Unsupported,
                MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
            var reference = Files.readAllBytes(Conformance.vector("avif-libavif-weld_sato_12B_8B_q0.avif"));
            var referenceFile = HeifFile.parse(MediaSource.of(reference), MediaLimits.DEFAULT);
            var data = AvifEncoder.encode(deep(64, 48, SequenceHeader.LAYOUT_I444, 1), AvifEncoderOptions.builder()
                    .quality(50).speed(9).bitDepth(16).bitDepthExtension(AvifBitDepthExtension.OVERLAP_12_8).build());
            var file = HeifFile.parse(MediaSource.of(data), MediaLimits.DEFAULT);
            for (var parsed : List.of(referenceFile, file)) {
                var bytes = parsed == file ? data : reference;
                var sato = sato(parsed);
                var inputs = sato.references("dimg");
                assertEquals(2, inputs.length);
                assertEquals(parsed.primaryItem().id(), inputs[0]);
                assertTrue(parsed.item(inputs[1]).isHidden());
                assertEquals(12, parsed.primaryItem().property(HeifProperty.PixelInformation.class).depths()[0]);
                assertEquals(8, parsed.item(inputs[1]).property(HeifProperty.PixelInformation.class).depths()[0]);
                assertEquals(16, sato.property(HeifProperty.PixelInformation.class).depths()[0]);
                var group = parsed.entityGroups().stream().filter(g -> g.type().equals("altr")).findFirst()
                        .orElseThrow();
                assertArrayEquals(new int[]{sato.id(), parsed.primaryItem().id()}, group.entities());
                if (parsed == file) {
                    assertArrayEquals(referenceFile.readItem(MediaSource.of(reference), sato(referenceFile),
                            MediaLimits.DEFAULT), file.readItem(MediaSource.of(bytes), sato, MediaLimits.DEFAULT));
                }
            }
        }

        @Test
        @DisplayName("give the primary image the most significant bits, which libavif decodes ignoring the transform")
        void backwardCompatible() throws Exception {
            Oracle.assume(Oracle.Tool.AVIFDEC);
            var source = deep(64, 48, SequenceHeader.LAYOUT_I444, 9);
            for (var recipe : List.of(AvifBitDepthExtension.SPLIT_8_8, AvifBitDepthExtension.SPLIT_12_4)) {
                var data = AvifEncoder.encode(source, sixteen(recipe).quality(60).build());
                var directory = Files.createTempDirectory("avif-sato");
                try {
                    var avif = Files.write(directory.resolve("deep.avif"), data);
                    var y4m = directory.resolve("deep.y4m");
                    Oracle.run(Oracle.Tool.AVIFDEC, TIMEOUT, List.of(avif.toString(), y4m.toString()));
                    var bytes = Files.readAllBytes(y4m);
                    var start = 0;
                    for (var lines = 0; lines < 2; start++) {
                        if (bytes[start] == '\n') {
                            lines++;
                        }
                    }
                    var shift = recipe == AvifBitDepthExtension.SPLIT_8_8 ? 8 : 4;
                    var wide = shift == 4;
                    var expected = planes(source);
                    var offset = start;
                    for (var plane = 0; plane < 3; plane++) {
                        for (var i = 0; i < expected[plane].length; i++) {
                            int actual;
                            if (wide) {
                                actual = (bytes[offset] & 0xFF) | (bytes[offset + 1] & 0xFF) << 8;
                                offset += 2;
                            } else {
                                actual = bytes[offset++] & 0xFF;
                            }
                            assertEquals((expected[plane][i] & 0xFFFF) >>> shift, actual,
                                    recipe + " plane " + plane + " sample " + i);
                        }
                    }
                } finally {
                    try (var files = Files.list(directory)) {
                        for (var file : files.toList()) {
                            Files.delete(file);
                        }
                    }
                    Files.delete(directory);
                }
            }
        }
    }

    @Nested
    @DisplayName("lossy coding")
    class Lossy {
        @ParameterizedTest
        @EnumSource(AvifBitDepthExtension.class)
        @DisplayName("decode libavif's 16-bit weld PNG closer than the 12 most significant bits alone")
        void refinesBase(AvifBitDepthExtension recipe) throws IOException, MediaException.Unsupported, MediaException,
                InterruptedException {
            var source = weld(256, 192);
            var options = AvifEncoderOptions.builder().quality(80).speed(9).bitDepth(16).bitDepthExtension(recipe)
                    .chromaFormat(ChromaFormat.YUV444).build();
            var data = AvifEncoder.encode(source, options);
            var decoded = ImageOps.toRgba16(AvifDecoder.decode(MediaSource.of(data), WIDE).picture());
            var twelve = ImageOps.toRgba16(AvifDecoder.decode(MediaSource.of(AvifEncoder.encode(source,
                    options.toBuilder().bitDepth(12).build())), WIDE).picture());
            var transformed = psnr(source, decoded);
            var baseline = psnr(source, twelve);
            assertTrue(transformed > baseline && transformed > 45, recipe + ": " + transformed + " dB, "
                    + baseline + " dB at 12 bits");
        }

        /**
         * Returns the top left corner of libavif's 16-bit weld PNG, decoded by ffmpeg.
         */
        private static Rgba16Picture weld(int width, int height) throws IOException {
            Oracle.assume(Oracle.Tool.FFMPEG);
            var raw = Files.createTempFile("weld", ".rgb48");
            try {
                Oracle.run(Oracle.Tool.FFMPEG, TIMEOUT, List.of("-v", "error", "-y", "-i",
                        Conformance.vector("avif-libavif-weld_16bit.png").toString(), "-vf",
                        "crop=" + width + ":" + height + ":0:0", "-f", "rawvideo", "-pix_fmt", "rgb48le",
                        raw.toString()));
                var bytes = Files.readAllBytes(raw);
                var picture = Rgba16Picture.allocate(width, height, false);
                for (var i = 0; i < width * height; i++) {
                    for (var c = 0; c < 3; c++) {
                        var offset = 6 * i + 2 * c;
                        picture.pixels()[4 * i + c] = (short) ((bytes[offset] & 0xFF) | (bytes[offset + 1] & 0xFF) << 8);
                    }
                    picture.pixels()[4 * i + 3] = (short) 0xFFFF;
                }
                return picture;
            } finally {
                Files.deleteIfExists(raw);
            }
        }

        private static double psnr(Rgba16Picture a, Rgba16Picture b) {
            double error = 0;
            for (var y = 0; y < a.height(); y++) {
                for (var x = 0; x < a.width() * 4; x++) {
                    if (x % 4 == 3) {
                        continue;
                    }
                    var d = (a.pixels()[y * a.stride() + x] & 0xFFFF) - (b.pixels()[y * b.stride() + x] & 0xFFFF);
                    error += (double) d * d;
                }
            }
            return 10 * Math.log10(65535.0 * 65535.0 / (error / (3.0 * a.width() * a.height())));
        }
    }

    @Test
    @DisplayName("reject bit depths other than 8, 10, 12 and 16, and a gain map with a 16-bit picture")
    void rejects() throws MediaException.Unsupported, MediaException.CapacityExceeded {
        assertThrows(IllegalArgumentException.class, () -> AvifEncoderOptions.builder().bitDepth(14).build());
        var source = deep(32, 32, SequenceHeader.LAYOUT_I444, 2);
        var gainMap = new GainMap(GainMapMetadata.of(0, 1, GainMapChannel.of(0, 1)), ImageOps.toRgba(source));
        assertThrows(MediaException.Unsupported.class, () -> AvifEncoder.encode(source, gainMap,
                AvifEncoderOptions.builder().bitDepth(16).build(), AvifEncoderOptions.defaults()));
    }
}
