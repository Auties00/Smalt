package com.github.auties00.smalt.desktop.imageio;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Tolerance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.event.IIOWriteWarningListener;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers thumbnail writing: the first thumbnail of an image becomes the JPEG thumbnail of the EXIF block of the
 * formats that keep one, which the Smalt reader and exiftool find again, the EXIF block it is added to keeps its
 * entries in both byte orders, and thumbnails a file cannot hold are reported to the warning listeners.
 */
@DisplayName("ImageIO thumbnail writing")
class ImageIoThumbnailWriteTest {
    private static BufferedImage gradient(int width, int height, int seed) {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                image.setRGB(x, y, (x * 255 / width) << 16 | (y * 255 / height) << 8 | (seed * 40) & 0xFF);
            }
        }
        return image;
    }

    /** {@return the JPEG the writers embed for a thumbnail, as the class of {@link SmaltImageWriter} describes} */
    private static byte[] embedded(BufferedImage thumbnail) throws IOException, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        return Images.encode(BufferedImages.toPicture(thumbnail), ImageFormat.JPEG,
                ImageEncoderOptions.ofQuality(SmaltImageWriter.THUMBNAIL_QUALITY));
    }

    /**
     * Checks that a thumbnail read back is the decode of the JPEG embedded for the written one, and that this JPEG
     * is close to the written thumbnail.
     */
    private static void assertClose(BufferedImage expected, BufferedImage actual) throws IOException, MediaException,
            MediaException.Unsupported, InterruptedException {
        var decoded = BufferedImages.toBufferedImage(Images.decode(MediaSource.of(embedded(expected))).picture());
        assertEquals(expected.getWidth(), actual.getWidth());
        assertEquals(expected.getHeight(), actual.getHeight());
        var source = new byte[expected.getWidth() * expected.getHeight() * 3];
        var jpeg = new byte[source.length];
        var at = 0;
        for (var y = 0; y < expected.getHeight(); y++) {
            for (var x = 0; x < expected.getWidth(); x++) {
                assertEquals(Integer.toHexString(decoded.getRGB(x, y)), Integer.toHexString(actual.getRGB(x, y)),
                        x + "," + y);
                for (var shift = 16; shift >= 0; shift -= 8, at++) {
                    source[at] = (byte) (expected.getRGB(x, y) >> shift);
                    jpeg[at] = (byte) (actual.getRGB(x, y) >> shift);
                }
            }
        }
        Tolerance.psnr(30).assertWithin("thumbnail", source, jpeg);
    }

    private static byte[] write(String name, IIOImage image, List<String> warnings) throws IOException {
        var writer = ImageIO.getImageWritersByFormatName(name).next();
        writer.addIIOWriteWarningListener((source, index, warning) -> warnings.add(warning));
        var bytes = new ByteArrayOutputStream();
        try (var output = ImageIO.createImageOutputStream(bytes)) {
            writer.setOutput(output);
            writer.write(null, image, writer.getDefaultWriteParam());
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"webp", "apng", "jxl", "avif", "heic"})
    @DisplayName("the first thumbnail is written into the EXIF block and read back by Smalt and exiftool")
    void written(String name, @TempDir Path directory) throws IOException, MediaException, MediaException.Unsupported,
            InterruptedException {
        var writer = ImageIO.getImageWritersByFormatName(name).next();
        assertEquals(1, writer.getNumThumbnailsSupported(null, null, null, null));
        writer.dispose();
        var image = gradient(64, 48, 1);
        var thumbnail = gradient(16, 12, 2);
        var warnings = new ArrayList<String>();
        var file = write(name, new IIOImage(image, List.of(thumbnail, gradient(8, 6, 3)), null), warnings);
        assertEquals(1, warnings.size(), warnings.toString());

        var reader = ImageIO.getImageReadersByFormatName(name).next();
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(file))) {
            reader.setInput(input);
            assertEquals(1, reader.getNumThumbnails(0));
            assertEquals(16, reader.getThumbnailWidth(0, 0));
            assertClose(thumbnail, reader.readThumbnail(0, 0));
            assertTrue(((SmaltImageMetadata) reader.getImageMetadata(0)).exif().isPresent());
        } finally {
            reader.dispose();
        }

        Oracle.assume(Oracle.Tool.EXIFTOOL);
        var path = directory.resolve("thumbnail." + name);
        Files.write(path, file);
        var jpeg = Oracle.run(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1), List.of("-b", "-ThumbnailImage",
                path.toString()));
        assertArrayEquals(embedded(thumbnail), jpeg, name);
    }

    @Test
    @DisplayName("the thumbnail is added to the image's EXIF block, which keeps its entries and orientation")
    void keepsExif(@TempDir Path directory) throws IOException, MediaException, InterruptedException {
        // a big-endian block whose IFD0 holds Make "Smalt" and Orientation 6
        var block = new ByteArrayOutputStream();
        block.writeBytes(new byte[]{'M', 'M', 0, 42, 0, 0, 0, 8, 0, 2});
        block.writeBytes(new byte[]{0x01, 0x0F, 0, 2, 0, 0, 0, 6, 0, 0, 0, 38});
        block.writeBytes(new byte[]{0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, 6, 0, 0});
        block.writeBytes(new byte[]{0, 0, 0, 0});
        block.writeBytes("Smalt\0".getBytes(StandardCharsets.US_ASCII));
        var writer = ImageIO.getImageWritersByFormatName("webp").next();
        var metadata = (SmaltImageMetadata) writer.getDefaultImageMetadata(null, null);
        writer.dispose();
        metadata.setExif(block.toByteArray());
        var thumbnail = gradient(20, 10, 4);
        var file = write("webp", new IIOImage(gradient(40, 20, 5), List.of(thumbnail), metadata), new ArrayList<>());

        var reader = ImageIO.getImageReadersByFormatName("webp").next();
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(file))) {
            reader.setInput(input);
            var read = (SmaltImageMetadata) reader.getImageMetadata(0);
            assertEquals(6, read.orientation().exifCode());
            assertEquals('M', read.exif().orElseThrow()[0]);
            assertClose(thumbnail, reader.readThumbnail(0, 0));
        } finally {
            reader.dispose();
        }
        Oracle.assume(Oracle.Tool.EXIFTOOL);
        var path = directory.resolve("exif.webp");
        Files.write(path, file);
        var make = new String(Oracle.run(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1),
                List.of("-s3", "-Make", "-ThumbnailLength", "-n", "-Orientation", path.toString())),
                StandardCharsets.UTF_8).strip().split("\\R");
        assertEquals("Smalt", make[0]);
        assertTrue(Integer.parseInt(make[1]) > 0);
        assertEquals("6", make[2]);
    }

    @Test
    @DisplayName("a second thumbnail directory replaces the first, in both byte orders")
    void replacesThumbnail() throws IOException {
        var first = encodeJpeg(gradient(8, 8, 1));
        var second = encodeJpeg(gradient(12, 6, 2));
        for (var block : List.of(ExifThumbnails.withThumbnail(null, first), bigEndianBlock())) {
            var once = ExifThumbnails.withThumbnail(block, first);
            assertEquals(8, ExifThumbnails.find(once).orElseThrow().width());
            var twice = ExifThumbnails.withThumbnail(once, second);
            var found = ExifThumbnails.find(twice).orElseThrow();
            assertEquals(12, found.width());
            assertEquals(6, found.height());
        }
        assertThrows(IllegalArgumentException.class, () -> ExifThumbnails.withThumbnail(new byte[]{1, 2, 3}, first));
        assertThrows(IllegalArgumentException.class,
                () -> ExifThumbnails.withThumbnail(new byte[]{'I', 'I', 42, 0, 100, 0, 0, 0}, first));
    }

    private static byte[] bigEndianBlock() {
        return new byte[]{'M', 'M', 0, 42, 0, 0, 0, 8, 0, 1, 0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, 1, 0, 0, 0, 0, 0, 0};
    }

    private static byte[] encodeJpeg(BufferedImage image) throws IOException {
        var bytes = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, "jpeg", bytes));
        return bytes.toByteArray();
    }

    @Test
    @DisplayName("thumbnails a file cannot hold, and thumbnails of sequence images, are dropped with a warning")
    void dropped() throws IOException {
        var writer = ImageIO.getImageWritersByFormatName("ico").next();
        assertEquals(0, writer.getNumThumbnailsSupported(null, null, null, null));
        writer.dispose();
        var warnings = new ArrayList<String>();
        var file = write("ico", new IIOImage(gradient(10, 10, 1), List.of(gradient(4, 4, 2)), null), warnings);
        assertEquals(ImageFormat.ICO, ImageFormat.detect(file, file.length).orElseThrow());
        assertEquals(1, warnings.size());

        var animated = ImageIO.getImageWritersByFormatName("webp").next();
        var sequenceWarnings = new ArrayList<String>();
        IIOWriteWarningListener listener = (source, index, warning) -> sequenceWarnings.add(warning);
        animated.addIIOWriteWarningListener(listener);
        try (var output = ImageIO.createImageOutputStream(new ByteArrayOutputStream())) {
            animated.setOutput(output);
            animated.prepareWriteSequence(null);
            animated.writeToSequence(new IIOImage(gradient(10, 10, 1), List.of(gradient(4, 4, 2)), null), null);
            animated.endWriteSequence();
        } finally {
            animated.dispose();
        }
        assertEquals(1, sequenceWarnings.size());
    }
}
