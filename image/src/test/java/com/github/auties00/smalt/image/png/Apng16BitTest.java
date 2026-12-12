package com.github.auties00.smalt.image.png;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AnimationFrame;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.image.RasterTesting;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * Covers 16-bit APNG: decoding with {@link ImageDecoderOptions#highBitDepth()} against ffmpeg's
 * compositing decoder at 16 bits, the exact 16-bit {@code OVER} equation, and the encoder's 16-bit
 * output read back by ffmpeg and by the decoder.
 */
@DisplayName("16-bit APNG")
class Apng16BitTest {
    private static final ImageDecoderOptions WIDE = ImageDecoderOptions.builder().highBitDepth(true).build();

    /** Returns the frames of a reader as little-endian 16-bit RGBA samples, checking they are 16-bit. */
    private static List<byte[]> wideFrames(AnimationReader reader) throws IOException, MediaException,
            InterruptedException {
        var frames = new ArrayList<byte[]>();
        for (var frame = reader.read(); frame != null; frame = reader.read()) {
            var picture = assertInstanceOf(Rgba16Picture.class, frame.picture());
            frames.add(littleEndian(picture));
        }
        return frames;
    }

    private static byte[] littleEndian(Rgba16Picture picture) {
        var width = picture.width();
        var out = new byte[width * picture.height() * 8];
        for (var y = 0; y < picture.height(); y++) {
            for (var i = 0; i < width * 4; i++) {
                var value = picture.pixels()[y * picture.stride() + i];
                out[(y * width * 4 + i) * 2] = (byte) value;
                out[(y * width * 4 + i) * 2 + 1] = (byte) (value >> 8);
            }
        }
        return out;
    }

    static Stream<Arguments> variants() {
        // ya16be is left out: ffmpeg's encoder blends its frames with APNG_BLEND_OP_OVER, which ffmpeg's decoder
        // rejects at 16 bits ("Blending with pixel format ya16be is not implemented"); overEquation covers it
        var alpha = "format=rgba,geq=r='r(X,Y)':g='g(X,Y)':b='b(X,Y)':a='mod(X*3+Y*5+N*40,256)'";
        return Stream.of(
                Arguments.of("rgba64be", alpha + ",format=rgba64be", "mixed"),
                Arguments.of("rgb48be", "format=rgb48be", "paeth"),
                Arguments.of("gray16be", "format=gray16be", "up"));
    }

    @ParameterizedTest(name = "{0} pred={2}")
    @MethodSource("variants")
    @DisplayName("16-bit frames equal ffmpeg's 16-bit decode, frame by frame")
    void matchesFfmpeg(String name, String filter, String pred) throws IOException, MediaException,
            MediaException.CapacityExceeded, InterruptedException {
        var file = Fixtures.ffmpeg("apng", List.of("-f", "lavfi", "-i", "testsrc2=size=68x46:rate=10:duration=1.5"),
                List.of("-vf", "format=rgb24,crop=67:45:0:0," + filter, "-pred", pred, "-plays", "0", "-f", "apng"));
        var data = Fixtures.read(file);
        var expected = RasterTesting.ffmpegFrames(file, "rgba64le");
        try (var reader = PngDecoder.openAnimation(MediaSource.of(data), WIDE)) {
            var frames = wideFrames(reader);
            var frameSize = 67 * 45 * 8;
            assertEquals(expected.length / frameSize, frames.size(), "frame count");
            assertEquals(15, frames.size());
            for (var i = 0; i < frames.size(); i++) {
                assertArrayEquals(Arrays.copyOfRange(expected, i * frameSize, (i + 1) * frameSize), frames.get(i),
                        name + " frame " + i);
            }
        }
        try (var narrow = PngDecoder.openAnimation(MediaSource.of(data));
             var wide = PngDecoder.openAnimation(MediaSource.of(data), WIDE)) {
            for (var frame = narrow.read(); frame != null; frame = narrow.read()) {
                var reduced = ImageOps.toEightBit((Rgba16Picture) wide.read().picture());
                assertArrayEquals(RasterTesting.tight(frame.picture()), RasterTesting.tight(reduced),
                        name + ": the 16-bit frame reduces to the 8-bit frame");
            }
        }
    }

    @Test
    @DisplayName("an 8-bit APNG keeps 8-bit frames with the 16-bit option")
    void eightBitStaysEightBit() throws IOException, MediaException, InterruptedException {
        var data = PngFiles.create().ihdr(2, 2, 8, 6, 0).actl(1, 0).fctl(0, 2, 2, 0, 0, 1, 10, 0, 0)
                .idat(PngFiles.zlib(PngFiles.unfiltered(new byte[16], 8))).iend().bytes();
        try (var reader = PngDecoder.openAnimation(MediaSource.of(data), WIDE)) {
            assertInstanceOf(RgbaPicture.class, reader.read().picture());
        }
    }

    private static byte[] solid16(int width, int height, int r, int g, int b, int a) {
        var row = new byte[width * 8];
        for (var x = 0; x < width; x++) {
            int[] samples = {r, g, b, a};
            for (var c = 0; c < 4; c++) {
                row[x * 8 + c * 2] = (byte) (samples[c] >> 8);
                row[x * 8 + c * 2 + 1] = (byte) samples[c];
            }
        }
        var rows = new byte[row.length * height];
        for (var y = 0; y < height; y++) {
            System.arraycopy(row, 0, rows, y * row.length, row.length);
        }
        return PngFiles.zlib(PngFiles.unfiltered(rows, row.length));
    }

    /** Rounds {@code numerator / denominator} to the nearest integer, halves up. */
    private static int round(BigInteger numerator, BigInteger denominator) {
        return new BigDecimal(numerator).divide(new BigDecimal(denominator), 0, RoundingMode.HALF_UP).intValueExact();
    }

    @Test
    @DisplayName("OVER at 16 bits is the PNG compositing equation rounded to the nearest integer")
    void overEquation() throws IOException, MediaException, InterruptedException {
        int[] canvas = {51234, 1000, 65535, 23456};
        int[] source = {300, 60000, 12345, 40000};
        var data = PngFiles.create().ihdr(3, 3, 16, 6, 0).actl(2, 0)
                .fctl(0, 3, 3, 0, 0, 1, 10, 0, 0)
                .idat(solid16(3, 3, canvas[0], canvas[1], canvas[2], canvas[3]))
                .fctl(1, 1, 1, 1, 1, 1, 10, 0, 1).fdat(2, solid16(1, 1, source[0], source[1], source[2], source[3]))
                .iend().bytes();
        try (var reader = PngDecoder.openAnimation(MediaSource.of(data), WIDE)) {
            reader.read();
            var picture = (Rgba16Picture) reader.read().picture();
            // PNG 3rd edition 13.16 with straight alpha: a = sa + da (1 - sa),
            // c = (sc sa + dc da (1 - sa)) / a, in units of m = 65535
            var m = BigInteger.valueOf(65535);
            var sa = BigInteger.valueOf(source[3]);
            var da = BigInteger.valueOf(canvas[3]);
            var weight = sa.multiply(m).add(da.multiply(m.subtract(sa)));
            var at = picture.stride() + 4;
            for (var c = 0; c < 3; c++) {
                var sum = BigInteger.valueOf(source[c]).multiply(sa).multiply(m)
                        .add(BigInteger.valueOf(canvas[c]).multiply(da).multiply(m.subtract(sa)));
                assertEquals(round(sum, weight), picture.pixels()[at + c] & 0xFFFF, "channel " + c);
            }
            assertEquals(round(weight, m), picture.pixels()[at + 3] & 0xFFFF, "alpha");
            assertEquals(canvas[0], picture.pixels()[0] & 0xFFFF, "outside the frame");
        }
    }

    private static Rgba16Picture gradient(int width, int height, int seed, boolean alpha) {
        var picture = Rgba16Picture.allocate(width, height, alpha);
        var pixels = picture.pixels();
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                var i = (y * width + x) * 4;
                pixels[i] = (short) (x * 997 + y * 13 + seed * 4099);
                pixels[i + 1] = (short) (y * 1531 + seed * 77);
                pixels[i + 2] = (short) ((x ^ y) * 2111 + seed);
                pixels[i + 3] = (short) (alpha ? 1 + ((x + y + seed) * 3001) % 65535 : 65535);
            }
        }
        if (seed > 0) {
            // the second half of every later frame repeats the first frame, so the frames are coded as rectangles
            var first = gradient(width, height, 0, alpha).pixels();
            System.arraycopy(first, 0, pixels, 0, width * 4 * (height / 2));
        }
        return picture;
    }

    @ParameterizedTest(name = "alpha={0}")
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @DisplayName("the encoder writes 16-bit frames that ffmpeg and the decoder read back exactly")
    void encoderRoundTrip(boolean alpha) throws IOException, MediaException.CapacityExceeded,
            MediaException.Unsupported, MediaException, InterruptedException {
        var width = 37;
        var height = 23;
        var encoder = new ApngEncoder(width, height);
        var frames = new ArrayList<Rgba16Picture>();
        for (var i = 0; i < 4; i++) {
            var frame = gradient(width, height, i, alpha);
            frames.add(frame);
            encoder.addFrame(frame, 1, 10);
        }
        var png = encoder.finish();
        assertEquals(16, png[24], "IHDR bit depth");
        assertEquals(alpha ? 6 : 2, png[25], "IHDR color type");
        try (var reader = PngDecoder.openAnimation(MediaSource.of(png), WIDE)) {
            var decoded = wideFrames(reader);
            assertEquals(frames.size(), decoded.size());
            for (var i = 0; i < frames.size(); i++) {
                assertArrayEquals(littleEndian(frames.get(i)), decoded.get(i), "Smalt frame " + i);
            }
        }
        Oracle.assume(Oracle.Tool.FFMPEG);
        var expected = RasterTesting.ffmpegFrames(RasterTesting.write("apng16-" + alpha + ".png", png), "rgba64le");
        var frameSize = width * height * 8;
        assertEquals(frames.size(), expected.length / frameSize);
        for (var i = 0; i < frames.size(); i++) {
            assertArrayEquals(littleEndian(frames.get(i)), Arrays.copyOfRange(expected, i * frameSize,
                    (i + 1) * frameSize), "ffmpeg frame " + i);
        }
    }

    @Test
    @DisplayName("an animation writer keeps the 16 bits of Rgba16Picture frames")
    void writerKeepsSixteenBits() throws IOException, MediaException.CapacityExceeded, MediaException.Unsupported,
            MediaException, InterruptedException {
        var sink = MediaSink.memory();
        try (var writer = ApngEncoder.openAnimationWriter(16, 8, ApngEncoderOptions.defaults(), sink)) {
            writer.write(new AnimationFrame(gradient(16, 8, 0, true), 0, 100_000));
            writer.write(new AnimationFrame(gradient(16, 8, 1, true), 100_000, 100_000));
            writer.finish();
        }
        try (var reader = PngDecoder.openAnimation(MediaSource.of(sink.toByteArray()), WIDE)) {
            assertArrayEquals(littleEndian(gradient(16, 8, 0, true)), wideFrames(reader).getFirst());
        }
    }

    @Test
    @DisplayName("16-bit frames whose samples are all 8-bit samples widened are written at 8 bits")
    void narrowSixteenBitFramesStayEightBit() throws MediaException.CapacityExceeded, MediaException.Unsupported {
        var encoder = new ApngEncoder(8, 8);
        for (var i = 0; i < 2; i++) {
            var narrow = RgbaPicture.allocate(8, 8, false);
            Arrays.fill(narrow.pixels(), (byte) (17 * (i + 3)));
            encoder.addFrame(ImageOps.toRgba16(narrow), 1, 10);
        }
        var png = encoder.finish();
        assertEquals(8, png[24], "IHDR bit depth");
    }
}
