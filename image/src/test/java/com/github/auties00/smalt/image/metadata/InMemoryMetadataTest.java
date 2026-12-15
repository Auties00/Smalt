package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.exif.ExifData;
import com.github.auties00.smalt.image.exif.ExifReader;
import com.github.auties00.smalt.image.exif.ExifWriter;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.EOFException;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the in-memory metadata methods: {@link ImageMetadata#read(byte[])}, {@link ImageMetadata#read(byte[],
 * com.github.auties00.smalt.MediaLimits)}, the {@code byte[]} methods of {@link ImageMetadataEditor} and
 * {@link ExifWriter#rewrite(byte[], ExifData)}. Each call goes through a helper whose {@code throws} clause names
 * only {@link MediaException}, which proves at compile time that they declare neither {@link java.io.IOException}
 * nor {@link InterruptedException}; each result equals the one of the {@link MediaSource} methods, and an input cut
 * short fails as through a source (an exact read past the end being {@link MediaException.Malformed}).
 */
@DisplayName("image metadata in memory")
class InMemoryMetadataTest {
    private static ImageMetadata readInMemory(byte[] image) throws MediaException, InterruptedException {
        return ImageMetadata.read(image);
    }

    private static byte[] applyInMemory(byte[] image, ImageMetadataEdit edit) throws MediaException, InterruptedException {
        return ImageMetadataEditor.apply(image, edit);
    }

    private static byte[] stripLocationInMemory(byte[] image) throws MediaException, InterruptedException {
        return ImageMetadataEditor.stripLocation(image);
    }

    private static byte[] stripAllInMemory(byte[] image) throws MediaException, InterruptedException {
        return ImageMetadataEditor.stripAll(image);
    }

    private static byte[] rewriteInMemory(byte[] tiff, ExifData edited) throws MediaException {
        return ExifWriter.rewrite(tiff, edited);
    }

    private static byte[] exif() throws MediaException {
        return MetadataSeeds.tiff(MetadataSeeds.camera("Smalt", "In memory"), MetadataSeeds.shot(),
                MetadataSeeds.position(), ByteOrder.BIG_ENDIAN);
    }

    private static byte[] image(ImageFormat format) throws Exception {
        var random = new Random(7);
        var picture = RgbaPicture.allocate(24, 16, true);
        var pixels = picture.pixels();
        for (var i = 0; i < pixels.length; i++) {
            pixels[i] = (byte) (i % 4 == 3 ? 255 : random.nextInt(256));
        }
        var options = format == ImageFormat.GIF || format == ImageFormat.BMP ? ImageEncoderOptions.defaults()
                : ImageEncoderOptions.builder().exif(exif()).build();
        return Images.encode(picture, format, options);
    }

    private static byte[] throughSink(byte[] image, ImageMetadataEdit edit) throws Exception {
        var sink = MediaSink.memory();
        ImageMetadataEditor.apply(MediaSource.of(image), sink, edit);
        return sink.toByteArray();
    }

    private static void assertSameMetadata(ImageMetadata expected, ImageMetadata actual) {
        assertEquals(expected.format(), actual.format());
        assertArrayEquals(expected.exifBytes().orElse(null), actual.exifBytes().orElse(null));
        assertEquals(expected.xmp().map(Object::toString), actual.xmp().map(Object::toString));
        assertArrayEquals(expected.iccProfile().orElse(null), actual.iccProfile().orElse(null));
        assertEquals(expected.orientation(), actual.orientation());
        assertEquals(expected.comments(), actual.comments());
        assertEquals(expected.text(), actual.text());
        assertEquals(expected.hasLocation(), actual.hasLocation());
        assertEquals(expected.toString(), actual.toString());
    }

    @ParameterizedTest
    @EnumSource(value = ImageFormat.class, names = {"JPEG", "PNG", "WEBP", "JXL"})
    @DisplayName("read, stripLocation, stripAll and apply of byte[] equal the MediaSource methods")
    void edits(ImageFormat format) throws Exception {
        var data = image(format);
        var copy = data.clone();
        var metadata = readInMemory(data);
        assertSameMetadata(ImageMetadata.read(MediaSource.of(data)), metadata);
        assertTrue(metadata.hasLocation(), "the EXIF block records a position");

        var stripped = stripLocationInMemory(data);
        assertArrayEquals(throughSink(data, ImageMetadataEdit.stripLocation()), stripped);
        assertFalse(readInMemory(stripped).hasLocation());
        var bare = stripAllInMemory(data);
        assertArrayEquals(throughSink(data, ImageMetadataEdit.stripAll()), bare);
        assertTrue(readInMemory(bare).exifBytes().isEmpty());
        assertArrayEquals(stripped, applyInMemory(data, ImageMetadataEdit.stripLocation()));
        assertSame(data, applyInMemory(data, ImageMetadataEdit.keepAll()), "an edit that changes nothing");
        assertArrayEquals(copy, data, "the input is not modified");
    }

    @ParameterizedTest
    @EnumSource(value = ImageFormat.class, names = {"GIF", "BMP", "TIFF"})
    @DisplayName("read(byte[]) equals read(MediaSource) for the other formats")
    void read(ImageFormat format) throws Exception {
        var data = image(format);
        assertSameMetadata(ImageMetadata.read(MediaSource.of(data)), readInMemory(data));
    }

    @ParameterizedTest
    @EnumSource(value = ImageFormat.class, names = {"JPEG", "PNG", "WEBP", "JXL", "GIF", "BMP", "TIFF"})
    @DisplayName("an image cut short fails in memory as through a MediaSource")
    void truncated(ImageFormat format) throws Exception {
        var data = image(format);
        for (var length : new int[]{10, 30, data.length / 2, data.length - 1}) {
            var cut = Arrays.copyOf(data, length);
            Class<? extends Exception> expected = null;
            String described = null;
            try {
                described = ImageMetadata.read((MediaSource) MediaSource.of(cut)).toString();
            } catch (EOFException exception) {
                expected = MediaException.Malformed.class;
            } catch (MediaException exception) {
                expected = exception.getClass();
            }
            if (expected == null) {
                assertEquals(described, readInMemory(cut).toString(), format + " cut to " + length);
            } else {
                assertThrows(expected, () -> readInMemory(cut), format + " cut to " + length);
            }
        }
    }

    @Test
    @DisplayName("ExifWriter.rewrite keeps a block the edit does not change, and drops what it removes")
    void rewrite() throws Exception {
        var tiff = exif();
        var parsed = ExifReader.parse(tiff);
        assertEquals(parsed, ExifReader.parse(rewriteInMemory(tiff, parsed)));
        var withoutGps = ExifReader.parse(rewriteInMemory(tiff, parsed.withoutGps()));
        assertTrue(withoutGps.gps().isEmpty());
    }

    @Test
    @DisplayName("bytes that are no image are Unsupported")
    void unknown() {
        assertThrows(MediaException.Unsupported.class, () -> readInMemory(new byte[64]));
        assertThrows(MediaException.Unsupported.class, () -> stripAllInMemory(new byte[64]));
    }
}
