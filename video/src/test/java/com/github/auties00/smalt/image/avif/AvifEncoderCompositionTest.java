package com.github.auties00.smalt.image.avif;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AuxiliaryImage;
import com.github.auties00.smalt.image.AuxiliaryImageType;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.ResizeFilter;
import com.github.auties00.smalt.internal.heif.HeifFile;
import com.github.auties00.smalt.internal.heif.HeifProperty;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.video.av1.internal.SequenceHeader;
import com.github.auties00.smalt.video.av1.internal.encoder.StillTesting;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the AVIF files that hold more than one image: image collections, thumbnails, auxiliary images and layered
 * (progressive) color images. Each file is read back by the module's decoder and by libheif ({@code heif-info},
 * {@code heif-dec}) or libavif ({@code avifdec}), whose decoded planes match the module's sample for sample, since
 * both decode the same AV1 images.
 */
class AvifEncoderCompositionTest {
    private static final Duration TIMEOUT = Duration.ofMinutes(2);

    /**
     * Returns planes as a planar picture: 8-bit samples in a {@link YuvPicture}, deeper ones in a
     * {@link Yuv16Picture}.
     */
    static Picture picture(StillTesting.Planes planes, ColorInfo color) {
        var format = StillTesting.format(planes.layout());
        if (planes.bitDepth() == 8) {
            var out = YuvPicture.allocate(planes.width(), planes.height(), format, false, color);
            var targets = new byte[][]{out.y(), out.u(), out.v()};
            for (var p = 0; p < planes.planeCount(); p++) {
                for (var i = 0; i < planes.data()[p].length; i++) {
                    targets[p][i] = (byte) planes.data()[p][i];
                }
            }
            return out;
        }
        var out = Yuv16Picture.allocate(planes.width(), planes.height(), format, planes.bitDepth(), false, color);
        var targets = new short[][]{out.y(), out.u(), out.v()};
        for (var p = 0; p < planes.planeCount(); p++) {
            System.arraycopy(planes.data()[p], 0, targets[p], 0, planes.data()[p].length);
        }
        return out;
    }

    private static YuvPicture foreman(int frame) throws IOException {
        return (YuvPicture) picture(StillTesting.foreman(frame), ColorInfo.JPEG);
    }

    private static YuvPicture synthetic(int width, int height, long seed) {
        return (YuvPicture) picture(StillTesting.synthetic(width, height, SequenceHeader.LAYOUT_I420, 8, seed),
                ColorInfo.JPEG);
    }

    /**
     * Returns the luma, U and V planes of an 8-bit 4:2:0 picture, packed. The pictures of these tests are full
     * range, which libheif and libavif write to YUV4MPEG2 files unchanged (they expand limited range).
     */
    private static byte[] planes(YuvPicture picture) {
        var raw = new ByteArrayOutputStream();
        var cw = (picture.width() + 1) / 2;
        var ch = (picture.height() + 1) / 2;
        for (var y = 0; y < picture.height(); y++) {
            raw.write(picture.y(), y * picture.yStride(), picture.width());
        }
        for (var plane : new byte[][]{picture.u(), picture.v()}) {
            for (var y = 0; y < ch; y++) {
                raw.write(plane, y * picture.uvStride(), cw);
            }
        }
        return raw.toByteArray();
    }

    /**
     * Returns the planes of the single frame of a YUV4MPEG2 file.
     */
    private static byte[] y4mFrame(byte[] y4m) {
        var header = indexOf(y4m, (byte) '\n', 0);
        var frame = indexOf(y4m, (byte) '\n', header + 1);
        return Arrays.copyOfRange(y4m, frame + 1, y4m.length);
    }

    private static int indexOf(byte[] data, byte value, int from) {
        for (var i = from; i < data.length; i++) {
            if (data[i] == value) {
                return i;
            }
        }
        throw new AssertionError("no line end in the YUV4MPEG2 file");
    }

    private static double psnr(byte[] a, byte[] b) {
        assertEquals(a.length, b.length);
        long sse = 0;
        for (var i = 0; i < a.length; i++) {
            var d = (a[i] & 0xFF) - (b[i] & 0xFF);
            sse += (long) d * d;
        }
        return sse == 0 ? 99 : 10 * Math.log10(255.0 * 255 * a.length / sse);
    }

