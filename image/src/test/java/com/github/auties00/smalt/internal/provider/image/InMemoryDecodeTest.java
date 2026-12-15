package com.github.auties00.smalt.internal.provider.image;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.ImageInfo;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.bmp.BmpDecoder;
import com.github.auties00.smalt.image.gif.GifDecoder;
import com.github.auties00.smalt.image.ico.IcoDecoder;
import com.github.auties00.smalt.image.jpeg.JpegDecoder;
import com.github.auties00.smalt.image.jxl.JxlDecoder;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.Region;
import com.github.auties00.smalt.image.png.PngDecoder;
import com.github.auties00.smalt.image.tiff.TiffDecoder;
import com.github.auties00.smalt.image.webp.WebpDecoder;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.MemoryMediaSource;
import com.github.auties00.smalt.testkit.image.RasterTesting;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Optional;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Covers the in-memory entry points of the image formats of this artifact: the {@code byte[]} methods of
 * {@link Images} and the {@link MemoryMediaSource} overloads of the decoders. Each call goes through a helper whose
 * {@code throws} clause names only {@link MediaException} (or nothing), which proves at compile time that the
 * in-memory path declares neither {@link java.io.IOException} nor {@link InterruptedException}; each result is
 * compared with the one of the {@link MediaSource} path, and an input cut short is {@link MediaException.Malformed}.
 */
class InMemoryDecodeTest {
    /**
     * The formats of this artifact that decode and encode.
     */
    enum Format {
        JPEG(ImageFormat.JPEG), PNG(ImageFormat.PNG), GIF(ImageFormat.GIF), WEBP(ImageFormat.WEBP),
        BMP(ImageFormat.BMP), TIFF(ImageFormat.TIFF), ICO(ImageFormat.ICO), JXL(ImageFormat.JXL);

        final ImageFormat format;

        Format(ImageFormat format) {
            this.format = format;
        }
    }

    private static RgbaPicture picture() {
        var random = new Random(42);
        var picture = RgbaPicture.allocate(33, 21, true);
        var pixels = picture.pixels();
        for (var i = 0; i < pixels.length; i++) {
            pixels[i] = (byte) (i % 4 == 3 ? 255 - (i / 4) % 7 : random.nextInt(256));
        }
        return picture;
    }

    private static byte[] encoded(Format format) throws Exception {
        return Images.encode(picture(), format.format);
    }

    private static Optional<ImageFormat> detectInMemory(byte[] data) {
        return Images.detect(data);
    }

    private static ImageInfo probeInMemory(byte[] data) throws MediaException, InterruptedException {
        return Images.probe(data);
    }

    private static DecodedImage decodeInMemory(byte[] data) throws MediaException, InterruptedException {
        return Images.decode(data);
    }

    private static DecodedImage decodeInMemory(byte[] data, ImageDecoderOptions options) throws MediaException, InterruptedException {
        return Images.decode(data, options);
    }

    private static ImageInfo probeWithDecoder(Format format, MemoryMediaSource source) throws MediaException, InterruptedException {
        return switch (format) {
            case JPEG -> JpegDecoder.probe(source);
            case PNG -> PngDecoder.probe(source);
            case GIF -> GifDecoder.probe(source);
            case WEBP -> WebpDecoder.probe(source);
            case BMP -> BmpDecoder.probe(source);
            case TIFF -> TiffDecoder.probe(source);
            case ICO -> IcoDecoder.probe(source);
            case JXL -> JxlDecoder.probe(source);
        };
    }

    private static DecodedImage decodeWithDecoder(Format format, MemoryMediaSource source) throws MediaException, InterruptedException {
        return switch (format) {
            case JPEG -> JpegDecoder.decode(source);
            case PNG -> PngDecoder.decode(source);
            case GIF -> GifDecoder.decode(source);
            case WEBP -> WebpDecoder.decode(source);
            case BMP -> BmpDecoder.decode(source);
            case TIFF -> TiffDecoder.decode(source);
            case ICO -> IcoDecoder.decode(source);
            case JXL -> JxlDecoder.decode(source);
        };
    }

    private static DecodedImage decodeWithDecoder(Format format, MemoryMediaSource source,
                                                  ImageDecoderOptions options) throws MediaException, InterruptedException {
        return switch (format) {
            case JPEG -> JpegDecoder.decode(source, options);
            case PNG -> PngDecoder.decode(source, options);
            case GIF -> GifDecoder.decode(source, options);
            case WEBP -> WebpDecoder.decode(source, options);
            case BMP -> BmpDecoder.decode(source, options);
            case TIFF -> TiffDecoder.decode(source, options);
            case ICO -> IcoDecoder.decode(source, options);
            case JXL -> JxlDecoder.decode(source, options);
        };
    }

    private static byte[] rgba(DecodedImage image) throws MediaException {
        return RasterTesting.tight(ImageOps.toRgba(image.picture()));
    }

    private static void assertSameImage(DecodedImage expected, DecodedImage actual) throws MediaException {
        assertEquals(expected.format(), actual.format());
        assertEquals(expected.orientation(), actual.orientation());
        assertEquals(expected.sourceWidth(), actual.sourceWidth());
        assertEquals(expected.sourceHeight(), actual.sourceHeight());
        assertEquals(expected.picture().width(), actual.picture().width());
        assertEquals(expected.picture().height(), actual.picture().height());
        assertEquals(expected.picture().getClass(), actual.picture().getClass());
        RasterTesting.assertSameRgba(rgba(expected), rgba(actual), expected.picture().width(), "pixels");
    }

