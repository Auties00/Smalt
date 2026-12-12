package com.github.auties00.smalt.image.webp;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the reduced-size decoding of still WebP images against libwebp's {@code use_scaling}:
 * every image of the libwebp corpus that {@code libwebp_tests.md5} lists, decoded with several
 * hints, must equal {@code dwebp -scale} at the size the hint gives, byte for byte.
 */
@DisplayName("WebP reduced-size decoding")
class WebpScaledDecodeTest {
    static Stream<String> stills() throws Exception {
        var stills = new java.util.ArrayList<String>();
        for (var name : WebpConformanceTest.pamListed().toList()) {
            var info = WebpDecoder.probe(MediaSource.of(LibwebpTestData.read(name)));
            if (!info.animated() && info.frameCount() == 1 && info.width() > 2 && info.height() > 2) {
                stills.add(name);
            }
        }
        return stills.stream();
    }

    /** Returns the size the javadoc of {@link WebpDecoder#decode(MediaSource, ImageDecoderOptions)} gives. */
    private static int[] expectedSize(int width, int height, int minWidth, int minHeight) {
        if ((long) minWidth * height >= (long) minHeight * width) {
            return new int[]{minWidth, (int) Math.ceil((double) height * minWidth / width)};
        }
        return new int[]{(int) Math.ceil((double) width * minHeight / height), minHeight};
    }

    private static byte[] dwebpScaled(byte[] file, String name, int width, int height) throws IOException {
        Oracle.assume(Oracle.Tool.DWEBP);
        var input = WebpTestSupport.scratch("scale-" + WebpTestSupport.SCRATCH_COUNTER.incrementAndGet() + ".webp",
                file);
        var output = WebpTestSupport.scratchPath("scale-" + WebpTestSupport.SCRATCH_COUNTER.incrementAndGet()
                + ".pam");
        Oracle.run(Oracle.Tool.DWEBP, Duration.ofMinutes(2), List.of(input.toString(), "-scale",
                Integer.toString(width), Integer.toString(height), "-pam", "-o", output.toString()));
        return WebpTestSupport.pamPixels(WebpTestSupport.readFile(output));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stills")
    @DisplayName("equals dwebp -scale for hints by width, by height, on both axes and to a few pixels")
    void matchesDwebp(String name) throws IOException, MediaException, InterruptedException {
        var file = LibwebpTestData.read(name);
        var info = WebpDecoder.probe(MediaSource.of(file));
        var width = info.width();
        var height = info.height();
        int[][] hints = {
                {width / 2, 0},
                {0, Math.max(1, height / 3)},
                {Math.max(1, width * 2 / 3), Math.max(1, height / 5)},
                {Math.max(1, width / 7), Math.max(1, height * 3 / 4)},
                {1, 1}
        };
        for (var hint : hints) {
            var size = expectedSize(width, height, hint[0], hint[1]);
            if (size[0] >= width || size[1] >= height) {
                continue;
            }
            var options = ImageDecoderOptions.builder().minSize(hint[0], hint[1]).build();
            var decoded = WebpDecoder.decode(MediaSource.of(file), options);
            var picture = assertInstanceOf(RgbaPicture.class, decoded.picture(), name);
            var what = name + " hint " + hint[0] + "x" + hint[1];
            assertEquals(size[0], picture.width(), what + " width");
            assertEquals(size[1], picture.height(), what + " height");
            assertEquals(width, decoded.sourceWidth(), what + " source width");
            assertArrayEquals(dwebpScaled(file, name, size[0], size[1]), WebpTestSupport.tightRgba(picture), what);
        }
    }

    @Test
    @DisplayName("a hint the image does not exceed in both dimensions decodes at full size")
    void fullSizeWhenNoReductionFits() throws IOException, MediaException, InterruptedException {
        var file = LibwebpTestData.read("test.webp");
        var info = WebpDecoder.probe(MediaSource.of(file));
        var full = WebpDecoder.decode(MediaSource.of(file));
        for (var hint : new int[][]{{info.width(), 0}, {0, info.height()}, {info.width() + 5, 1}}) {
            var decoded = WebpDecoder.decode(MediaSource.of(file),
                    ImageDecoderOptions.builder().minSize(hint[0], hint[1]).build());
            var picture = assertInstanceOf(YuvPicture.class, decoded.picture());
            assertEquals(info.width(), picture.width());
            assertArrayEquals(((YuvPicture) full.picture()).y(), picture.y());
        }
    }

    @Test
    @DisplayName("a lossy image reports alpha exactly when it has an ALPH chunk")
    void alphaFlags() throws IOException, MediaException, InterruptedException {
        var alpha = WebpDecoder.decode(MediaSource.of(LibwebpTestData.read("lossy_alpha1.webp")),
                ImageDecoderOptions.builder().minSize(40, 0).build());
        assertTrue(alpha.picture().hasAlpha());
        var opaque = WebpDecoder.decode(MediaSource.of(LibwebpTestData.read("test.webp")),
                ImageDecoderOptions.builder().minSize(100, 0).build());
        assertFalse(opaque.picture().hasAlpha());
        assertEquals(100, opaque.picture().width());
    }

    @Test
    @DisplayName("an animation ignores the hint")
    void animationIgnoresHint() throws IOException, MediaException.CapacityExceeded, MediaException.Unsupported,
            MediaException, InterruptedException {
        var encoder = new WebpAnimationEncoder(64, 48);
        for (var i = 0; i < 2; i++) {
            var frame = RgbaPicture.allocate(64, 48, false);
            java.util.Arrays.fill(frame.pixels(), (byte) (40 + i * 100));
            encoder.addFrame(frame, 100);
        }
        var file = encoder.finish();
        var full = WebpDecoder.decode(MediaSource.of(file));
        var hinted = WebpDecoder.decode(MediaSource.of(file), ImageDecoderOptions.builder().minSize(4, 4).build());
        assertEquals(full.picture().width(), hinted.picture().width());
        assertArrayEquals(((RgbaPicture) full.picture()).pixels(), ((RgbaPicture) hinted.picture()).pixels());
    }
}
