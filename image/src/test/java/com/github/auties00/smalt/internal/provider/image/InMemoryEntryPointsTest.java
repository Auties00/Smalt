package com.github.auties00.smalt.internal.provider.image;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AuxiliaryImage;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.gainmap.GainMap;
import com.github.auties00.smalt.image.gainmap.GainMapChannel;
import com.github.auties00.smalt.image.gainmap.GainMapMetadata;
import com.github.auties00.smalt.image.gif.GifDecoder;
import com.github.auties00.smalt.image.gif.GifEncoder;
import com.github.auties00.smalt.image.gif.GifPlainText;
import com.github.auties00.smalt.image.ico.IcoDecoder;
import com.github.auties00.smalt.image.ico.IcoEncoder;
import com.github.auties00.smalt.image.ico.IcoEncoderOptions;
import com.github.auties00.smalt.image.ico.IcoEntry;
import com.github.auties00.smalt.image.jpeg.JpegDecoder;
import com.github.auties00.smalt.image.jpeg.JpegEncoder;
import com.github.auties00.smalt.image.jpeg.JpegTransformOptions;
import com.github.auties00.smalt.image.jpeg.JpegTransforms;
import com.github.auties00.smalt.image.jxl.JxlBox;
import com.github.auties00.smalt.image.jxl.JxlDecoder;
import com.github.auties00.smalt.image.jxl.JxlEncoder;
import com.github.auties00.smalt.image.jxl.JxlEncoderOptions;
import com.github.auties00.smalt.image.jxl.JxlFloatImage;
import com.github.auties00.smalt.image.jxl.JxlGainMap;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.Region;
import com.github.auties00.smalt.image.png.PngAncillaryChunks;
import com.github.auties00.smalt.image.png.PngDecoder;
import com.github.auties00.smalt.image.png.PngEncoder;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.MemoryMediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.image.RasterTesting;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the {@link MemoryMediaSource} overloads of the decoder entry points beyond probe and decode (gain maps, the
 * JPEG XT image, auxiliary images, JPEG XL previews, boxes, float planes and JPEG reconstruction, PNG ancillary
 * chunks, GIF plain texts, icon entries), of {@link JpegTransforms} and of {@link JxlEncoder#recompressJpeg}. Each
 * call goes through a helper whose {@code throws} clause names only {@link MediaException} and
 * {@link InterruptedException}, which proves at compile time that the in-memory path does not declare
 * {@link java.io.IOException}; each
 * result is compared with the one of the {@link MediaSource} path (a source of static type {@link MediaSource}, so
 * that the source overload is called), and an input cut short is {@link MediaException.Malformed}.
 */
class InMemoryEntryPointsTest {
    /**
     * {@return a source over the bytes whose static type is {@link MediaSource}, which selects the source overloads}
     */
    private static MediaSource source(byte[] data) {
        return MediaSource.of(data);
    }

    private static MemoryMediaSource memory(byte[] data) {
        return MediaSource.of(data);
    }

    private static RgbaPicture photo(int width, int height, int seed) {
        var picture = RgbaPicture.allocate(width, height, false);
        var pixels = picture.pixels();
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                var at = y * picture.stride() + x * 4;
                pixels[at] = (byte) (255 * x / (width - 1));
                pixels[at + 1] = (byte) (255 * y / (height - 1));
                pixels[at + 2] = (byte) ((x * 7 + y * 13 + seed) & 0xFF);
                pixels[at + 3] = (byte) 0xFF;
            }
        }
        return picture;
    }

    private static GainMap sampleGainMap(int width, int height) {
        var metadata = GainMapMetadata.of(0, 2.0, new GainMapChannel(0, 2.0, 1, 1.0 / 64, 1.0 / 64));
        return new GainMap(metadata, photo(width, height, 9));
    }

    private static byte[] rgba(Picture picture) throws MediaException {
        return RasterTesting.tight(ImageOps.toRgba(picture));
    }

    private static void assertSameImage(DecodedImage expected, DecodedImage actual) throws MediaException {
        assertEquals(expected.format(), actual.format());
        assertEquals(expected.orientation(), actual.orientation());
        assertEquals(expected.sourceWidth(), actual.sourceWidth());
        assertEquals(expected.sourceHeight(), actual.sourceHeight());
        assertEquals(expected.picture().getClass(), actual.picture().getClass());
        assertArrayEquals(rgba(expected.picture()), rgba(actual.picture()));
    }

    private static void assertSameGainMap(GainMap expected, GainMap actual) throws MediaException {
        assertEquals(expected.metadata(), actual.metadata());
        assertEquals(expected.alternateProfile(), actual.alternateProfile());
        assertEquals(expected.alternateLightLevel(), actual.alternateLightLevel());
        assertEquals(expected.image().width(), actual.image().width());
        assertArrayEquals(rgba(expected.image()), rgba(actual.image()));
    }

    private static byte[] cut(byte[] data, int length) {
        return Arrays.copyOf(data, length);
    }

    /**
     * A call of either path.
     */
    private interface Call {
        Object get() throws Exception;
    }

    /**
     * Asserts that two calls return equal results or fail with the same exception class.
     */
    private static void assertSameOutcome(Call expected, Call actual) {
        Object expectedResult;
        try {
            expectedResult = expected.get();
        } catch (Exception exception) {
            var type = exception.getClass();
            assertThrows(type, actual::get);
            return;
        }
        try {
            assertEquals(expectedResult, actual.get());
        } catch (Exception exception) {
            throw new AssertionError("the memory path failed where the source path did not", exception);
        }
    }

    @Nested
    @DisplayName("JPEG decoder")
    class Jpeg {
        private static byte[] ultraHdr() throws MediaException, InterruptedException {
            return JpegEncoder.encode(photo(64, 48, 1), sampleGainMap(32, 24));
        }

        private static Optional<GainMap> gainMapInMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
            return JpegDecoder.decodeGainMap(source);
        }

        private static Optional<GainMap> gainMapInMemory(MemoryMediaSource source, ImageDecoderOptions options)
                throws MediaException, InterruptedException {
            return JpegDecoder.decodeGainMap(source, options);
        }

        private static Optional<DecodedImage> hdrInMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
            return JpegDecoder.decodeHdr(source);
        }

        private static Optional<DecodedImage> hdrInMemory(MemoryMediaSource source, ImageDecoderOptions options)
                throws MediaException, InterruptedException {
            return JpegDecoder.decodeHdr(source, options);
        }

        private static List<AuxiliaryImage> auxiliariesInMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
            return JpegDecoder.auxiliaryImages(source);
        }

        private static List<AuxiliaryImage> auxiliariesInMemory(MemoryMediaSource source, MediaLimits limits)
                throws MediaException, InterruptedException {
            return JpegDecoder.auxiliaryImages(source, limits);
        }

        private static DecodedImage auxiliaryInMemory(MemoryMediaSource source, int index) throws MediaException, InterruptedException {
            return JpegDecoder.decodeAuxiliaryImage(source, index);
        }

        private static DecodedImage auxiliaryInMemory(MemoryMediaSource source, int index,
                                                      ImageDecoderOptions options) throws MediaException, InterruptedException {
            return JpegDecoder.decodeAuxiliaryImage(source, index, options);
        }

        @Test
        @DisplayName("decodeGainMap(memory) equals decodeGainMap(source)")
        void gainMap() throws Exception {
            var file = ultraHdr();
            var expected = JpegDecoder.decodeGainMap(source(file)).orElseThrow();
            assertSameGainMap(expected, gainMapInMemory(memory(file)).orElseThrow());
            var options = ImageDecoderOptions.builder().highBitDepth(true).build();
            assertSameGainMap(JpegDecoder.decodeGainMap(source(file), options).orElseThrow(),
                    gainMapInMemory(memory(file), options).orElseThrow());
            assertTrue(gainMapInMemory(memory(JpegEncoder.encode(photo(16, 16, 2)))).isEmpty());
        }

        @Test
        @DisplayName("auxiliaryImages(memory) and decodeAuxiliaryImage(memory) equal the source forms")
        void auxiliaryImages() throws Exception {
            var file = ultraHdr();
            var listed = auxiliariesInMemory(memory(file));
            assertEquals(1, listed.size());
            assertEquals(JpegDecoder.auxiliaryImages(source(file)), listed);
            assertEquals(JpegDecoder.auxiliaryImages(source(file), MediaLimits.DEFAULT),
                    auxiliariesInMemory(memory(file), MediaLimits.DEFAULT));
            assertSameImage(JpegDecoder.decodeAuxiliaryImage(source(file), 0), auxiliaryInMemory(memory(file), 0));
            var options = ImageDecoderOptions.builder().highBitDepth(true).build();
            assertSameImage(JpegDecoder.decodeAuxiliaryImage(source(file), 0, options),
                    auxiliaryInMemory(memory(file), 0, options));
            assertThrows(IndexOutOfBoundsException.class, () -> auxiliaryInMemory(memory(file), 1));
        }

        @Test
        @DisplayName("decodeHdr(memory) equals decodeHdr(source)")
        void hdr() throws Exception {
            var file = Files.readAllBytes(Conformance.vector("jpegxt-hdr-default.jpg"));
            assertSameImage(JpegDecoder.decodeHdr(source(file)).orElseThrow(),
                    hdrInMemory(memory(file)).orElseThrow());
            var options = ImageDecoderOptions.builder().highBitDepth(true).build();
            assertSameImage(JpegDecoder.decodeHdr(source(file), options).orElseThrow(),
                    hdrInMemory(memory(file), options).orElseThrow());
            assertTrue(hdrInMemory(memory(JpegEncoder.encode(photo(16, 16, 2)))).isEmpty());
        }

        @Test
        @DisplayName("a file cut short fails or degrades as it does over a source (these readers skip damaged secondary images)")
        void truncated() throws Exception {
            var whole = ultraHdr();
            for (var length : new int[]{3, 40, whole.length - 10}) {
                var file = cut(whole, length);
                assertSameOutcome(() -> JpegDecoder.decodeGainMap(source(file)).isPresent(),
                        () -> gainMapInMemory(memory(file)).isPresent());
                assertSameOutcome(() -> JpegDecoder.decodeHdr(source(file)).isPresent(),
                        () -> hdrInMemory(memory(file)).isPresent());
                assertSameOutcome(() -> JpegDecoder.auxiliaryImages(source(file)),
                        () -> auxiliariesInMemory(memory(file)));
                assertSameOutcome(() -> JpegDecoder.decodeAuxiliaryImage(source(file), 0).picture().width(),
                        () -> auxiliaryInMemory(memory(file), 0).picture().width());
            }
        }
    }

    @Nested
    @DisplayName("JPEG lossless transforms")
    class Transforms {
        /**
         * One transformation through both overloads.
         */
        interface Transform {
            byte[] inMemory(MemoryMediaSource source) throws MediaException, InterruptedException;

            byte[] overSource(MediaSource source) throws Exception;
        }

        private static byte[] jpeg(int width, int height, int seed) throws MediaException, InterruptedException {
            return JpegEncoder.encode(photo(width, height, seed));
        }

        private static List<Transform> transforms(byte[] dropped) {
            var options = JpegTransformOptions.builder().progressive(true).build();
            var crop = new Region(16, 16, 32, 16);
            return List.of(
                    new Transform() {
                        public byte[] inMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
                            return JpegTransforms.transform(source, options);
                        }

                        public byte[] overSource(MediaSource source) throws Exception {
                            return JpegTransforms.transform(source, options);
                        }
                    },
                    new Transform() {
                        public byte[] inMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
                            return JpegTransforms.rotate(source, 90);
                        }

                        public byte[] overSource(MediaSource source) throws Exception {
                            return JpegTransforms.rotate(source, 90);
                        }
                    },
                    new Transform() {
                        public byte[] inMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
                            return JpegTransforms.flipHorizontal(source);
                        }

                        public byte[] overSource(MediaSource source) throws Exception {
                            return JpegTransforms.flipHorizontal(source);
                        }
                    },
                    new Transform() {
                        public byte[] inMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
                            return JpegTransforms.flipVertical(source);
                        }

                        public byte[] overSource(MediaSource source) throws Exception {
                            return JpegTransforms.flipVertical(source);
                        }
                    },
                    new Transform() {
                        public byte[] inMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
                            return JpegTransforms.crop(source, crop);
                        }

                        public byte[] overSource(MediaSource source) throws Exception {
                            return JpegTransforms.crop(source, crop);
                        }
                    },
                    new Transform() {
                        public byte[] inMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
                            return JpegTransforms.wipe(source, crop);
                        }

                        public byte[] overSource(MediaSource source) throws Exception {
                            return JpegTransforms.wipe(source, crop);
                        }
                    },
                    new Transform() {
                        public byte[] inMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
                            return JpegTransforms.drop(source, memory(dropped), 16, 16);
                        }

                        public byte[] overSource(MediaSource source) throws Exception {
                            return JpegTransforms.drop(source, source(dropped), 16, 16);
                        }
                    },
                    new Transform() {
                        public byte[] inMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
                            return JpegTransforms.grayscale(source);
                        }

                        public byte[] overSource(MediaSource source) throws Exception {
                            return JpegTransforms.grayscale(source);
                        }
                    },
                    new Transform() {
                        public byte[] inMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
                            return JpegTransforms.progressive(source);
                        }

                        public byte[] overSource(MediaSource source) throws Exception {
                            return JpegTransforms.progressive(source);
                        }
                    },
                    new Transform() {
                        public byte[] inMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
                            return JpegTransforms.sequential(source);
                        }

                        public byte[] overSource(MediaSource source) throws Exception {
                            return JpegTransforms.sequential(source);
                        }
                    },
                    new Transform() {
                        public byte[] inMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
                            return JpegTransforms.autoOrient(source);
                        }

                        public byte[] overSource(MediaSource source) throws Exception {
                            return JpegTransforms.autoOrient(source);
                        }
                    },
                    new Transform() {
                        public byte[] inMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
                            return JpegTransforms.autoOrient(source, options);
                        }

                        public byte[] overSource(MediaSource source) throws Exception {
                            return JpegTransforms.autoOrient(source, options);
                        }
                    });
        }

        @Test
        @DisplayName("every memory overload gives the bytes of the source overload and leaves its input alone")
        void sameBytes() throws Exception {
            var file = jpeg(64, 48, 3);
            var copy = file.clone();
            var dropped = jpeg(16, 16, 4);
            for (var transform : transforms(dropped)) {
                var expected = transform.overSource(source(file));
                assertArrayEquals(expected, transform.inMemory(memory(file)));
            }
            assertArrayEquals(copy, file, "the input is not modified");
            var rotated = JpegTransforms.rotate(memory(file), -90);
            assertEquals(Orientation.NORMAL, JpegDecoder.decode(memory(rotated)).orientation());
            assertEquals(48, JpegDecoder.probe(memory(rotated)).width());
        }

        @Test
        @DisplayName("a file cut short is Malformed")
        void truncated() throws Exception {
            var file = cut(jpeg(64, 48, 3), 30);
            var dropped = jpeg(16, 16, 4);
            for (var transform : transforms(dropped)) {
                assertThrows(MediaException.Malformed.class, () -> transform.inMemory(memory(file)));
            }
            var whole = jpeg(64, 48, 3);
            assertThrows(MediaException.Malformed.class,
                    () -> JpegTransforms.drop(memory(whole), memory(cut(dropped, 30)), 16, 16));
        }

        @Test
        @DisplayName("the argument checks of the source overloads apply")
        void arguments() throws Exception {
            var file = jpeg(64, 48, 3);
            assertThrows(IllegalArgumentException.class, () -> JpegTransforms.rotate(memory(file), 45));
            assertThrows(NullPointerException.class, () -> JpegTransforms.crop(memory(file), null));
        }
    }

    @Nested
    @DisplayName("JPEG XL")
    class Jxl {
        private static Optional<DecodedImage> previewInMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
            return JxlDecoder.decodePreview(source);
        }

        private static Optional<DecodedImage> previewInMemory(MemoryMediaSource source, ImageDecoderOptions options)
                throws MediaException, InterruptedException {
            return JxlDecoder.decodePreview(source, options);
        }

        private static Optional<JxlGainMap> gainMapInMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
            return JxlDecoder.decodeGainMap(source);
        }

        private static Optional<JxlGainMap> gainMapInMemory(MemoryMediaSource source, ImageDecoderOptions options)
                throws MediaException, InterruptedException {
            return JxlDecoder.decodeGainMap(source, options);
        }

        private static List<JxlBox> boxesInMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
            return JxlDecoder.readBoxes(source);
        }

        private static List<JxlBox> boxesInMemory(MemoryMediaSource source, ImageDecoderOptions options)
                throws MediaException, InterruptedException {
            return JxlDecoder.readBoxes(source, options);
        }

        private static JxlFloatImage floatInMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
            return JxlDecoder.decodeFloat(source);
        }

        private static JxlFloatImage floatInMemory(MemoryMediaSource source, ImageDecoderOptions options)
                throws MediaException, InterruptedException {
            return JxlDecoder.decodeFloat(source, options);
        }

        private static Optional<byte[]> reconstructInMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
            return JxlDecoder.reconstructJpeg(source);
        }

        private static Optional<byte[]> reconstructInMemory(MemoryMediaSource source, ImageDecoderOptions options)
                throws MediaException, InterruptedException {
            return JxlDecoder.reconstructJpeg(source, options);
        }

        private static byte[] recompressInMemory(MemoryMediaSource jpeg) throws MediaException, InterruptedException {
            return JxlEncoder.recompressJpeg(jpeg);
        }

        private static byte[] recompressInMemory(MemoryMediaSource jpeg, JxlEncoderOptions options)
                throws MediaException, InterruptedException {
            return JxlEncoder.recompressJpeg(jpeg, options);
        }

        private static byte[] recompressInMemory(MemoryMediaSource jpeg, JxlEncoderOptions options,
                                                 MediaLimits limits) throws MediaException, InterruptedException {
            return JxlEncoder.recompressJpeg(jpeg, options, limits);
        }

        private static void assertSameFloats(JxlFloatImage expected, JxlFloatImage actual) {
            assertEquals(expected.width(), actual.width());
            assertEquals(expected.height(), actual.height());
            assertEquals(expected.colorChannels(), actual.colorChannels());
            assertEquals(expected.extraChannelTypes(), actual.extraChannelTypes());
            for (var i = 0; i < expected.colorChannels() + expected.extraChannelTypes().size(); i++) {
                assertArrayEquals(expected.plane(i), actual.plane(i));
            }
        }

        @Test
        @DisplayName("decodePreview(memory) equals decodePreview(source)")
        void preview() throws Exception {
            var file = JxlEncoder.encode(photo(96, 64, 5), JxlEncoderOptions.defaults().toBuilder()
                    .preview(photo(24, 16, 6)).build());
            assertSameImage(JxlDecoder.decodePreview(source(file)).orElseThrow(),
                    previewInMemory(memory(file)).orElseThrow());
            var options = ImageDecoderOptions.builder().highBitDepth(true).build();
            assertSameImage(JxlDecoder.decodePreview(source(file), options).orElseThrow(),
                    previewInMemory(memory(file), options).orElseThrow());
            assertTrue(previewInMemory(memory(JxlEncoder.encode(photo(16, 16, 2)))).isEmpty());
        }

        @Test
        @DisplayName("decodeGainMap(memory) and readBoxes(memory) equal the source forms")
        void gainMapAndBoxes() throws Exception {
            var file = JxlEncoder.encode(photo(64, 48, 7), sampleGainMap(16, 12), JxlEncoderOptions.defaults(),
                    JxlEncoderOptions.lossless());
            var expected = JxlDecoder.decodeGainMap(source(file)).orElseThrow();
            var actual = gainMapInMemory(memory(file)).orElseThrow();
            assertEquals(expected.version(), actual.version());
            assertArrayEquals(expected.metadata(), actual.metadata());
            assertArrayEquals(expected.codestream(), actual.codestream());
            assertSameImage(expected.image(), actual.image());
            var options = ImageDecoderOptions.builder().highBitDepth(true).build();
            assertSameImage(JxlDecoder.decodeGainMap(source(file), options).orElseThrow().image(),
                    gainMapInMemory(memory(file), options).orElseThrow().image());
            var boxes = boxesInMemory(memory(file));
            assertTrue(boxes.stream().anyMatch(box -> box.type().equals("jhgm")));
            assertEquals(JxlDecoder.readBoxes(source(file)), boxes);
            assertEquals(JxlDecoder.readBoxes(source(file), ImageDecoderOptions.defaults()),
                    boxesInMemory(memory(file), ImageDecoderOptions.defaults()));
        }

        @Test
        @DisplayName("decodeFloat(memory) equals decodeFloat(source)")
        void floats() throws Exception {
            var file = JxlEncoder.encode(photo(40, 30, 8), JxlEncoderOptions.lossless());
            assertSameFloats(JxlDecoder.decodeFloat(source(file)), floatInMemory(memory(file)));
            assertSameFloats(JxlDecoder.decodeFloat(source(file), ImageDecoderOptions.defaults()),
                    floatInMemory(memory(file), ImageDecoderOptions.defaults()));
        }

        @Test
        @DisplayName("recompressJpeg(memory) and reconstructJpeg(memory) round trip as the source forms do")
        void jpegRoundTrip() throws Exception {
            var jpeg = JpegEncoder.encode(photo(48, 32, 10));
            var jxl = recompressInMemory(memory(jpeg));
            assertArrayEquals(JxlEncoder.recompressJpeg(source(jpeg)), jxl);
            assertArrayEquals(JxlEncoder.recompressJpeg(source(jpeg), JxlEncoderOptions.defaults()),
                    recompressInMemory(memory(jpeg), JxlEncoderOptions.defaults()));
            assertArrayEquals(JxlEncoder.recompressJpeg(source(jpeg), JxlEncoderOptions.defaults(),
                    MediaLimits.DEFAULT), recompressInMemory(memory(jpeg), JxlEncoderOptions.defaults(),
                    MediaLimits.DEFAULT));
            assertArrayEquals(jpeg, reconstructInMemory(memory(jxl)).orElseThrow());
            assertArrayEquals(JxlDecoder.reconstructJpeg(source(jxl), ImageDecoderOptions.defaults()).orElseThrow(),
                    reconstructInMemory(memory(jxl), ImageDecoderOptions.defaults()).orElseThrow());
            assertTrue(reconstructInMemory(memory(JxlEncoder.encode(photo(16, 16, 2)))).isEmpty());
        }

        @Test
        @DisplayName("a file cut short is Malformed")
        void truncated() throws Exception {
            var file = cut(JxlEncoder.encode(photo(64, 48, 7), sampleGainMap(16, 12), JxlEncoderOptions.defaults(),
                    JxlEncoderOptions.lossless()), 20);
            assertThrows(MediaException.Malformed.class, () -> previewInMemory(memory(file)));
            assertThrows(MediaException.Malformed.class, () -> gainMapInMemory(memory(file)));
            assertThrows(MediaException.Malformed.class, () -> boxesInMemory(memory(file)));
            assertThrows(MediaException.Malformed.class, () -> floatInMemory(memory(file)));
            assertThrows(MediaException.Malformed.class, () -> reconstructInMemory(memory(file)));
            var jpeg = cut(JpegEncoder.encode(photo(48, 32, 10)), 30);
            assertThrows(MediaException.Malformed.class, () -> recompressInMemory(memory(jpeg)));
        }
    }

    @Nested
    @DisplayName("PNG, GIF and ICO")
    class Others {
        private static PngAncillaryChunks ancillaryInMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
            return PngDecoder.readAncillaryChunks(source);
        }

        private static PngAncillaryChunks ancillaryInMemory(MemoryMediaSource source, ImageDecoderOptions options)
                throws MediaException, InterruptedException {
            return PngDecoder.readAncillaryChunks(source, options);
        }

        private static List<GifPlainText> plainTextsInMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
            return GifDecoder.readPlainTexts(source);
        }

        private static List<GifPlainText> plainTextsInMemory(MemoryMediaSource source, ImageDecoderOptions options)
                throws MediaException, InterruptedException {
            return GifDecoder.readPlainTexts(source, options);
        }

        private static List<IcoEntry> entriesInMemory(MemoryMediaSource source) throws MediaException, InterruptedException {
            return IcoDecoder.entries(source);
        }

        private static List<IcoEntry> entriesInMemory(MemoryMediaSource source, ImageDecoderOptions options)
                throws MediaException, InterruptedException {
            return IcoDecoder.entries(source, options);
        }

        private static DecodedImage entryInMemory(MemoryMediaSource source, int index, ImageDecoderOptions options)
                throws MediaException, InterruptedException {
            return IcoDecoder.decode(source, index, options);
        }

        /**
         * {@return a PNG datastream with a {@code bKGD} and a {@code tIME} chunk after its header}
         */
        private static byte[] pngWithChunks() throws MediaException, InterruptedException {
            var png = PngEncoder.encode(photo(20, 10, 11));
            var headerEnd = 8 + 8 + 13 + 4;
            var out = new ByteArrayOutputStream();
            out.write(png, 0, headerEnd);
            chunk(out, "bKGD", new byte[]{0, 1, 0, 2, 0, 3});
            chunk(out, "tIME", new byte[]{0x07, (byte) 0xE8, 3, 14, 15, 9, 26});
            out.write(png, headerEnd, png.length - headerEnd);
            return out.toByteArray();
        }

        private static void chunk(ByteArrayOutputStream out, String type, byte[] payload) {
            var typeBytes = type.getBytes(StandardCharsets.US_ASCII);
            out.write(payload.length >>> 24);
            out.write(payload.length >>> 16);
            out.write(payload.length >>> 8);
            out.write(payload.length);
            out.writeBytes(typeBytes);
            out.writeBytes(payload);
            var crc = new CRC32();
            crc.update(typeBytes);
            crc.update(payload);
            var value = (int) crc.getValue();
            out.write(value >>> 24);
            out.write(value >>> 16);
            out.write(value >>> 8);
            out.write(value);
        }

        /**
         * {@return a GIF datastream with a Plain Text Extension before its first image}
         */
        private static byte[] gifWithText() throws MediaException, InterruptedException {
            var gif = GifEncoder.encode(photo(20, 10, 12));
            var flags = gif[10] & 0xFF;
            var at = 13 + ((flags & 0x80) != 0 ? 3 << ((flags & 0x07) + 1) : 0);
            var text = "Smalt".getBytes(StandardCharsets.US_ASCII);
            var out = new ByteArrayOutputStream();
            out.write(gif, 0, at);
            out.writeBytes(new byte[]{0x21, 0x01, 12, 1, 0, 2, 0, 10, 0, 8, 0, 2, 8, 1, 0});
            out.write(text.length);
            out.writeBytes(text);
            out.write(0);
            out.write(gif, at, gif.length - at);
            return out.toByteArray();
        }

        @Test
        @DisplayName("readAncillaryChunks(memory) equals readAncillaryChunks(source)")
        void ancillaryChunks() throws Exception {
            var file = pngWithChunks();
            var chunks = ancillaryInMemory(memory(file));
            assertTrue(chunks.background().isPresent());
            assertTrue(chunks.modificationTime().isPresent());
            assertEquals(PngDecoder.readAncillaryChunks(source(file)).toString(), chunks.toString());
            assertEquals(PngDecoder.readAncillaryChunks(source(file), ImageDecoderOptions.defaults()).toString(),
                    ancillaryInMemory(memory(file), ImageDecoderOptions.defaults()).toString());
            assertThrows(MediaException.Malformed.class, () -> ancillaryInMemory(memory(cut(file, 20))));
        }

        @Test
        @DisplayName("readPlainTexts(memory) equals readPlainTexts(source)")
        void plainTexts() throws Exception {
            var file = gifWithText();
            var texts = plainTextsInMemory(memory(file));
            assertEquals(1, texts.size());
            assertEquals("Smalt", texts.getFirst().text());
            assertEquals(GifDecoder.readPlainTexts(source(file)), texts);
            assertEquals(GifDecoder.readPlainTexts(source(file), ImageDecoderOptions.defaults()),
                    plainTextsInMemory(memory(file), ImageDecoderOptions.defaults()));
            assertThrows(MediaException.Malformed.class, () -> plainTextsInMemory(memory(cut(file, 4))));
        }

        @Test
        @DisplayName("entries(memory) and decode(memory, index, options) equal the source forms")
        void iconEntries() throws Exception {
            var file = IcoEncoder.encode(List.of(photo(16, 16, 13), photo(32, 32, 14)), IcoEncoderOptions.defaults());
            var entries = entriesInMemory(memory(file));
            assertEquals(2, entries.size());
            assertEquals(IcoDecoder.entries(source(file)), entries);
            assertEquals(IcoDecoder.entries(source(file), ImageDecoderOptions.defaults()),
                    entriesInMemory(memory(file), ImageDecoderOptions.defaults()));
            for (var index = 0; index < entries.size(); index++) {
                assertSameImage(IcoDecoder.decode(source(file), index, ImageDecoderOptions.defaults()),
                        entryInMemory(memory(file), index, ImageDecoderOptions.defaults()));
            }
            var region = ImageDecoderOptions.builder().region(new Region(2, 3, 8, 5)).build();
            var cropped = entryInMemory(memory(file), 0, region);
            assertEquals(8, cropped.picture().width());
            assertSameImage(IcoDecoder.decode(source(file), 0, region), cropped);
            assertThrows(IndexOutOfBoundsException.class,
                    () -> entryInMemory(memory(file), 2, ImageDecoderOptions.defaults()));
            assertThrows(MediaException.Malformed.class, () -> entriesInMemory(memory(cut(file, 10))));
            assertThrows(MediaException.Malformed.class,
                    () -> entryInMemory(memory(cut(file, 10)), 0, ImageDecoderOptions.defaults()));
        }
    }
}
