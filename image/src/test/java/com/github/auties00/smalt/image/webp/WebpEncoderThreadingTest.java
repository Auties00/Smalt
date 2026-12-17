package com.github.auties00.smalt.image.webp;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.RgbaPicture;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/**
 * Holds the lossy encoder to one output however its work is split over the shared helper threads.
 *
 * <p>A lossy encode with alpha runs the alpha plane beside the color, the analysis in bands, the token loop in a
 * wavefront and the alpha encoder's match search speculatively, each on as many helpers as are free at the time; the
 * file must not depend on that. The picture is the it module's soak workload (1280x720, alpha 200 to 255, quality 75),
 * for which the soak once reported a different file in one round (it.md item 4, not reproduced).
 */
@DisplayName("WebP encoder threading")
class WebpEncoderThreadingTest {
    private static final WebpEncoderOptions OPTIONS = WebpEncoderOptions.builder().quality(75).build();

    /**
     * {@return the soak workload's picture: gradients with noise, alpha from 200 to 255}
     */
    private static RgbaPicture picture() {
        var width = 1280;
        var height = 720;
        var random = new Random(42);
        var picture = RgbaPicture.allocate(width, height, true);
        var pixels = picture.pixels();
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                var at = (y * width + x) * 4;
                pixels[at] = (byte) (x * 255 / width + random.nextInt(16));
                pixels[at + 1] = (byte) (y * 255 / height);
                pixels[at + 2] = (byte) ((x ^ y) & 0xFF);
                pixels[at + 3] = (byte) (200 + random.nextInt(56));
            }
        }
        return picture;
    }

    @Test
    @DisplayName("writes cwebp's bytes for the soak picture")
    void cwebp() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        var picture = picture();
        WebpEncoderModesTest.assertSameAsCwebp("soak", WebpEncoderModesTest.png("threading-soak", picture), picture,
                "-q 75", OPTIONS);
    }

    @Test
    @DisplayName("writes the same file while other encodes compete for the helper threads")
    void concurrent() throws Exception {
        var picture = picture();
        var expected = WebpEncoder.encode(picture, OPTIONS);
        var threads = 4;
        var rounds = 3;
        try (var executor = Executors.newFixedThreadPool(threads)) {
            var tasks = new ArrayList<Callable<byte[]>>();
            for (var i = 0; i < threads * rounds; i++) {
                tasks.add(() -> WebpEncoder.encode(picture(), OPTIONS));
            }
            var index = 0;
            for (var result : executor.invokeAll(tasks)) {
                assertArrayEquals(expected, result.get(), "encode " + index++);
            }
        }
    }
}
