package com.github.auties00.smalt.image.avif;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.ContentLightLevel;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.internal.heif.HeifFile;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.video.av1.internal.SequenceHeader;
import com.github.auties00.smalt.video.av1.internal.encoder.StillTesting;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the low-overhead AVIF files ({@code mif3} brand, {@code mini} box, ISO/IEC 23008-12:2024 Amendment 2) the
 * encoder writes: they hold the same coded images and metadata as the regular file of the same options, which the
 * decoder shows identically, in fewer bytes, and pictures the box cannot describe fall back to a regular file. The
 * box writer itself is checked against libheif's {@code mif3} files in core's {@code HeifMinimizedImageWriterTest}.
 */
class AvifLowOverheadTest {
    private static final byte[] EXIF = {'I', 'I', 42, 0, 8, 0, 0, 0, 0, 0};

    private static final byte[] XMP = "<x:xmpmeta xmlns:x='adobe:ns:meta/'/>".getBytes(StandardCharsets.US_ASCII);

    private static RgbaPicture transparent() throws IOException, MediaException.Unsupported,
            MediaException.CapacityExceeded {
        var source = ImageOps.toRgba(AvifEncoderCompositionTest.picture(StillTesting.foreman(0), ColorInfo.JPEG));
        var out = RgbaPicture.allocate(source.width(), source.height(), true);
        for (var i = 0; i < source.width() * source.height(); i++) {
            System.arraycopy(source.pixels(), i * 4, out.pixels(), i * 4, 3);
            out.pixels()[i * 4 + 3] = (byte) (i % source.width());
        }
        return out;
    }

    private static void assertSameImage(DecodedImage expected, DecodedImage actual) throws MediaException.Unsupported,
            MediaException.CapacityExceeded {
        assertArrayEquals(ImageOps.toRgba(expected.picture()).pixels(), ImageOps.toRgba(actual.picture()).pixels());
        assertEquals(expected.orientation(), actual.orientation());
        assertArrayEquals(expected.exif().orElse(null), actual.exif().orElse(null));
        assertArrayEquals(expected.xmp().orElse(null), actual.xmp().orElse(null));
        assertArrayEquals(expected.iccProfile().orElse(null), actual.iccProfile().orElse(null));
    }

    @Test
    @DisplayName("write the color and alpha images, ICC profile, orientation, Exif and XMP in a mini box")
    void transparentWithMetadata() throws IOException, MediaException.Unsupported, MediaException.Malformed,
            MediaException, InterruptedException {
        var options = AvifEncoderOptions.builder().quality(70).speed(9).orientation(Orientation.ROTATE_270)
                .colorProfile(ColorProfile.displayP3()).exif(EXIF).xmp(XMP).premultipliedAlpha(true).build();
        var regular = AvifEncoder.encode(transparent(), options);
        var minimized = AvifEncoder.encode(transparent(), options.toBuilder().lowOverhead(true).build());
        var file = HeifFile.parse(MediaSource.of(minimized), MediaLimits.DEFAULT);
        assertEquals("mif3", file.majorBrand());
        assertEquals("mini", new String(minimized, 20, 4, StandardCharsets.US_ASCII));
        assertTrue(minimized.length < regular.length, minimized.length + " bytes, " + regular.length + " regular");
        assertSameImage(AvifDecoder.decode(MediaSource.of(regular)), AvifDecoder.decode(MediaSource.of(minimized)));
        var regularFile = HeifFile.parse(MediaSource.of(regular), MediaLimits.DEFAULT);
        assertArrayEquals(regularFile.readItem(MediaSource.of(regular), regularFile.primaryItem(), MediaLimits.DEFAULT),
                file.readItem(MediaSource.of(minimized), file.primaryItem(), MediaLimits.DEFAULT));
    }

    @Test
    @DisplayName("write a 12-bit monochrome image and a 10-bit HDR image with explicit CICP values")
    void depthsAndHdr() throws IOException, MediaException.Unsupported, MediaException.Malformed, MediaException,
            InterruptedException {
        var gray = AvifEncoderCompositionTest.picture(StillTesting.synthetic(120, 90, SequenceHeader.LAYOUT_I400, 12,
                4), new ColorInfo(MatrixCoefficients.UNSPECIFIED, ColorRange.FULL, ColorPrimaries.BT709,
                TransferCharacteristics.SRGB));
        var hdr = AvifEncoderCompositionTest.picture(StillTesting.synthetic(120, 90, SequenceHeader.LAYOUT_I420, 10,
                5), new ColorInfo(MatrixCoefficients.BT2020_NCL, ColorRange.LIMITED, ColorPrimaries.BT2020,
                TransferCharacteristics.PQ).withContentLightLevel(new ContentLightLevel(1000, 300)));
        for (var picture : List.of(gray, hdr)) {
            var options = AvifEncoderOptions.builder().quality(80).speed(9).build();
            var regular = AvifEncoder.encode(picture, options);
            var minimized = AvifEncoder.encode(picture, options.toBuilder().lowOverhead(true).build());
            assertEquals("mif3", HeifFile.parse(MediaSource.of(minimized), MediaLimits.DEFAULT).majorBrand());
            var wide = ImageDecoderOptions.builder().highBitDepth(true).build();
            var expected = AvifDecoder.decode(MediaSource.of(regular), wide);
            var actual = AvifDecoder.decode(MediaSource.of(minimized), wide);
            var expectedPicture = (Yuv16Picture) expected.picture();
            var actualPicture = (Yuv16Picture) actual.picture();
            assertEquals(expectedPicture.color(), actualPicture.color());
            assertEquals(expectedPicture.chromaFormat(), actualPicture.chromaFormat());
            assertArrayEquals(ImageOps.toRgba16(expectedPicture).pixels(), ImageOps.toRgba16(actualPicture).pixels());
        }
    }

    @Test
    @DisplayName("fall back to a meta box for what the mini box cannot describe")
    void fallsBack() throws IOException, MediaException.Unsupported, MediaException.Malformed,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        var picture = AvifEncoderCompositionTest.picture(StillTesting.foreman(0), ColorInfo.JPEG);
        var base = AvifEncoderOptions.builder().speed(9).lowOverhead(true);
        var cases = List.of(base.build().toBuilder().thumbnails(64).build(),
                base.build().toBuilder().gridTileSize(128).build(),
                base.build().toBuilder().exif(new byte[]{'E', 'x', 'i', 'f', 0, 0, 'I', 'I', 42, 0, 8, 0, 0, 0})
                        .build(),
                base.build().toBuilder().bitDepth(16).build());
        for (var options : cases) {
            var data = AvifEncoder.encode(picture, options);
            assertEquals("avif", HeifFile.parse(MediaSource.of(data), MediaLimits.DEFAULT).majorBrand(),
                    options.toString());
        }
        var collection = AvifEncoder.encode(List.of(picture, picture), base.build());
        assertEquals("avif", HeifFile.parse(MediaSource.of(collection), MediaLimits.DEFAULT).majorBrand());
        var depth = AvifEncoder.encode(picture, List.of(AvifAuxiliaryPicture.depth(picture)), base.build());
        assertEquals("avif", HeifFile.parse(MediaSource.of(depth), MediaLimits.DEFAULT).majorBrand());
        var gray = ImageOps.toRgba(picture);
        var mono = AvifEncoder.encode(gray, base.build().toBuilder().chromaFormat(ChromaFormat.MONOCHROME).build());
        assertEquals("avif", HeifFile.parse(MediaSource.of(mono), MediaLimits.DEFAULT).majorBrand());
    }
}
