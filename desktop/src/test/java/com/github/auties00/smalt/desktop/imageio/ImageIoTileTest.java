package com.github.auties00.smalt.desktop.imageio;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.tiff.TiffEncoder;
import com.github.auties00.smalt.image.tiff.TiffEncoderOptions;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import java.awt.image.BufferedImage;
import java.awt.image.Raster;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the tile grid of TIFF images read as {@code smalt-tiff}: the tiling, tile sizes and tiles the JDK's TIFF
 * reader reports for the same files (libtiff-style files written by the JDK's TIFF writer, Smalt's own tiled files
 * and GDAL's Cloud Optimized GeoTIFF golden files), BigTIFF files, untiled images, and malformed directory chains.
 */
@DisplayName("ImageIO TIFF tiles")
class ImageIoTileTest {
    private static ImageReader smalt() {
        var reader = ImageIO.getImageReadersByFormatName(SmaltImageIo.TIFF).next();
        assertInstanceOf(SmaltImageReader.class, reader);
        return reader;
    }

    private static ImageReader jdk() {
        var readers = ImageIO.getImageReadersByFormatName("tif");
        while (readers.hasNext()) {
            var reader = readers.next();
            if (reader.getClass().getName().equals("com.sun.imageio.plugins.tiff.TIFFImageReader")) {
                return reader;
            }
        }
        throw new AssertionError("the JDK's TIFF reader is not registered");
    }

    private static BufferedImage noise(int width, int height, int type, long seed) {
        var image = new BufferedImage(width, height, type);
        var random = new Random(seed);
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                image.setRGB(x, y, random.nextInt());
            }
        }
        return image;
    }

    /**
     * Writes pages with the JDK's TIFF writer: tiled 32x32 RGB, strips of gray, tiled 16x48 RGB with alpha.
     */
    private static byte[] jdkPages() throws IOException {
        var writer = ImageIO.getImageWritersByFormatName("tif").next();
        var bytes = new ByteArrayOutputStream();
        try (var output = ImageIO.createImageOutputStream(bytes)) {
            writer.setOutput(output);
            writer.prepareWriteSequence(null);
            var tiled = writer.getDefaultWriteParam();
            tiled.setTilingMode(ImageWriteParam.MODE_EXPLICIT);
            tiled.setTiling(32, 32, 0, 0);
            writer.writeToSequence(new IIOImage(noise(100, 70, BufferedImage.TYPE_INT_RGB, 1), null, null), tiled);
            writer.writeToSequence(new IIOImage(noise(45, 33, BufferedImage.TYPE_BYTE_GRAY, 2), null, null), null);
            var narrow = writer.getDefaultWriteParam();
            narrow.setTilingMode(ImageWriteParam.MODE_EXPLICIT);
            narrow.setTiling(16, 48, 0, 0);
            writer.writeToSequence(new IIOImage(noise(50, 50, BufferedImage.TYPE_INT_ARGB, 3), null, null), narrow);
            writer.endWriteSequence();
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }

    private static byte[] smaltTiled(boolean bigTiff, boolean bigEndian) throws IOException, MediaException.Unsupported,
            MediaException.CapacityExceeded, InterruptedException {
        var picture = RgbaPicture.allocate(300, 200, true);
        new Random(7).nextBytes(picture.pixels());
        return TiffEncoder.encode(picture, TiffEncoderOptions.builder().tiles(64, 48).bigTiff(bigTiff)
                .bigEndian(bigEndian).build());
    }

    private static void assertSamePixels(BufferedImage expected, BufferedImage actual, String what) {
        assertEquals(expected.getWidth(), actual.getWidth(), what + " width");
        assertEquals(expected.getHeight(), actual.getHeight(), what + " height");
        if (expected.getRaster().getNumBands() == 1) {
            // gray: the samples, since the JDK's linear gray and sRGB conversions differ in getRGB; an image
            // read as RGB has the gray sample in each color band
            var gray = expected.getRaster();
            var raster = actual.getRaster();
            var colors = actual.getColorModel().getNumColorComponents();
            for (var y = 0; y < gray.getHeight(); y++) {
                for (var x = 0; x < gray.getWidth(); x++) {
                    for (var band = 0; band < colors; band++) {
                        if (gray.getSample(x, y, 0) != raster.getSample(x, y, band)) {
                            assertEquals(gray.getSample(x, y, 0), raster.getSample(x, y, band),
                                    what + " band " + band + " at " + x + "," + y);
                        }
                    }
                }
            }
            return;
        }
        for (var y = 0; y < expected.getHeight(); y++) {
            for (var x = 0; x < expected.getWidth(); x++) {
                if (expected.getRGB(x, y) != actual.getRGB(x, y)) {
                    assertEquals(Integer.toHexString(expected.getRGB(x, y)), Integer.toHexString(actual.getRGB(x, y)),
                            what + " at " + x + "," + y);
                }
            }
        }
    }

    private static void assertSameSamples(Raster expected, Raster actual, String what) {
        assertEquals(expected.getWidth(), actual.getWidth(), what + " width");
        assertEquals(expected.getHeight(), actual.getHeight(), what + " height");
        assertEquals(expected.getNumBands(), actual.getNumBands(), what + " bands");
        var width = expected.getWidth();
        var height = expected.getHeight();
        var bands = expected.getNumBands();
        var a = expected.getPixels(expected.getMinX(), expected.getMinY(), width, height, (int[]) null);
        var b = actual.getPixels(actual.getMinX(), actual.getMinY(), width, height, (int[]) null);
        assertTrue(Arrays.equals(a, b), what + " samples (" + bands + " bands)");
    }

    /**
     * Checks the grid, every tile and the tile rasters of the Smalt reader against the JDK's reader on one file.
     */
    private static void assertLikeJdk(byte[] file) throws IOException {
        var smalt = smalt();
        var jdk = jdk();
        try (var smaltInput = ImageIO.createImageInputStream(new ByteArrayInputStream(file));
             var jdkInput = ImageIO.createImageInputStream(new ByteArrayInputStream(file))) {
            smalt.setInput(smaltInput);
            jdk.setInput(jdkInput);
            var count = jdk.getNumImages(true);
            assertEquals(count, smalt.getNumImages(true), "images");
            var tiledImages = 0;
            for (var image = 0; image < count; image++) {
                var tiled = jdk.isImageTiled(image);
                assertEquals(tiled, smalt.isImageTiled(image), "image " + image + " tiled");
                assertEquals(0, smalt.getTileGridXOffset(image));
                assertEquals(0, smalt.getTileGridYOffset(image));
                var width = smalt.getWidth(image);
                var height = smalt.getHeight(image);
                if (!tiled) {
                    assertEquals(width, smalt.getTileWidth(image), "untiled image " + image + " tile width");
                    assertEquals(height, smalt.getTileHeight(image), "untiled image " + image + " tile height");
                    assertSamePixels(jdk.read(image), smalt.readTile(image, 0, 0), "untiled image " + image);
                    var page = image;
                    assertThrows(IllegalArgumentException.class, () -> smalt.readTile(page, 0, 1));
                    continue;
                }
                tiledImages++;
                var tileWidth = jdk.getTileWidth(image);
                var tileHeight = jdk.getTileHeight(image);
                assertEquals(tileWidth, smalt.getTileWidth(image), "image " + image + " tile width");
                assertEquals(tileHeight, smalt.getTileHeight(image), "image " + image + " tile height");
                var columns = Math.ceilDiv(width, tileWidth);
                var rows = Math.ceilDiv(height, tileHeight);
                for (var row = 0; row < rows; row++) {
                    for (var column = 0; column < columns; column++) {
                        var what = "image " + image + " tile " + column + "," + row;
                        var tile = smalt.readTile(image, column, row);
                        assertSamePixels(jdk.readTile(image, column, row), tile, what);
                        var raster = smalt.readTileRaster(image, column, row);
                        assertEquals(0, raster.getMinX(), what + " raster x");
                        assertEquals(0, raster.getMinY(), what + " raster y");
                        assertSameSamples(tile.getRaster(), raster, what + " raster");
                    }
                }
                var page = image;
                assertThrows(IllegalArgumentException.class, () -> smalt.readTile(page, columns, 0));
                assertThrows(IllegalArgumentException.class, () -> smalt.readTile(page, 0, rows));
                assertThrows(IllegalArgumentException.class, () -> smalt.readTile(page, -1, 0));
                assertThrows(IllegalArgumentException.class, () -> smalt.readTileRaster(page, 0, -1));
            }
            assertTrue(tiledImages > 0, "the file has a tiled image");
        } finally {
            smalt.dispose();
            jdk.dispose();
        }
    }

    @Test
    @DisplayName("pages written by the JDK's TIFF writer, tiled and in strips, have the JDK reader's grid and tiles")
    void jdkWrittenPages() throws IOException {
        assertLikeJdk(jdkPages());
    }

    @ParameterizedTest(name = "bigEndian={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("Smalt's tiled TIFF has the JDK reader's grid and tiles, edge tiles clipped")
    void smaltWritten(boolean bigEndian) throws IOException, MediaException.Unsupported,
            MediaException.CapacityExceeded, InterruptedException {
        assertLikeJdk(smaltTiled(false, bigEndian));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"tiff-gdal-byte_little_endian_golden.tif",
            "tiff-gdal-byte_little_endian_blocksize_16_predictor_standard_golden.tif"})
    @DisplayName("GDAL's Cloud Optimized GeoTIFF files have the JDK reader's grid and tiles, every level")
    void gdalFiles(String name) throws IOException {
        assertLikeJdk(Files.readAllBytes(Conformance.vector(name)));
    }

    @ParameterizedTest(name = "bigEndian={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("a BigTIFF has the grid and the tiles the JDK reader gives the same picture as a classic TIFF")
    void bigTiff(boolean bigEndian) throws IOException, MediaException.Unsupported, MediaException.CapacityExceeded,
            InterruptedException {
        var big = smaltTiled(true, bigEndian);
        var classic = smaltTiled(false, bigEndian);
        assertEquals(43, big[2] + big[3], "a BigTIFF");
        var smalt = smalt();
        var jdk = jdk();
        try (var smaltInput = ImageIO.createImageInputStream(new ByteArrayInputStream(big));
             var jdkInput = ImageIO.createImageInputStream(new ByteArrayInputStream(classic))) {
            smalt.setInput(smaltInput);
            jdk.setInput(jdkInput);
            assertTrue(smalt.isImageTiled(0));
            assertEquals(jdk.getTileWidth(0), smalt.getTileWidth(0));
            assertEquals(jdk.getTileHeight(0), smalt.getTileHeight(0));
            for (var row = 0; row < Math.ceilDiv(200, 48); row++) {
                for (var column = 0; column < Math.ceilDiv(300, 64); column++) {
                    assertSamePixels(jdk.readTile(0, column, row), smalt.readTile(0, column, row),
                            "tile " + column + "," + row);
                }
            }
        } finally {
            smalt.dispose();
            jdk.dispose();
        }
    }

    @Test
    @DisplayName("images of other formats are one tile, the whole image")
    void otherFormats() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        var picture = RgbaPicture.allocate(40, 30, false);
        new Random(5).nextBytes(picture.pixels());
        var webp = Images.encode(picture, ImageFormat.WEBP, ImageEncoderOptions.lossless());
        var reader = ImageIO.getImageReadersByFormatName("webp").next();
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(webp))) {
            reader.setInput(input);
            assertFalse(reader.isImageTiled(0));
            assertEquals(40, reader.getTileWidth(0));
            assertEquals(30, reader.getTileHeight(0));
            assertSamePixels(reader.read(0), reader.readTile(0, 0, 0), "the only tile");
            assertThrows(IllegalArgumentException.class, () -> reader.readTile(0, 1, 0));
        } finally {
            reader.dispose();
        }
    }

    @Test
    @DisplayName("the directory walk keeps what it read of a truncated chain and stops on a loop")
    void malformedChains() throws IOException {
        var file = jdkPages();
        var directories = TiffTiles.read(MediaSource.of(file));
        assertEquals(3, directories.size());
        assertEquals(new TiffTiles.Directory(100, 70, 32, 32), directories.get(0));
        assertFalse(directories.get(1).tiled());
        assertEquals(new TiffTiles.Directory(50, 50, 16, 48), directories.get(2));

        // a chain whose last directory links back to the first is walked once
        var little = file[0] == 'I';
        var first = readInt(file, 4, little);
        var looped = file.clone();
        var last = first;
        for (var i = 0; i < 2; i++) {
            last = readInt(file, last + 2 + 12 * readShort(file, last, little), little);
        }
        writeInt(looped, last + 2 + 12 * readShort(file, last, little), first, little);
        assertEquals(3, TiffTiles.read(MediaSource.of(looped)).size());

        // a directory cut short ends the walk before it
        var cut = Arrays.copyOf(file, last + 2 + 12);
        assertTrue(TiffTiles.read(MediaSource.of(cut)).size() < 3);

        // not a TIFF, and a BigTIFF header with another offset size
        assertTrue(TiffTiles.read(MediaSource.of(new byte[]{'I', 'I', 42})).isEmpty());
        assertTrue(TiffTiles.read(MediaSource.of(new byte[]{'P', 'K', 3, 4, 0, 0, 0, 0})).isEmpty());
        assertTrue(TiffTiles.read(MediaSource.of(new byte[]{'I', 'I', 43, 0, 4, 0, 0, 0, 8, 0, 0, 0, 0, 0, 0, 0}))
                .isEmpty());

        // the reader of a file whose chain does not match its pages reports no grid rather than a wrong one
        var reader = smalt();
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(looped))) {
            reader.setInput(input);
            var count = reader.getNumImages(true);
            for (var image = 0; image < count; image++) {
                if (reader.isImageTiled(image)) {
                    assertEquals(directories.get(image).tileWidth(), reader.getTileWidth(image));
                }
            }
        } catch (IOException rejected) {
            // the codec may reject the looping chain outright, which is fine
        } finally {
            reader.dispose();
        }
    }

    private static int readShort(byte[] data, int offset, boolean little) {
        return little ? (data[offset] & 0xFF) | (data[offset + 1] & 0xFF) << 8
                : (data[offset] & 0xFF) << 8 | (data[offset + 1] & 0xFF);
    }

    private static int readInt(byte[] data, int offset, boolean little) {
        return little ? readShort(data, offset, true) | readShort(data, offset + 2, true) << 16
                : readShort(data, offset, false) << 16 | readShort(data, offset + 2, false);
    }

    private static void writeInt(byte[] data, int offset, int value, boolean little) {
        for (var i = 0; i < 4; i++) {
            data[offset + (little ? i : 3 - i)] = (byte) (value >>> (8 * i));
        }
    }
}