    private static Path write(Path directory, String name, byte[] data) throws IOException {
        Files.createDirectories(directory);
        return Files.write(directory.resolve(name), data);
    }

    private static void delete(Path directory) throws IOException {
        if (Files.exists(directory)) {
            try (var files = Files.walk(directory)) {
                for (var file : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(file);
                }
            }
        }
    }

    private static String heifInfo(Path file) throws IOException {
        Oracle.assume(Oracle.Tool.HEIF_INFO);
        return Oracle.runMerged(Oracle.Tool.HEIF_INFO, TIMEOUT, List.of(file.toString()));
    }

    private static List<String> matches(String text, String regex) {
        var out = new ArrayList<String>();
        var matcher = Pattern.compile(regex).matcher(text);
        while (matcher.find()) {
            out.add(matcher.group(1));
        }
        return out;
    }

    @Nested
    @DisplayName("image collections")
    class Collections {
        @Test
        @DisplayName("write one master image per picture, the first primary, that libheif decodes as the module does")
        void pagesMatchLibheif() throws Exception {
            var pictures = List.of(foreman(0), synthetic(200, 120, 7), foreman(5));
            var options = AvifEncoderOptions.builder().quality(70).speed(9).build();
            var data = AvifEncoder.encode(pictures, options);
            try (var pages = AvifDecoder.openPages(MediaSource.of(data))) {
                assertEquals(3, pages.pageCount());
                for (var i = 0; i < 3; i++) {
                    var page = assertInstanceOf(YuvPicture.class, pages.read(i).picture());
                    assertEquals(pictures.get(i).width(), page.width());
                    assertEquals(pictures.get(i).height(), page.height());
                    assertTrue(psnr(planes(pictures.get(i)), planes(page)) > 30, "page " + i);
                }
                assertArrayEquals(planes((YuvPicture) AvifDecoder.decode(MediaSource.of(data)).picture()),
                        planes((YuvPicture) pages.read(0).picture()));
            }
            Oracle.assume(Oracle.Tool.HEIF_DEC);
            var directory = Files.createTempDirectory("avif-collection");
            try {
                var file = write(directory, "collection.avif", data);
                var info = heifInfo(file);
                assertEquals(List.of("352x288", "200x120", "352x288"), matches(info, "image: (\\d+x\\d+)"));
                Oracle.run(Oracle.Tool.HEIF_DEC, TIMEOUT, List.of("--quiet", file.toString(),
                        directory.resolve("page.y4m").toString()));
                try (var pages = AvifDecoder.openPages(MediaSource.of(data))) {
                    for (var i = 0; i < 3; i++) {
                        var decoded = Files.readAllBytes(directory.resolve("page-" + (i + 1) + ".y4m"));
                        assertArrayEquals(planes((YuvPicture) pages.read(i).picture()), y4mFrame(decoded),
                                "page " + i);
                    }
                }
            } finally {
                delete(directory);
            }
        }

        @Test
        @DisplayName("write the pages of the registry's page writer, with the metadata of decoded pages")
        void pageWriter() throws IOException, MediaException.Unsupported, MediaException.CapacityExceeded,
                MediaException, InterruptedException {
            var sink = MediaSink.memory();
            try (var writer = Images.openPageWriter(ImageFormat.AVIF, ImageEncoderOptions.defaults(), sink)) {
                writer.write(foreman(0));
                writer.write(new DecodedImage(synthetic(64, 48, 3), ImageFormat.AVIF,
                        Orientation.ROTATE_90, 64, 48, Optional.empty(), Optional.empty(),
                        Optional.of("<x:xmpmeta/>".getBytes(StandardCharsets.US_ASCII)),
                        Optional.empty(), Optional.empty()));
                assertEquals(2, writer.pageCount());
                writer.finish();
                assertThrows(IllegalStateException.class, writer::finish);
            }
            var data = sink.toByteArray();
            try (var pages = AvifDecoder.openPages(MediaSource.of(data))) {
                assertEquals(2, pages.pageCount());
                var second = pages.read(1);
                assertEquals(Orientation.ROTATE_90, second.orientation());
                assertArrayEquals("<x:xmpmeta/>".getBytes(StandardCharsets.US_ASCII), second.xmp().orElseThrow());
                assertTrue(pages.read(0).xmp().isEmpty());
            }
        }

