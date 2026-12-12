package com.github.auties00.smalt.internal.heif;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Chromaticity;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.ContentLightLevel;
import com.github.auties00.smalt.image.MasteringDisplay;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Fixtures;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the writer of the low-overhead image file format's {@code mini} box (ISO/IEC 23008-12:2024 Amendment 2,
 * clause O.4): it rewrites libheif's {@code mif3} files byte for byte from the items their boxes describe, and every
 * field it writes reads back through {@link MinimizedImageBox} into the same items and properties.
 */
@DisplayName("HEIF mini box writer")
class HeifMinimizedImageWriterTest {
    private static final byte[] AV1C = {(byte) 0x81, 0x00, 0x0C, 0x00};

    private static final byte[] TIFF = {'M', 'M', 0, 42, 0, 0, 0, 8, 0, 0};

    private static HeifFile parse(byte[] data) throws IOException, MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded, InterruptedException {
        return HeifFile.parse(MediaSource.of(data), MediaLimits.DEFAULT);
    }

    private static MinimizedImageWriter.Content content(ChromaFormat format, int depth, ColorInfo color, byte[] icc,
                                                        Orientation orientation, boolean alpha, byte[] exif,
                                                        byte[] xmp) {
        var main = new byte[300];
        Arrays.fill(main, (byte) 0x5A);
        var alphaData = alpha ? new byte[]{1, 2, 3, 4, 5} : null;
        var alphaConfig = alpha ? new byte[]{(byte) 0x81, 0x00, 0x1C, 0x00} : null;
        return new MinimizedImageWriter.Content("av01", "av1C", "avif", 200, 100, format, depth, color, icc,
                orientation, AV1C, main, alphaConfig, alphaData, false, exif, xmp);
    }

    /**
     * Returns the content a {@code mif3} file describes, read back through its equivalent items.
     */
    private static MinimizedImageWriter.Content read(byte[] data) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException.Unsupported.Feature, MediaException.LimitExceeded,
            InterruptedException {
        var file = parse(data);
        var source = MediaSource.of(data);
        var image = file.primaryItem();
        var config = image.property(HeifProperty.Av1Configuration.class);
        var extent = image.property(HeifProperty.SpatialExtent.class);
        var nclx = image.property(HeifProperty.ColorNclx.class);
        var icc = image.property(HeifProperty.ColorIcc.class);
        var format = config.monochrome() ? ChromaFormat.MONOCHROME : !config.subsamplingX() ? ChromaFormat.YUV444
                : config.subsamplingY() ? ChromaFormat.YUV420 : ChromaFormat.YUV422;
        var color = new ColorInfo(MatrixCoefficients.of(nclx.matrix()), nclx.fullRange() ? ColorRange.FULL
                : ColorRange.LIMITED, ColorPrimaries.of(nclx.primaries()), TransferCharacteristics.of(nclx.transfer()));
        byte[] alphaConfig = null;
        byte[] alphaData = null;
        var alpha = file.auxiliariesOf(image.id());
        if (!alpha.isEmpty()) {
            alphaConfig = alpha.getFirst().property(HeifProperty.Av1Configuration.class).record();
            alphaData = file.readItem(source, alpha.getFirst(), MediaLimits.DEFAULT);
        }
        byte[] exif = null;
        byte[] xmp = null;
        for (var item : file.items()) {
            if (item.type().equals("Exif")) {
                var payload = file.readItem(source, item, MediaLimits.DEFAULT);
                exif = Arrays.copyOfRange(payload, 4, payload.length);
            } else if (item.type().equals("mime")) {
                xmp = file.readItem(source, item, MediaLimits.DEFAULT);
            }
        }
        return new MinimizedImageWriter.Content(image.type(), "av1C", "avif", (int) extent.width(),
                (int) extent.height(), format, image.property(HeifProperty.PixelInformation.class).depths()[0], color,
                icc == null ? null : icc.profile(), Orientation.NORMAL, config.record(),
                file.readItem(source, image, MediaLimits.DEFAULT), alphaConfig, alphaData, false, exif, xmp);
    }

