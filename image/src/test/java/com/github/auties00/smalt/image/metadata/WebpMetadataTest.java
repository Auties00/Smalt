package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.image.exif.ExifData;
import com.github.auties00.smalt.image.exif.ExifValue;
import com.github.auties00.smalt.image.exif.ExifWriter;
import com.github.auties00.smalt.image.webp.WebpAnimationEncoder;
import com.github.auties00.smalt.image.webp.WebpAnimationEncoderOptions;
import com.github.auties00.smalt.image.webp.WebpContainer;
import com.github.auties00.smalt.image.webp.WebpEncoder;
import com.github.auties00.smalt.image.webp.WebpEncoderOptions;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.XmpPacket;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("WebP metadata")
class WebpMetadataTest {
    private static final ExifData EXIF = ExifData.EMPTY.with(ExifData.Directory.IFD0, 0x013B, new ExifValue.Ascii("Ada"))
            .with(ExifData.Directory.GPS, 0x0001, new ExifValue.Ascii("N"));

    private static final XmpPacket XMP = XmpPacket.empty().with(XmpPacket.DC, "title", "kept")
            .with(XmpPacket.EXIF, "GPSLatitude", "45,28.0N");

    static RgbaPicture noise(int width, int height, boolean alpha) {
        var random = new Random(width * 31L + height);
        var picture = RgbaPicture.allocate(width, height, alpha);
        var pixels = picture.pixels();
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                var at = y * picture.stride() + x * 4;
                pixels[at] = (byte) random.nextInt(256);
                pixels[at + 1] = (byte) random.nextInt(256);
                pixels[at + 2] = (byte) random.nextInt(256);
                pixels[at + 3] = alpha ? (byte) random.nextInt(256) : (byte) 255;
            }
        }
        return picture;
    }

    static byte[] file(String kind) throws Exception {
        return switch (kind) {
            case "lossy" -> WebpEncoder.encode(noise(96, 64, false), WebpEncoderOptions.lossy(80));
            case "lossy alpha" -> WebpEncoder.encode(noise(96, 64, true), WebpEncoderOptions.lossy(80));
            case "lossless" -> WebpEncoder.encode(noise(96, 64, false), WebpEncoderOptions.lossless());
            case "animated" -> {
                var out = new ByteArrayOutputStream();
                try (var writer = WebpAnimationEncoder.openAnimationWriter(48, 32, WebpAnimationEncoderOptions.lossy(80),
                        MediaSink.of(out))) {
                    writer.write(noise(48, 32, true), 40_000);
                    writer.write(noise(48, 32, false), 40_000);
                    writer.finish();
                }
                yield out.toByteArray();
            }
            case "unknown chunk" -> {
                // an extended file that ends with a chunk of a type the format does not define, whose padding byte
                // is missing
                var extended = WebpEncoder.encode(noise(96, 64, true), WebpEncoderOptions.lossy(80));
                var out = new ByteArrayOutputStream();
                out.writeBytes(extended);
                out.writeBytes(new byte[]{'Z', 'Z', 'Z', 'Z', 3, 0, 0, 0, 1, 2, 3});
                var bytes = out.toByteArray();
                var size = bytes.length - 8;
                bytes[4] = (byte) size;
                bytes[5] = (byte) (size >> 8);
                bytes[6] = (byte) (size >> 16);
                bytes[7] = (byte) (size >> 24);
                yield bytes;
            }
            default -> throw new AssertionError(kind);
        };
    }

    /** {@return the file an edit gives when made through the whole-file methods of WebpContainer} */
    static byte[] expected(byte[] file, byte[] exif, boolean removeExif, byte[] icc, boolean removeIcc, XmpPacket xmp,
                           boolean removeXmp) throws MediaException {
        var result = file;
        if (exif != null || removeExif) {
            result = exif != null ? WebpContainer.withExif(result, exif) : WebpContainer.removeExif(result);
        }
        if (icc != null || removeIcc) {
            result = icc != null ? WebpContainer.withIccProfile(result, icc) : WebpContainer.removeIccProfile(result);
        }
        if (xmp != null || removeXmp) {
            result = xmp != null ? WebpContainer.withXmp(result, xmp.toBytes()) : WebpContainer.removeXmp(result);
        }
        return result;
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"lossy", "lossy alpha", "lossless", "animated", "unknown chunk"})
    @DisplayName("lays out every edit as WebpContainer does")
    void layout(String kind) throws Exception {
        var file = file(kind);
        var icc = ColorProfile.srgb();
        var exif = ExifWriter.write(EXIF);
        var added = ImageMetadataEditor.apply(file, ImageMetadataEdit.keepAll().toBuilder().exif(EXIF).xmp(XMP)
                .colorProfile(icc).build());
        assertArrayEquals(expected(file, exif, false, icc.toByteArray(), false, XMP, false), added);
        var stripped = ImageMetadataEditor.stripLocation(added);
        var metadata = ImageMetadata.read(stripped);
        assertArrayEquals(expected(added, ExifWriter.rewrite(exif, EXIF.withoutGps()), false, null, false,
                metadata.xmp().orElseThrow(), false), stripped);
        // stripAll keeps the ICC profile
        assertArrayEquals(expected(added, null, true, null, false, null, true), ImageMetadataEditor.stripAll(added));
        assertArrayEquals(added, ImageMetadataEditor.apply(added, ImageMetadataEdit.keepAll()));
        // a file with bytes after its RIFF payload loses them only when it is rewritten
        var trailing = Arrays.copyOf(added, added.length + 3);
        assertArrayEquals(trailing, ImageMetadataEditor.apply(trailing, ImageMetadataEdit.keepAll()));
        assertArrayEquals(ImageMetadataEditor.stripAll(added), ImageMetadataEditor.stripAll(trailing));
    }

    @Test
    @DisplayName("reads and edits a file larger than the byte limit, holding only its metadata in memory")
    void largerThanLimit() throws Exception {
        var file = ImageMetadataEditor.apply(file("lossless"), ImageMetadataEdit.keepAll().toBuilder().exif(EXIF)
                .xmp(XMP).build());
        var limit = 4096;
        assertTrue(file.length > 4 * limit, "the image data exceeds the limit");
        var limits = MediaLimits.builder().maxBytes(limit).build();
        var metadata = ImageMetadata.read(MediaSource.of(file), limits);
        assertEquals(EXIF.ifd0().get(0x013B), metadata.exif().orElseThrow().ifd0().get(0x013B));
        var out = new ByteArrayOutputStream();
        ImageMetadataEditor.apply(MediaSource.of(file), MediaSink.of(out), ImageMetadataEdit.stripLocation()
                .toBuilder().limits(limits).build());
        assertArrayEquals(ImageMetadataEditor.stripLocation(file), out.toByteArray());
        // a metadata payload over the limit is still refused
        var large = ImageMetadataEditor.apply(file, ImageMetadataEdit.keepAll().toBuilder()
                .xmp(XmpPacket.empty().with(XmpPacket.DC, "description", "x".repeat(2 * limit))).build());
        assertThrows(MediaException.LimitExceeded.class, () -> ImageMetadata.read(MediaSource.of(large), limits));
    }

    @Test
    @DisplayName("refuses damaged RIFF structures as WebpContainer does")
    void malformed() throws Exception {
        var file = file("lossy alpha");
        for (var cut = 13; cut < file.length; cut += 7) {
            var damaged = Arrays.copyOf(file, cut);
            // the declared size follows the bytes, so that a chunk, not the header, overruns
            damaged[4] = (byte) (cut - 8);
            damaged[5] = (byte) ((cut - 8) >> 8);
            damaged[6] = 0;
            damaged[7] = 0;
            MediaException.Malformed refused = null;
            try {
                WebpContainer.parse(damaged);
            } catch (MediaException.Malformed exception) {
                refused = exception;
            }
            if (refused != null) {
                assertThrows(MediaException.Malformed.class, () -> ImageMetadata.read(damaged), "cut at " + cut);
            }
        }
    }
}
