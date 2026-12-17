package com.github.auties00.smalt.property;

import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.testkit.io.TimedInterrupts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.HashMap;
import java.util.Map;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Holds the still image decoders to the interrupt contract: {@link Images#decode(byte[])} checks the interrupt status
 * at every unit of work of a large image (a row, a band of rows, a tile or a group), throws
 * {@link InterruptedException} with the status clear, leaves its input untouched, and decodes the same picture when it
 * is called again.
 */
@DisplayName("interrupt contract of the still image decoders")
class ImageInterruptContractTest {
    /**
     * The size of the test image, large enough for several units of work in every format.
     */
    private static final int WIDTH = 1024;
    private static final int HEIGHT = 768;

    /**
     * The fewest unit checks a decode of the test image makes, so that an interrupt is answered within a fraction of
     * the image.
     */
    private static final int FEWEST_CHECKS = 2;

    /**
     * The most interrupt points tried per format.
     */
    private static final int MOST_POINTS = 40;

    private static final Map<ImageFormat, byte[]> FILES = new HashMap<>();

    @AfterEach
    void disarm() {
        ParallelBands.disarm();
        Thread.interrupted();
    }

    private static synchronized byte[] file(ImageFormat format) throws Exception {
        var file = FILES.get(format);
        if (file == null) {
            var picture = Streams.picture(WIDTH, HEIGHT, 3, 11);
            var options = ImageEncoderOptions.defaults();
            file = Images.encode(format == ImageFormat.ICO ? Streams.picture(256, 256, 3, 11) : picture, format, options);
            FILES.put(format, file);
        }
        return file;
    }

    private static long checksum(Picture picture) {
        var crc = new CRC32();
        switch (picture) {
            case YuvPicture yuv -> {
                for (var row = 0; row < yuv.height(); row++) {
                    crc.update(yuv.y(), row * yuv.yStride(), yuv.width());
                }
                if (yuv.chromaFormat().hasChroma()) {
                    for (var row = 0; row < yuv.chromaHeight(); row++) {
                        crc.update(yuv.u(), row * yuv.uvStride(), yuv.chromaWidth());
                        crc.update(yuv.v(), row * yuv.uvStride(), yuv.chromaWidth());
                    }
                }
            }
            case Yuv16Picture yuv -> {
                for (var sample : yuv.y()) {
                    crc.update(sample);
                    crc.update(sample >> 8);
                }
            }
            case RgbaPicture rgba -> {
                for (var row = 0; row < rgba.height(); row++) {
                    crc.update(rgba.pixels(), row * rgba.stride(), rgba.width() * 4);
                }
            }
            case Rgba16Picture rgba -> {
                for (var sample : rgba.pixels()) {
                    crc.update(sample);
                    crc.update(sample >> 8);
                }
            }
            default -> crc.update(picture.getClass().getName().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return crc.getValue() * 31 + picture.width() * 7L + picture.height();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ImageFormat.class)
    @DisplayName("an interrupted decode throws within a unit of work and a new decode gives the same picture")
    void interrupted(ImageFormat format) throws Exception {
        if (!Images.isEncodable(format) || !Images.isDecodable(format)) {
            return;
        }
        var file = file(format);
        var copy = file.clone();
        ParallelBands.interruptAt(Integer.MAX_VALUE);
        long expected;
        int checks;
        try {
            expected = checksum(Images.decode(file).picture());
        } finally {
            checks = Integer.MAX_VALUE - ParallelBands.disarm();
        }
        // an icon is small; a HEIC image below the size that makes a grid is one coded picture, which the HEVC
        // decoder decodes as one unit of work
        if (format != ImageFormat.ICO && format != ImageFormat.HEIC) {
            assertTrue(checks >= FEWEST_CHECKS, format + " checks the interrupt status " + checks + " times");
        }
        var count = Math.min(checks, MOST_POINTS);
        var interrupted = 0;
        for (var index = 0; index < count; index++) {
            var point = 1 + (int) ((long) index * checks / count);
            ParallelBands.interruptAt(point);
            try {
                // the helpers of the pool take some units, so the calling thread may check fewer times than counted
                assertEquals(expected, checksum(Images.decode(file).picture()), format + " completed at check " + point);
            } catch (InterruptedException expectedInterrupt) {
                interrupted++;
                assertFalse(Thread.currentThread().isInterrupted());
            } finally {
                ParallelBands.disarm();
            }
            assertEquals(expected, checksum(Images.decode(file).picture()), format + " after check " + point);
        }
        assertTrue(interrupted >= Math.min(count, 2), format + " threw at " + interrupted + " of " + count + " checks");
        assertArrayEquals(copy, file, "the input is untouched");
        Thread.currentThread().interrupt();
        assertThrows(InterruptedException.class, () -> Images.decode(file));
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ImageFormat.class)
    @DisplayName("a decode answers the interrupt of another thread")
    void anotherThread(ImageFormat format) throws Exception {
        if (!Images.isEncodable(format) || !Images.isDecodable(format)) {
            return;
        }
        var file = file(format);
        var calls = new TimedInterrupts(format + " decoder", 47, 24, false);
        calls.measure().call(() -> Images.decode(file));
        var expected = checksum(calls.measure().call(() -> Images.decode(file)).picture());
        for (var round = 0; round < 12; round++) {
            assertEquals(expected, checksum(calls.interrupt().call(() -> Images.decode(file)).picture()));
        }
        assertTrue(calls.answered() > 0, format + " never answered");
        calls.report();
    }
}