        @Test
        @DisplayName("reject an empty collection and a writer finished without pages")
        void rejectsEmpty() {
            assertThrows(IllegalArgumentException.class, () -> AvifEncoder.encode(List.of(),
                    AvifEncoderOptions.defaults()));
            try (var writer = AvifEncoder.openPageWriter(AvifEncoderOptions.defaults(), MediaSink.memory())) {
                assertThrows(IllegalStateException.class, writer::finish);
            }
        }
    }

    @Nested
    @DisplayName("thumbnails")
    class Thumbnails {
        @Test
        @DisplayName("write a thmb item per size smaller than the picture, which libheif lists and decodes")
        void thumbnailsMatchLibheif() throws Exception {
            var source = foreman(0);
            var options = AvifEncoderOptions.builder().quality(70).speed(9).thumbnails(176, 64, 400)
                    .orientation(Orientation.ROTATE_180).build();
            var data = AvifEncoder.encode(source, options);
            var auxiliary = AvifDecoder.auxiliaryImages(MediaSource.of(data));
            assertEquals(2, auxiliary.size());
            assertEquals(AuxiliaryImageType.THUMBNAIL, auxiliary.get(0).type());
            assertEquals(176, auxiliary.get(0).width());
            assertEquals(144, auxiliary.get(0).height());
            assertEquals(64, auxiliary.get(1).width());
            assertEquals(52, auxiliary.get(1).height());
            var thumbnail = AvifDecoder.decodeAuxiliaryImage(MediaSource.of(data), 0);
            assertEquals(Orientation.ROTATE_180, thumbnail.orientation());
            var expected = ImageOps.toRgba(ImageOps.resize(source, 176, 144,
                    ResizeFilter.AREA));
            var actual = ImageOps.toRgba(thumbnail.picture());
            assertTrue(psnr(expected.pixels(), actual.pixels()) > 28);
            // the reduced-size hint picks the smallest thumbnail at least as large as asked
            var reduced = AvifDecoder.decode(MediaSource.of(data), ImageDecoderOptions.builder()
                    .minSize(100, 100).build());
            assertEquals(176, reduced.picture().width());
            try (var pages = AvifDecoder.openPages(MediaSource.of(data))) {
                assertEquals(1, pages.pageCount());
            }
            var directory = Files.createTempDirectory("avif-thumbnails");
            try {
                var info = heifInfo(write(directory, "thumbnails.avif", data));
                assertEquals(List.of("176x144", "64x52"), matches(info, "thumbnail: (\\d+x\\d+)"));
            } finally {
                delete(directory);
            }
        }

        @Test
        @DisplayName("give a transparent picture's thumbnails their own alpha")
        void transparentThumbnails() throws IOException, MediaException.Unsupported, MediaException,
                InterruptedException {
            var rgba = ImageOps.toRgba(foreman(0));
            var pixels = rgba.pixels();
            var withAlpha = RgbaPicture.allocate(rgba.width(), rgba.height(), true);
            for (var i = 0; i < rgba.width() * rgba.height(); i++) {
                System.arraycopy(pixels, i * 4, withAlpha.pixels(), i * 4, 3);
                withAlpha.pixels()[i * 4 + 3] = (byte) (i % rgba.width() < rgba.width() / 2 ? 255 : 64);
            }
            var data = AvifEncoder.encode(withAlpha, AvifEncoderOptions.builder().speed(9).thumbnails(88).build());
            var auxiliary = AvifDecoder.auxiliaryImages(MediaSource.of(data));
            assertEquals(List.of(AuxiliaryImageType.ALPHA, AuxiliaryImageType.THUMBNAIL),
                    auxiliary.stream().map(AuxiliaryImage::type).toList());
            var thumbnail = ImageOps.toRgba(AvifDecoder.decodeAuxiliaryImage(MediaSource.of(data), 1).picture());
            assertEquals(88, thumbnail.width());
            assertEquals(255, thumbnail.pixels()[(10 * thumbnail.width() + 5) * 4 + 3] & 0xFF);
            assertEquals(64, thumbnail.pixels()[(10 * thumbnail.width() + 80) * 4 + 3] & 0xFF);
        }