    @ParameterizedTest
    @ValueSource(strings = {"heif-libheif-simple_osm_tile_alpha.avif", "heif-libheif-simple_osm_tile_meta.avif"})
    @DisplayName("rewrite libheif's mif3 files byte for byte from the items they describe")
    void rewritesLibheif(String vector) throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded, InterruptedException {
        var data = Fixtures.read(Conformance.vector(vector));
        var written = MinimizedImageWriter.write(read(data)).orElseThrow();
        assertArrayEquals(data, written);
    }

    @ParameterizedTest
    @EnumSource(value = ChromaFormat.class, names = {"MONOCHROME", "YUV420", "YUV422", "YUV444"})
    @DisplayName("write the chroma format, bit depth, alpha, ICC profile, Exif and XMP data the reader expands")
    void roundTrip(ChromaFormat format) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException.Unsupported.Feature, MediaException.LimitExceeded,
            InterruptedException {
        var color = format == ChromaFormat.MONOCHROME
                ? new ColorInfo(MatrixCoefficients.UNSPECIFIED, ColorRange.LIMITED, ColorPrimaries.BT2020,
                TransferCharacteristics.PQ)
                : new ColorInfo(MatrixCoefficients.BT709, ColorRange.FULL, ColorPrimaries.BT709,
                TransferCharacteristics.SRGB);
        var icc = new byte[1500];
        Arrays.fill(icc, (byte) 7);
        var xmp = "<x:xmpmeta/>".getBytes(StandardCharsets.US_ASCII);
        var content = content(format, 10, color, icc, Orientation.TRANSVERSE, true, TIFF, xmp);
        var data = MinimizedImageWriter.write(content).orElseThrow();
        var file = parse(data);
        assertEquals("mif3", file.majorBrand());
        var read = read(data);
        // the box codes the chroma format, which the expanded items carry as the channel count of pixi and in the
        // codec configuration (here a stand-in), so the rewrite of what they describe with it is the same file
        var channels = file.primaryItem().property(HeifProperty.PixelInformation.class).depths().length;
        assertEquals(format == ChromaFormat.MONOCHROME ? 1 : 3, channels);
        var rewritten = new MinimizedImageWriter.Content(read.itemType(), read.configType(), read.minorVersion(),
                read.width(), read.height(), format, read.bitDepth(), read.color(), read.icc(), Orientation.TRANSVERSE,
                read.mainConfig(), read.mainData(), read.alphaConfig(), read.alphaData(), false, read.exif(),
                read.xmp());
        assertArrayEquals(data, MinimizedImageWriter.write(rewritten).orElseThrow());
        assertEquals(10, read.bitDepth());
        assertEquals(color.matrix(), read.color().matrix());
        assertEquals(color.range(), read.color().range());
        assertEquals(color.primaries(), read.color().primaries());
        assertEquals(color.transfer(), read.color().transfer());
        assertArrayEquals(icc, read.icc());
        assertArrayEquals(content.mainData(), read.mainData());
        assertArrayEquals(content.alphaData(), read.alphaData());
        assertArrayEquals(content.alphaConfig(), read.alphaConfig());
        assertArrayEquals(TIFF, read.exif());
        assertArrayEquals(xmp, read.xmp());
        var image = file.primaryItem();
        assertEquals(3, image.property(HeifProperty.Rotation.class).quarterTurns());
        assertEquals(0, image.property(HeifProperty.Mirror.class).axis());
    }

    @ParameterizedTest
    @EnumSource(Orientation.class)
    @DisplayName("code every orientation as the rotation and mirroring a meta box gives it")
    void orientations(Orientation orientation) throws IOException, MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded, InterruptedException {
        var data = MinimizedImageWriter.write(content(ChromaFormat.YUV420, 8, ColorInfo.JPEG, null, orientation,
                false, null, null)).orElseThrow();
        var image = parse(data).primaryItem();
        var expected = HeifWriter.orientation(orientation);
        var rotation = image.property(HeifProperty.Rotation.class);
        var mirror = image.property(HeifProperty.Mirror.class);
        var actual = 0;
        for (var property : expected) {
            var type = new String(property.box(), 4, 4, StandardCharsets.US_ASCII);
            var value = property.box()[8];
            if (type.equals("irot")) {
                assertEquals(value, rotation.quarterTurns());
            } else {
                assertEquals(value, mirror.axis());
            }
            actual++;
        }
        assertEquals(actual, (rotation == null ? 0 : 1) + (mirror == null ? 0 : 1));
    }

