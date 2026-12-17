package com.github.auties00.smalt.desktop.imageio;

import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.io.MediaSink;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.InterruptedIOException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("ImageIO reader after an interrupt")
class ImageIoInterruptTest {
    private static final int IMAGES = 4;

    @AfterEach
    void clear() {
        Thread.interrupted();
    }

    private static byte[] file(ImageFormat format) throws Exception {
        var sink = MediaSink.memory();
        if (format == ImageFormat.WEBP) {
            try (var writer = Images.openAnimationWriter(format, 32, 24, sink)) {
                for (var index = 0; index < IMAGES; index++) {
                    writer.write(picture(index), 100_000);
                }
                writer.finish();
            }
        } else {
            try (var writer = Images.openPageWriter(format, sink)) {
                for (var index = 0; index < IMAGES; index++) {
                    writer.write(picture(index));
                }
                writer.finish();
            }
        }
        return sink.toByteArray();
    }

    private static RgbaPicture picture(int index) {
        var picture = RgbaPicture.allocate(32, 24, false);
        for (var i = 0; i < picture.pixels().length; i++) {
            picture.pixels()[i] = (byte) (i % 4 == 3 ? 255 : i * (index + 3));
        }
        return picture;
    }

    private static int[] argb(BufferedImage image) {
        return image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = ImageFormat.class, names = {"WEBP", "TIFF"})
    @DisplayName("an interrupted read throws InterruptedIOException with the status set, and the next read goes on")
    void interrupted(ImageFormat format) throws Exception {
        var file = file(format);
        var expected = new int[IMAGES][];
        var reader = new SmaltImageReader(new SmaltImageReaderSpi());
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(file))) {
            reader.setInput(input);
            for (var index = 0; index < IMAGES; index++) {
                expected[index] = argb(reader.read(index));
            }
        } finally {
            reader.dispose();
        }
        var interrupted = new SmaltImageReader(new SmaltImageReaderSpi());
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(file))) {
            interrupted.setInput(input);
            assertArrayEquals(expected[0], argb(interrupted.read(0)));
            Thread.currentThread().interrupt();
            assertThrows(InterruptedIOException.class, () -> interrupted.read(2));
            assertTrue(Thread.interrupted(), "the interrupt status is set again");
            assertArrayEquals(expected[0], argb(interrupted.read(0)), "the image read before the interrupt");
            Thread.currentThread().interrupt();
            assertThrows(InterruptedIOException.class, () -> interrupted.read(2));
            assertTrue(Thread.interrupted(), "the interrupt status is set again");
            assertArrayEquals(expected[2], argb(interrupted.read(2)));
            assertArrayEquals(expected[1], argb(interrupted.read(1)));
        } finally {
            interrupted.dispose();
        }
    }
}