        @Test
        @DisplayName("reject a thumbnail size that is not positive")
        void rejectsSize() {
            assertThrows(IllegalArgumentException.class, () -> AvifEncoderOptions.builder().thumbnails(0).build());
        }
    }

    @Nested
    @DisplayName("auxiliary images")
    class Auxiliary {
        @Test
        @DisplayName("write a depth map as an auxl item with its auxC type, which libheif finds and decodes")
        void depthMatchesLibheif() throws Exception {
            var source = foreman(0);
            var depth = StillTesting.synthetic(176, 144, SequenceHeader.LAYOUT_I400, 8, 11);
            var depthPicture = picture(depth, new ColorInfo(MatrixCoefficients.UNSPECIFIED,
                    ColorRange.FULL,
                    ColorPrimaries.UNSPECIFIED,
                    TransferCharacteristics.UNSPECIFIED));
            var data = AvifEncoder.encode(source, List.of(AvifAuxiliaryPicture.depth(depthPicture)),
                    AvifEncoderOptions.lossless().toBuilder().speed(9).build());
            var auxiliary = AvifDecoder.auxiliaryImages(MediaSource.of(data));
            assertEquals(1, auxiliary.size());
            assertEquals(AuxiliaryImageType.DEPTH, auxiliary.getFirst().type());
            assertEquals(AvifAuxiliaryPicture.DEPTH, auxiliary.getFirst().identifier());
            var decoded = assertInstanceOf(YuvPicture.class,
                    AvifDecoder.decodeAuxiliaryImage(MediaSource.of(data), 0).picture());
            assertEquals(ChromaFormat.MONOCHROME, decoded.chromaFormat());
            for (var i = 0; i < depth.data()[0].length; i++) {
                assertEquals(depth.data()[0][i], decoded.y()[(i / 176) * decoded.yStride() + i % 176] & 0xFF);
            }
            try (var pages = AvifDecoder.openPages(MediaSource.of(data))) {
                assertEquals(1, pages.pageCount());
            }
            Oracle.assume(Oracle.Tool.HEIF_DEC);
            var directory = Files.createTempDirectory("avif-depth");
            try {
                var path = write(directory, "picture.avif", data);
                var info = heifInfo(path);
                assertTrue(info.contains("depth channel: yes"), info);
                Oracle.run(Oracle.Tool.HEIF_DEC, TIMEOUT, List.of("--quiet", "--with-aux", "--no-colons",
                        path.toString(), directory.resolve("out.y4m").toString()));
                try (var files = Files.list(directory)) {
                    var depthFile = files.filter(f -> f.getFileName().toString().endsWith("-depth.y4m")).findFirst()
                            .orElseThrow(() -> new AssertionError("libheif wrote no depth image"));
                    // libheif writes the depth samples as the luma of a 4:2:0 YUV4MPEG2 frame
                    var oracle = y4mFrame(Files.readAllBytes(depthFile));
                    assertEquals(176 * 144 * 3 / 2, oracle.length);
                    for (var i = 0; i < depth.data()[0].length; i++) {
                        assertEquals(depth.data()[0][i], oracle[i] & 0xFF, "sample " + i);
                    }
                }
            } finally {
                delete(directory);
            }
        }

        @Test
        @DisplayName("store the auxiliary subtype after the type, with the orientation of the picture")
        void subtypeAndOrientation() throws IOException, MediaException.Unsupported, MediaException.Malformed,
                MediaException, InterruptedException {
            var subtype = new byte[]{1, 2, 3};
            var matte = synthetic(88, 72, 5);
            var data = AvifEncoder.encode(foreman(0), List.of(new AvifAuxiliaryPicture(
                    "urn:com:apple:photo:2018:aux:portraiteffectsmatte", matte, subtype)),
                    AvifEncoderOptions.builder().speed(9).orientation(Orientation.ROTATE_90).build());
            var file = HeifFile.parse(MediaSource.of(data), MediaLimits.DEFAULT);
            var matteItem = file.auxiliariesOf(file.primaryItem().id()).getFirst();
            assertArrayEquals(subtype, matteItem.property(HeifProperty.AuxiliaryType.class).subtype());
            var auxiliary = AvifDecoder.auxiliaryImages(MediaSource.of(data));
            assertEquals(AuxiliaryImageType.MATTE, auxiliary.getFirst().type());
            var decoded = AvifDecoder.decodeAuxiliaryImage(MediaSource.of(data), 0);
            assertEquals(Orientation.ROTATE_90, decoded.orientation());
            assertEquals(88, decoded.picture().width());
            assertTrue(psnr(planes(matte), planes((YuvPicture) decoded.picture())) > 30);
        }