    @Test
    @DisplayName("write the content light level and mastering display as the HDR properties of the image")
    void hdr() throws IOException, MediaException.Malformed, MediaException.Unsupported.Feature,
            MediaException.LimitExceeded, InterruptedException {
        var display = new MasteringDisplay(new Chromaticity(0.708, 0.292), new Chromaticity(0.17, 0.797),
                new Chromaticity(0.131, 0.046), new Chromaticity(0.3127, 0.329), 1000, 0.005);
        var color = new ColorInfo(MatrixCoefficients.BT2020_NCL, ColorRange.LIMITED, ColorPrimaries.BT2020,
                TransferCharacteristics.PQ).withContentLightLevel(new ContentLightLevel(1000, 400))
                .withMasteringDisplay(display);
        var data = MinimizedImageWriter.write(content(ChromaFormat.YUV420, 10, color, null, Orientation.NORMAL,
                false, null, null)).orElseThrow();
        var image = parse(data).primaryItem();
        var expected = HeifWriter.colorProperties(color, null);
        var clli = image.property(HeifProperty.ContentLightLevel.class);
        assertEquals(1000, clli.maxContentLightLevel());
        assertEquals(400, clli.maxPictureAverageLightLevel());
        // the mdcv property the box expands to holds the fields a meta box writer gives the same display
        var mdcv = image.property(HeifProperty.MasteringDisplay.class);
        var box = expected.get(2).box();
        var fields = ByteBuffer.wrap(box, 8, box.length - 8);
        for (var i = 0; i < 6; i++) {
            assertEquals(fields.getShort() & 0xFFFF, mdcv.primaries()[i]);
        }
        assertEquals(fields.getShort() & 0xFFFF, mdcv.whitePointX());
        assertEquals(fields.getShort() & 0xFFFF, mdcv.whitePointY());
        assertEquals(fields.getInt() & 0xFFFFFFFFL, mdcv.maxLuminance());
        assertEquals(fields.getInt() & 0xFFFFFFFFL, mdcv.minLuminance());
    }

    @Test
    @DisplayName("report what the box cannot describe")
    void notRepresentable() {
        var wide = new MinimizedImageWriter.Content("av01", "av1C", "avif", 40000, 10, ChromaFormat.YUV420, 8,
                ColorInfo.JPEG, null, Orientation.NORMAL, AV1C, new byte[10], null, null, false, null, null);
        assertTrue(MinimizedImageWriter.write(wide).isEmpty());
        var prefixedExif = content(ChromaFormat.YUV420, 8, ColorInfo.JPEG, null, Orientation.NORMAL, false,
                new byte[]{'E', 'x', 'i', 'f', 0, 0, 'M', 'M', 0, 42}, null);
        assertTrue(MinimizedImageWriter.write(prefixedExif).isEmpty());
        var grayMatrix = content(ChromaFormat.MONOCHROME, 8, ColorInfo.JPEG, null, Orientation.NORMAL, false, null,
                null);
        assertTrue(MinimizedImageWriter.write(grayMatrix).isEmpty());
        var chroma440 = content(ChromaFormat.YUV440, 8, ColorInfo.JPEG, null, Orientation.NORMAL, false, null, null);
        assertTrue(MinimizedImageWriter.write(chroma440).isEmpty());
    }

    @Test
    @DisplayName("serialize a sample transform that parses back to the same expression")
    void sampleTransform() throws MediaException.Malformed, MediaException.Unsupported.Feature {
        for (var bits : new int[]{8, 16, 32, 64}) {
            var transform = new HeifSampleTransform(bits, new int[]{0, 1, 130, 2, 0, 131, 128},
                    new long[]{-16, 0, 0, 0, 100, 0, 0}, 2);
            var parsed = HeifSampleTransform.parse(transform.toByteArray(), 2);
            assertEquals(bits, parsed.intermediateBits());
            assertArrayEquals(transform.tokens(), parsed.tokens());
            assertArrayEquals(transform.constants(), parsed.constants());
        }
    }
}