    @Nested
    @DisplayName("Images byte[] methods")
    class Registry {
        @ParameterizedTest
        @EnumSource(Format.class)
        @DisplayName("detect(byte[]) recognizes what detect(MediaSource) recognizes")
        void detect(Format format) throws Exception {
            var data = encoded(format);
            assertEquals(Optional.of(format.format), detectInMemory(data));
            assertEquals(Images.detect(MediaSource.of(data)), detectInMemory(data));
        }

        @Test
        @DisplayName("detect(byte[]) of bytes that are no image is empty")
        void detectUnknown() {
            assertEquals(Optional.empty(), detectInMemory(new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12}));
            assertEquals(Optional.empty(), detectInMemory(new byte[0]));
        }

        @ParameterizedTest
        @EnumSource(Format.class)
        @DisplayName("probe(byte[]) equals probe(MediaSource)")
        void probe(Format format) throws Exception {
            var data = encoded(format);
            var info = probeInMemory(data);
            assertEquals(Images.probe(MediaSource.of(data)), info);
            assertEquals(33, info.width());
            assertEquals(21, info.height());
        }

        @ParameterizedTest
        @EnumSource(Format.class)
        @DisplayName("decode(byte[]) equals decode(MediaSource)")
        void decode(Format format) throws Exception {
            var data = encoded(format);
            var copy = data.clone();
            assertSameImage(Images.decode(MediaSource.of(data)), decodeInMemory(data));
            assertArrayEquals(copy, data, "the input is not modified");
        }

        @ParameterizedTest
        @EnumSource(Format.class)
        @DisplayName("decode(byte[], options) honors the region as decode(MediaSource, options) does")
        void decodeRegion(Format format) throws Exception {
            var data = encoded(format);
            var options = ImageDecoderOptions.builder().region(new Region(3, 5, 17, 9)).build();
            var image = decodeInMemory(data, options);
            assertEquals(17, image.picture().width());
            assertEquals(9, image.picture().height());
            assertSameImage(Images.decode(MediaSource.of(data), options), image);
        }

        @ParameterizedTest
        @EnumSource(Format.class)
        @DisplayName("an input cut short is Malformed")
        void truncated(Format format) throws Exception {
            var data = encoded(format);
            var cut = Arrays.copyOf(data, 24);
            assertEquals(Images.detect(MediaSource.of(cut)), detectInMemory(cut));
            assertThrows(MediaException.Malformed.class, () -> decodeInMemory(cut));
        }

        @Test
        @DisplayName("bytes that are no image are Unsupported")
        void unknown() {
            var data = new byte[64];
            assertThrows(MediaException.Unsupported.class, () -> probeInMemory(data));
            assertThrows(MediaException.Unsupported.class, () -> decodeInMemory(data));
        }
    }

    @Nested
    @DisplayName("decoder overloads of MemoryMediaSource")
    class Decoders {
        @ParameterizedTest
        @EnumSource(Format.class)
        @DisplayName("probe(MemoryMediaSource) equals probe(MediaSource)")
        void probe(Format format) throws Exception {
            var data = encoded(format);
            assertEquals(Images.probe(MediaSource.of(data)), probeWithDecoder(format, MediaSource.of(data)));
        }

        @ParameterizedTest
        @EnumSource(Format.class)
        @DisplayName("decode(MemoryMediaSource) equals decode(MediaSource) for arrays, buffers and segments")
        void decode(Format format) throws Exception {
            var data = encoded(format);
            var expected = Images.decode(MediaSource.of(data));
            assertSameImage(expected, decodeWithDecoder(format, MediaSource.of(data)));
            var padded = new byte[data.length + 7];
            System.arraycopy(data, 0, padded, 5, data.length);
            assertSameImage(expected, decodeWithDecoder(format, MediaSource.of(padded, 5, data.length)));
            assertSameImage(expected, decodeWithDecoder(format, MediaSource.of(ByteBuffer.wrap(data))));
            try (var arena = Arena.ofShared()) {
                var segment = arena.allocate(data.length);
                segment.copyFrom(java.lang.foreign.MemorySegment.ofArray(data));
                assertSameImage(expected, decodeWithDecoder(format, MediaSource.of(segment)));
            }
        }

        @ParameterizedTest
        @EnumSource(Format.class)
        @DisplayName("decode(MemoryMediaSource, options) honors the options")
        void decodeWithOptions(Format format) throws Exception {
            var data = encoded(format);
            var options = ImageDecoderOptions.builder().region(new Region(1, 2, 8, 6)).build();
            var image = decodeWithDecoder(format, MediaSource.of(data), options);
            assertEquals(8, image.picture().width());
            assertEquals(6, image.picture().height());
            assertSameImage(Images.decode(MediaSource.of(data), options), image);
        }

        @ParameterizedTest
        @EnumSource(Format.class)
        @DisplayName("an input cut short is Malformed")
        void truncated(Format format) throws Exception {
            var data = encoded(format);
            var cut = MediaSource.of(data, 0, 24);
            assertThrows(MediaException.Malformed.class, () -> decodeWithDecoder(format, cut));
        }
    }
}