        @Test
        @DisplayName("reject the alpha type, which the picture's own alpha takes")
        void rejectsAlphaType() {
            assertThrows(IllegalArgumentException.class, () -> new AvifAuxiliaryPicture(
                    "urn:mpeg:mpegB:cicp:systems:auxiliary:alpha", foreman(0)));
            assertThrows(IllegalArgumentException.class, () -> new AvifAuxiliaryPicture("", foreman(0)));
        }
    }

    @Nested
    @DisplayName("layered images")
    class Layered {
        @ParameterizedTest(name = "{0} layers")
        @ValueSource(ints = {2, 3})
        @DisplayName("code one spatial layer per frame with an a1lx property that libavif decodes layer by layer")
        void layersMatchLibavif(int layers) throws Exception {
            var source = foreman(0);
            var options = AvifEncoderOptions.builder().quality(60).layers(layers).build();
            var data = AvifEncoder.encode(source, options);
            var decoded = assertInstanceOf(YuvPicture.class, AvifDecoder.decode(MediaSource.of(data)).picture());
            assertEquals(352, decoded.width());
            assertTrue(psnr(planes(source), planes(decoded)) > 30);
            var file = HeifFile.parse(MediaSource.of(data), MediaLimits.DEFAULT);
            var indexing = file.primaryItem().property(HeifProperty.LayeredImageIndexing.class);
            assertEquals(3, indexing.layerSizes().length);
            assertEquals(layers - 1, Arrays.stream(indexing.layerSizes()).filter(size -> size > 0).count());
            Oracle.assume(Oracle.Tool.AVIFDEC);
            var directory = Files.createTempDirectory("avif-layered");
            try {
                var path = write(directory, "layered.avif", data);
                var info = Oracle.runMerged(Oracle.Tool.AVIFDEC, TIMEOUT, List.of("--info", "--progressive",
                        path.toString()));
                assertTrue(info.contains("Progressive    : Active"), info);
                assertTrue(info.contains("(" + layers + " expected frames)"), info);
                var previous = 0.0;
                for (var layer = 0; layer < layers; layer++) {
                    var out = directory.resolve("layer" + layer + ".y4m");
                    Oracle.run(Oracle.Tool.AVIFDEC, TIMEOUT, List.of("--progressive", "--index",
                            Integer.toString(layer), path.toString(), out.toString()));
                    // libavif scales every layer to the size of the item
                    var frame = y4mFrame(Files.readAllBytes(out));
                    if (layer == layers - 1) {
                        assertArrayEquals(planes(decoded), frame);
                    }
                    var quality = psnr(planes(source), frame);
                    assertTrue(quality > previous && quality > 20, "layer " + layer + ": " + quality + " dB");
                    previous = quality;
                }
            } finally {
                delete(directory);
            }
        }

        @Test
        @DisplayName("reject layers with lossless coding, 16 bits, a grid or the low-overhead format")
        void rejectsCombinations() {
            assertThrows(IllegalArgumentException.class, () -> AvifEncoderOptions.lossless().toBuilder().layers(2)
                    .build());
            assertThrows(IllegalArgumentException.class, () -> AvifEncoderOptions.builder().bitDepth(16).layers(2)
                    .build());
            assertThrows(IllegalArgumentException.class, () -> AvifEncoderOptions.builder().gridTileSize(128)
                    .layers(2).build());
            assertThrows(IllegalArgumentException.class, () -> AvifEncoderOptions.builder().lowOverhead(true)
                    .layers(3).build());
            assertThrows(IllegalArgumentException.class, () -> AvifEncoderOptions.builder().layers(4).build());
        }
    }
}
