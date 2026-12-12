package com.github.auties00.smalt.image.jxl;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.Chromaticity;
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.image.gainmap.GainMap;
import com.github.auties00.smalt.image.gainmap.GainMapChannel;
import com.github.auties00.smalt.image.gainmap.GainMapMetadata;
import com.github.auties00.smalt.image.jxl.internal.JxlCodestream;
import com.github.auties00.smalt.image.jxl.internal.header.FrameHeader;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Quality;
import com.github.auties00.smalt.testkit.Tolerance;
import com.github.auties00.smalt.testkit.image.Ssimulacra2;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;

import static com.github.auties00.smalt.image.jxl.JxlEncoderTest.DECODERS;
import static com.github.auties00.smalt.image.jxl.JxlEncoderTest.EXACT;
import static com.github.auties00.smalt.image.jxl.JxlEncoderTest.assertSamePixels;
import static com.github.auties00.smalt.image.jxl.JxlEncoderTest.decode;
import static com.github.auties00.smalt.image.jxl.JxlEncoderTest.decode16;
import static com.github.auties00.smalt.image.jxl.JxlEncoderTest.djxl;
import static com.github.auties00.smalt.image.jxl.JxlEncoderTest.djxl16;
import static com.github.auties00.smalt.image.jxl.JxlEncoderTest.graphics;
import static com.github.auties00.smalt.image.jxl.JxlEncoderTest.header;
import static com.github.auties00.smalt.image.jxl.JxlEncoderTest.photo;
import static com.github.auties00.smalt.image.jxl.JxlEncoderTest.read;
import static com.github.auties00.smalt.image.jxl.JxlEncoderTest.scratch;
import static com.github.auties00.smalt.image.jxl.JxlEncoderTest.tight;
import static com.github.auties00.smalt.image.jxl.JxlEncoderTest.withAlpha;
import static com.github.auties00.smalt.image.jxl.JxlEncoderTest.write;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers the optional JPEG XL encoder features: progressive passes, lossy modular frames, lossy alpha, photon
 * noise, splines, patches, coded bit depths, preview frames, layered images and gain maps. Every file is decoded
 * by Smalt and by libjxl's djxl (the oracle comparisons skip when djxl is not on the PATH), and lossy files are
 * scored against their source.
 */
class JxlEncoderFeaturesTest {
    /** Returns the header of the first frame after the preview of a file. */
    static FrameHeader firstFrame(byte[] file) throws MediaException.Malformed, MediaException.LimitExceeded {
        var codestream = JxlCodestream.open(file, MediaLimits.DEFAULT);
        return codestream.scanFrames(16).getFirst().header();
    }

    static byte[] alphaOf(RgbaPicture picture) {
        var out = new byte[picture.width() * picture.height()];
        for (var y = 0; y < picture.height(); y++) {
            for (var x = 0; x < picture.width(); x++) {
                out[y * picture.width() + x] = picture.pixels()[y * picture.stride() + x * 4 + 3];
            }
        }
        return out;
    }

    /** The photograph-like picture with a grainy, smoothly varying alpha channel, like a soft matte. */
    static RgbaPicture softAlpha(int width, int height, long seed) {
        var source = photo(width, height, false, seed);
        var pixels = source.pixels().clone();
        var random = new java.util.Random(seed);
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                var v = 128 + 100 * Math.sin(x / 13.0) * Math.cos(y / 17.0) + random.nextGaussian() * 6;
                pixels[(y * width + x) * 4 + 3] = (byte) Math.max(0, Math.min(255, Math.round(v)));
            }
        }
        return RgbaPicture.of(width, height, width * 4, pixels, true);
    }

    /** Rounds 16-bit samples to a lower bit depth. */
    static int[] coded(Rgba16Picture picture, int bits) {
        var max = (1 << bits) - 1;
        var out = new int[picture.width() * picture.height() * 4];
        for (var y = 0; y < picture.height(); y++) {
            for (var x = 0; x < picture.width() * 4; x++) {
                out[y * picture.width() * 4 + x] = (int) Math.round((picture.pixels()[y * picture.stride() + x]
                        & 0xFFFF) * max / 65535.0);
            }
        }
        return out;
    }

    /** Screen content of repeated glyphs: a few 7x9 shapes stamped in rows on a light ground. */
    static RgbaPicture text(int width, int height) {
        var pixels = new byte[width * height * 4];
        java.util.Arrays.fill(pixels, (byte) 0xF4);
        var random = new java.util.Random(5);
        var glyphs = new boolean[6][63];
        for (var g = 0; g < glyphs.length; g++) {
            for (var i = 0; i < 63; i++) {
                glyphs[g][i] = random.nextInt(3) == 0;
            }
            glyphs[g][31] = true;
            for (var i = 0; i < 9; i++) {
                glyphs[g][i * 7 + 3] = true;
            }
        }
        for (var row = 0; row * 14 + 12 < height; row++) {
            for (var col = 0; col * 10 + 9 < width; col++) {
                var glyph = glyphs[random.nextInt(glyphs.length)];
                for (var y = 0; y < 9; y++) {
                    for (var x = 0; x < 7; x++) {
                        if (glyph[y * 7 + x]) {
                            var o = ((row * 14 + 2 + y) * width + col * 10 + 1 + x) * 4;
                            pixels[o] = 0x10;
                            pixels[o + 1] = 0x18;
                            pixels[o + 2] = 0x30;
                        }
                    }
                }
            }
        }
        for (var i = 3; i < pixels.length; i += 4) {
            pixels[i] = (byte) 255;
        }
        return RgbaPicture.of(width, height, width * 4, pixels, false);
    }

    @Nested
    @DisplayName("progressive coding")
    class Progressive {
        @ParameterizedTest(name = "effort {0}")
        @ValueSource(ints = {1, 3, 5, 7, 9})
        @DisplayName("squeezes lossless frames into three passes that decode exactly in Smalt and djxl")
        void lossless(int effort) throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                MediaException.Malformed, MediaException, InterruptedException {
            var source = photo(300, 260, true, 31);
            var file = JxlEncoder.encode(source, JxlEncoderOptions.lossless().toBuilder().effort(effort)
                    .progressive(true).build());
            assertEquals(3, firstFrame(file).numPasses);
            assertSamePixels("Smalt", source, decode(file));
            assertSamePixels("djxl", source, djxl(file, "progressive-lossless-e" + effort));
        }

        @Test
        @DisplayName("covers several LF groups and odd sizes")
        void largeLossless() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                MediaException, InterruptedException {
            var source = photo(2101, 301, false, 32);
            var file = JxlEncoder.encode(source, JxlEncoderOptions.lossless().toBuilder().effort(3)
                    .progressive(true).build());
            assertSamePixels("Smalt", withAlpha(source), withAlpha(decode(file)));
            assertSamePixels("djxl", withAlpha(source), djxl(file, "progressive-lossless-large"));
        }

        @ParameterizedTest(name = "{0}x{1}")
        @CsvSource({"1, 1", "9, 9", "300, 7", "7, 300", "4100, 8", "3, 5000", "2100, 40", "520, 260"})
        @DisplayName("squeezes every size, leaving out the steps a group cannot hold, in lossless and lossy frames")
        void sizes(int width, int height) throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                MediaException, InterruptedException {
            var source = photo(width, height, true, width * 31L + height);
            var lossless = JxlEncoder.encode(source, JxlEncoderOptions.lossless().toBuilder().effort(3)
                    .progressive(true).build());
            assertSamePixels("Smalt", source, decode(lossless));
            assertSamePixels("djxl", source, djxl(lossless, "progressive-" + width + "x" + height));
            var lossy = JxlEncoder.encode(source, JxlEncoderOptions.ofDistance(1).toBuilder().modular(true)
                    .alphaDistance(1).progressive(true).build());
            var decoded = decode(lossy);
            assertEquals(width, decoded.width());
            DECODERS.assertWithin("djxl lossy", tight(withAlpha(decoded)), tight(djxl(lossy, "modular-" + width
                    + "x" + height)));
        }

        @ParameterizedTest(name = "effort {0}")
        @ValueSource(ints = {3, 7})
        @DisplayName("splits VarDCT coefficients into passes that sum to the single-pass image")
        void varDct(int effort) throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                MediaException.Malformed, MediaException, InterruptedException {
            var source = photo(320, 280, true, 33);
            var options = JxlEncoderOptions.ofDistance(1.5f).toBuilder().effort(effort).build();
            var single = JxlEncoder.encode(source, options);
            var file = JxlEncoder.encode(source, options.toBuilder().progressive(true).build());
            var frame = firstFrame(file);
            assertEquals(3, frame.numPasses);
            assertArrayEquals(new int[]{4, 2}, frame.downsample);
            var decoded = decode(file);
            EXACT.assertWithin("progressive against single pass", tight(decode(single)), tight(decoded));
            DECODERS.assertWithin("djxl", tight(withAlpha(decoded)), tight(djxl(file, "progressive-vardct-e"
                    + effort)));
            assertTrue(file.length < single.length * 1.1, file.length + " bytes against " + single.length);
        }

        @Test
        @DisplayName("lets djxl and Smalt show the first pass at a quarter of the size")
        void firstPass() throws IOException, MediaException.Unsupported, MediaException, InterruptedException {
            Oracle.assume(Oracle.Tool.DJXL);
            var source = photo(256, 192, false, 34);
            var file = JxlEncoder.encode(source, JxlEncoderOptions.ofDistance(1).toBuilder().progressive(true)
                    .build());
            var reduced = (RgbaPicture) JxlDecoder.decode(MediaSource.of(file), ImageDecoderOptions.builder()
                    .minSize(64, 48).build()).picture();
            assertTrue(reduced.width() < 256, "a reduced decode of " + reduced.width() + " pixels");
            var jxl = scratch("progressive-first-pass.jxl");
            var png = scratch("progressive-first-pass.png");
            write(jxl, file);
            Oracle.run(Oracle.Tool.DJXL, Duration.ofMinutes(2), List.of(jxl.toString(), png.toString(),
                    "--downsampling=4", "--quiet"));
            var partial = (RgbaPicture) Images.decode(MediaSource.of(read(png))).picture();
            assertTrue(Quality.psnr(tight(withAlpha(source)), tight(withAlpha(partial))) > 22,
                    "djxl's 4x downsampled pass");
        }
    }

    @Nested
    @DisplayName("lossy modular coding")
    class LossyModular {
        @ParameterizedTest(name = "distance {0} effort {1}")
        @CsvSource({"0.5, 7", "1.0, 3", "1.0, 7", "2.0, 7", "4.0, 5"})
        @DisplayName("decodes alike in Smalt and djxl, at a quality that follows the distance")
        void quality(float distance, int effort) throws IOException, MediaException.Unsupported,
                MediaException.LimitExceeded, MediaException.Malformed, MediaException, InterruptedException {
            var source = photo(256, 200, false, 41);
            var options = JxlEncoderOptions.ofDistance(distance).toBuilder().effort(effort).modular(true).build();
            var file = JxlEncoder.encode(source, options);
            assertTrue(firstFrame(file).encoding == FrameHeader.MODULAR);
            var decoded = decode(file);
            DECODERS.assertWithin("djxl", tight(withAlpha(decoded)), tight(djxl(file, "modular-" + distance + "-"
                    + effort)));
            var score = Ssimulacra2.score(source, decoded);
            var minimum = distance <= 0.5f ? 80 : distance <= 1 ? 70 : distance <= 2 ? 60 : 40;
            assertTrue(score >= minimum, "SSIMULACRA 2 of " + score);
            var lossless = JxlEncoder.encode(source, JxlEncoderOptions.lossless().toBuilder().effort(effort).build());
            assertTrue(file.length < lossless.length / 2, file.length + " bytes against " + lossless.length);
        }

        @Test
        @DisplayName("scores close to cjxl -m 1 at the same distance and size")
        void againstCjxl() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded, MediaException,
                InterruptedException {
            Oracle.assume(Oracle.Tool.CJXL);
            var source = graphics(320, 240);
            var file = JxlEncoder.encode(source, JxlEncoderOptions.ofDistance(1).toBuilder().modular(true).build());
            var png = scratch("modular-cjxl-src.png");
            write(png, Images.encode(source, ImageFormat.PNG));
            var reference = scratch("modular-cjxl.jxl");
            Oracle.run(Oracle.Tool.CJXL, Duration.ofMinutes(2), List.of(png.toString(), reference.toString(), "-m",
                    "1", "-d", "1", "--quiet"));
            var cjxl = read(reference);
            var ours = Ssimulacra2.score(source, decode(file));
            var theirs = Ssimulacra2.score(source, decode(cjxl));
            assertTrue(ours >= theirs - 3, "SSIMULACRA 2 " + ours + " against cjxl's " + theirs);
            assertTrue(file.length <= cjxl.length * 1.3, file.length + " bytes against cjxl's " + cjxl.length);
        }

        @Test
        @DisplayName("combines with progressive passes and lossless alpha")
        void progressiveAlpha() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                MediaException, InterruptedException {
            var source = photo(300, 220, true, 42);
            var file = JxlEncoder.encode(source, JxlEncoderOptions.ofDistance(1).toBuilder().modular(true)
                    .progressive(true).build());
            var decoded = decode(file);
            EXACT.assertWithin("alpha", alphaOf(source), alphaOf(decoded));
            DECODERS.assertWithin("djxl", tight(withAlpha(decoded)), tight(djxl(file, "modular-progressive")));
        }
    }

    @Nested
    @DisplayName("lossy alpha")
    class LossyAlpha {
        @ParameterizedTest(name = "{0} distance {1}")
        @CsvSource({"vardct, 1.0", "vardct, 3.0", "modular, 1.0", "lossless, 2.0", "progressive, 1.0"})
        @DisplayName("quantizes the alpha channel within its distance, alike in Smalt and djxl")
        void alpha(String mode, float alphaDistance) throws IOException, MediaException.Unsupported,
                MediaException.LimitExceeded, MediaException, InterruptedException {
            var source = softAlpha(260, 230, 51);
            var builder = switch (mode) {
                case "lossless" -> JxlEncoderOptions.lossless().toBuilder();
                case "modular" -> JxlEncoderOptions.defaults().toBuilder().modular(true);
                case "progressive" -> JxlEncoderOptions.defaults().toBuilder().progressive(true);
                default -> JxlEncoderOptions.defaults().toBuilder();
            };
            var exactAlpha = JxlEncoder.encode(source, builder.build());
            var file = JxlEncoder.encode(source, builder.alphaDistance(alphaDistance).build());
            assertTrue(file.length < exactAlpha.length, file.length + " bytes against " + exactAlpha.length);
            var decoded = decode(file);
            var psnr = Quality.psnr(alphaOf(source), alphaOf(decoded));
            assertTrue(psnr > (alphaDistance <= 1 ? 38 : 32), "alpha PSNR " + psnr);
            if (mode.equals("lossless")) {
                var color = tight(withAlpha(source));
                var got = tight(decoded);
                for (var i = 0; i < color.length; i += 4) {
                    assertEquals(color[i], got[i], "lossless color sample " + i);
                }
            }
            DECODERS.assertWithin("djxl", tight(withAlpha(decoded)), tight(djxl(file, "alpha-" + mode + "-"
                    + alphaDistance)));
        }
    }

    @Nested
    @DisplayName("photon noise")
    class Noise {
        @ParameterizedTest(name = "{0} ISO {1}")
        @CsvSource({"vardct, 400", "vardct, 3200", "modular, 1600"})
        @DisplayName("adds the decoder-generated grain that djxl renders alike")
        void noise(String mode, float iso) throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                MediaException.Malformed, MediaException, InterruptedException {
            var source = photo(200, 150, false, 61);
            var options = JxlEncoderOptions.ofDistance(2).toBuilder().modular(mode.equals("modular"));
            var clean = JxlEncoder.encode(source, options.build());
            var file = JxlEncoder.encode(source, options.photonNoiseIso(iso).build());
            assertTrue((firstFrame(file).flags & FrameHeader.FLAG_NOISE) != 0);
            assertTrue(file.length - clean.length < 100, "noise cost " + (file.length - clean.length) + " bytes");
            var decoded = decode(file);
            var plain = decode(clean);
            assertFalse(java.util.Arrays.equals(tight(plain), tight(decoded)), "no grain was added");
            DECODERS.assertWithin("djxl", tight(withAlpha(decoded)), tight(djxl(file, "noise-" + mode + "-" + iso)));
        }

        @Test
        @DisplayName("is ignored by lossless coding")
        void lossless() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded, MediaException,
                InterruptedException {
            var source = photo(64, 64, false, 62);
            var file = JxlEncoder.encode(source, JxlEncoderOptions.lossless().toBuilder().photonNoiseIso(800)
                    .build());
            assertSamePixels("lossless", withAlpha(source), withAlpha(decode(file)));
        }
    }

    @Nested
    @DisplayName("splines")
    class SplineTests {
        static final List<JxlSpline> STROKES = List.of(
                JxlSpline.constant(List.of(new JxlSpline.Point(10, 20), new JxlSpline.Point(80, 60),
                        new JxlSpline.Point(150, 30)), 0.0f, 0.4f, 0.4f, 1.5f),
                JxlSpline.constant(List.of(new JxlSpline.Point(30, 100), new JxlSpline.Point(170, 120)), 0.01f,
                        -0.3f, -0.2f, 2.5f));

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"vardct", "modular"})
        @DisplayName("are drawn on the image by Smalt as by djxl")
        void drawn(String mode) throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                MediaException, MediaException.Malformed, InterruptedException {
            var source = photo(192, 144, false, 71);
            var options = JxlEncoderOptions.ofDistance(1).toBuilder().modular(mode.equals("modular"));
            var plain = decode(JxlEncoder.encode(source, options.build()));
            var file = JxlEncoder.encode(source, options.splines(STROKES).build());
            assertTrue((firstFrame(file).flags & FrameHeader.FLAG_SPLINES) != 0);
            var decoded = decode(file);
            var spline = tight(decoded);
            var base = tight(plain);
            // The first stroke brightens the pixels on its path.
            var brightest = 0;
            for (var i = 1; i < spline.length; i += 4) {
                brightest = Math.max(brightest, (spline[i] & 0xFF) - (base[i] & 0xFF));
            }
            assertTrue(brightest > 8, "the spline brightens the image by " + brightest + " at most");
            DECODERS.assertWithin("djxl", tight(withAlpha(decoded)), tight(djxl(file, "splines-" + mode)));
        }

        @Test
        @DisplayName("of an image that has them are subtracted, so the image decodes back")
        void subtracted() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded, MediaException,
                InterruptedException {
            var source = photo(192, 144, false, 72);
            var drawn = decode(JxlEncoder.encode(source, JxlEncoderOptions.ofDistance(0.3f).toBuilder()
                    .splines(STROKES).build()));
            var file = JxlEncoder.encode(drawn, JxlEncoderOptions.ofDistance(1).toBuilder().splines(STROKES).build());
            var psnr = Quality.psnr(tight(withAlpha(drawn)), tight(withAlpha(decode(file))));
            assertTrue(psnr > 36, "PSNR " + psnr);
        }

        @Test
        @DisplayName("are rejected by lossless coding and by invalid control points")
        void rejected() {
            var options = JxlEncoderOptions.lossless().toBuilder().splines(STROKES).build();
            assertThrows(IllegalArgumentException.class, () -> JxlEncoder.encode(photo(64, 64, false, 1), options));
            assertThrows(IllegalArgumentException.class, () -> JxlSpline.constant(List.of(new JxlSpline.Point(1,
                    1), new JxlSpline.Point(1, 1)), 0, 0, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> JxlSpline.constant(List.of(new JxlSpline.Point(-1,
                    1)), 0, 0, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> new JxlAnimationEncoder(8, 8,
                    JxlEncoderOptions.defaults().toBuilder().splines(STROKES).build()));
        }
    }

    @Nested
    @DisplayName("patches")
    class PatchTests {
        @ParameterizedTest(name = "effort {0}")
        @ValueSource(ints = {2, 7})
        @DisplayName("code repeated glyphs once in a lossless file that stays exact")
        void lossless(int effort) throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                MediaException.Malformed, MediaException, InterruptedException {
            var source = text(400, 300);
            var options = JxlEncoderOptions.lossless().toBuilder().effort(effort);
            var without = JxlEncoder.encode(source, options.build());
            var file = JxlEncoder.encode(source, options.patches(true).build());
            var frame = firstFrame(file);
            assertEquals(FrameHeader.REFERENCE_ONLY, frame.frameType);
            assertSamePixels("Smalt", withAlpha(source), withAlpha(decode(file)));
            assertSamePixels("djxl", withAlpha(source), djxl(file, "patches-lossless-e" + effort));
            assertTrue(file.length < without.length, file.length + " bytes against " + without.length);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"vardct", "modular"})
        @DisplayName("copy repeated glyphs onto a lossy image, alike in Smalt and djxl")
        void lossy(String mode) throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                MediaException, InterruptedException {
            var source = text(400, 300);
            var options = JxlEncoderOptions.ofDistance(1).toBuilder().modular(mode.equals("modular"));
            var without = JxlEncoder.encode(source, options.build());
            var file = JxlEncoder.encode(source, options.patches(true).build());
            var decoded = decode(file);
            var psnr = Quality.psnr(tight(withAlpha(source)), tight(withAlpha(decoded)));
            var before = Quality.psnr(tight(withAlpha(source)), tight(withAlpha(decode(without))));
            assertTrue(psnr > before - 1, "PSNR " + psnr + " against " + before + " without patches");
            assertTrue(file.length < without.length, file.length + " bytes against " + without.length);
            DECODERS.assertWithin("djxl", tight(withAlpha(decoded)), tight(djxl(file, "patches-" + mode)));
        }

        @Test
        @DisplayName("are left out of an image without repeated pieces")
        void none() throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.Malformed,
                MediaException.CapacityExceeded {
            var source = photo(128, 96, false, 81);
            var file = JxlEncoder.encode(source, JxlEncoderOptions.lossless().toBuilder().patches(true).build());
            assertEquals(FrameHeader.REGULAR, firstFrame(file).frameType);
            assertArrayEquals(JxlEncoder.encode(source, JxlEncoderOptions.lossless()), file);
        }
    }

    @Nested
    @DisplayName("coded bit depths")
    class BitDepths {
        static Rgba16Picture deep(int width, int height, int bits) {
            var pixels = new short[width * height * 4];
            var max = (1 << bits) - 1;
            var random = new java.util.Random(bits);
            for (var i = 0; i < pixels.length; i++) {
                var v = i % 4 == 3 ? max : random.nextInt(max + 1);
                pixels[i] = (short) Math.round(v * 65535.0 / max);
            }
            return Rgba16Picture.of(width, height, width * 4, pixels, true);
        }

        @ParameterizedTest(name = "{0} bits")
        @ValueSource(ints = {10, 12})
        @DisplayName("keep the samples of content of that depth, in Smalt and djxl")
        void lossless(int bits) throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                MediaException.Malformed, MediaException, InterruptedException {
            var source = deep(97, 61, bits);
            var file = JxlEncoder.encode(source, JxlEncoderOptions.lossless().toBuilder().bitDepth(bits).build());
            assertEquals(bits, header(file).bitDepth().bitsPerSample());
            // The coded samples are exact; the decoders scale them to 16 bits with their own float rounding.
            EXACT.assertWithin("Smalt", coded(source, bits), coded(decode16(file), bits));
            EXACT.assertWithin("djxl", coded(source, bits), coded(djxl16(file, "depth-" + bits), bits));
            var sixteen = JxlEncoder.encode(source, JxlEncoderOptions.lossless());
            assertTrue(file.length < sixteen.length, file.length + " bytes against " + sixteen.length);
        }

        @ParameterizedTest(name = "{0} bits")
        @ValueSource(ints = {10, 12})
        @DisplayName("are recorded by lossy coding")
        void lossy(int bits) throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                MediaException.Malformed, MediaException, InterruptedException {
            var source = deep(64, 64, bits);
            var file = JxlEncoder.encode(source, JxlEncoderOptions.defaults().toBuilder().bitDepth(bits).build());
            assertEquals(bits, header(file).bitDepth().bitsPerSample());
            Tolerance.psnr(30).assertWithin("djxl", djxl16(file, "depth-lossy-" + bits),
                    decode16(file));
        }

        @Test
        @DisplayName("round 8-bit samples to a lower depth and reject floating-point pictures")
        void rounding() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded, MediaException,
                InterruptedException {
            var source = photo(40, 30, false, 91);
            var file = JxlEncoder.encode(source, JxlEncoderOptions.lossless().toBuilder().bitDepth(4).build());
            var decoded = tight(decode(file));
            var expected = tight(withAlpha(source));
            for (var i = 0; i < expected.length; i++) {
                var v = expected[i] & 0xFF;
                var four = (v * 15 * 2 + 255) / (2 * 255);
                assertEquals(Math.round(four * 255 / 15.0f), decoded[i] & 0xFF, "sample " + i);
            }
            assertThrows(IllegalArgumentException.class, () -> JxlEncoderOptions.lossless().toBuilder().bitDepth(17)
                    .build());
        }
    }

    @Nested
    @DisplayName("previews")
    class Previews {
        @ParameterizedTest(name = "lossless {0}")
        @ValueSource(booleans = {true, false})
        @DisplayName("are written as a preview frame before the image")
        void preview(boolean lossless) throws IOException, MediaException.Unsupported, MediaException,
                InterruptedException {
            var source = photo(320, 240, true, 101);
            var small = photo(80, 60, false, 102);
            var options = (lossless ? JxlEncoderOptions.lossless() : JxlEncoderOptions.defaults()).toBuilder()
                    .preview(small).build();
            var file = JxlEncoder.encode(source, options);
            assertEquals(80, header(file).previewWidth());
            var preview = (RgbaPicture) JxlDecoder.decodePreview(MediaSource.of(file)).orElseThrow().picture();
            assertEquals(80, preview.width());
            var image = decode(file);
            if (lossless) {
                assertSamePixels("preview", withAlpha(small), preview);
                assertSamePixels("image", source, image);
                assertSamePixels("djxl", source, djxl(file, "preview-lossless"));
            } else {
                assertTrue(Quality.psnr(tight(withAlpha(small)), tight(preview)) > 30, "preview PSNR");
                DECODERS.assertWithin("djxl", tight(withAlpha(image)), tight(djxl(file, "preview-lossy")));
            }
        }

        @Test
        @DisplayName("are rejected when larger than 4096 pixels or with other channels")
        void rejected() {
            assertThrows(IllegalArgumentException.class, () -> JxlEncoderOptions.defaults().toBuilder()
                    .preview(photo(4097, 1, false, 1)).build());
            var gray = JxlEncoderTest.gray(16, 16);
            var options = JxlEncoderOptions.lossless().toBuilder().preview(photo(8, 8, false, 1)).build();
            assertThrows(IllegalArgumentException.class, () -> JxlEncoder.encode(gray, options));
        }
    }

    @Nested
    @DisplayName("layered images")
    class Layers {
        @ParameterizedTest(name = "lossless {0}")
        @ValueSource(booleans = {true, false})
        @DisplayName("composite their layers in Smalt as in djxl")
        void composite(boolean lossless) throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                MediaException, InterruptedException {
            var background = photo(200, 150, true, 111);
            var opaque = background.pixels().clone();
            for (var i = 3; i < opaque.length; i += 4) {
                opaque[i] = (byte) 255;
            }
            var base = RgbaPicture.of(200, 150, 800, opaque, true);
            var top = photo(90, 70, true, 112);
            var corner = photo(50, 40, true, 113);
            var layers = List.of(JxlLayer.of(base, 0, 0, JxlBlendMode.REPLACE),
                    new JxlLayer(top, 40, 30, JxlBlendMode.BLEND, "top"),
                    JxlLayer.of(corner, -20, 120, JxlBlendMode.REPLACE));
            var options = lossless ? JxlEncoderOptions.lossless() : JxlEncoderOptions.ofDistance(1);
            var file = JxlEncoder.encodeLayers(200, 150, layers, options);
            var decoded = decode(file);
            assertEquals(200, decoded.width());
            DECODERS.assertWithin("djxl", tight(withAlpha(decoded)), tight(djxl(file, "layers-" + lossless)));
            if (lossless) {
                var d = tight(decoded);
                var b = tight(base);
                var c = tight(corner);
                // Outside the layers the base shows; under the replaced corner its samples.
                assertEquals(b[(10 * 200 + 10) * 4], d[(10 * 200 + 10) * 4]);
                assertEquals(c[(5 * 50 + 30) * 4], d[((120 + 5) * 200 + 10) * 4]);
                // Under the blended layer, the over operator of its alpha.
                var t = tight(top);
                var ti = (10 * 90 + 10) * 4;
                var a = (t[ti + 3] & 0xFF) / 255.0;
                var expected = (t[ti] & 0xFF) * a + (b[(40 * 200 + 50) * 4] & 0xFF) * (1 - a);
                assertEquals(expected, d[(40 * 200 + 50) * 4] & 0xFF, 1.0);
            }
        }

        @Test
        @DisplayName("reject alpha blending without alpha and mismatched layers")
        void rejected() {
            var opaque = photo(20, 20, false, 1);
            assertThrows(IllegalArgumentException.class, () -> JxlEncoder.encodeLayers(20, 20,
                    List.of(JxlLayer.of(opaque, 0, 0, JxlBlendMode.BLEND)), JxlEncoderOptions.lossless()));
            assertThrows(IllegalArgumentException.class, () -> JxlEncoder.encodeLayers(20, 20,
                    List.of(JxlLayer.of(opaque, 0, 0, JxlBlendMode.REPLACE),
                            JxlLayer.of(photo(20, 20, true, 2), 0, 0, JxlBlendMode.REPLACE)),
                    JxlEncoderOptions.lossless()));
            assertThrows(IllegalArgumentException.class, () -> JxlEncoder.encodeLayers(20, 20, List.of(),
                    JxlEncoderOptions.lossless()));
        }
    }

    @Nested
    @DisplayName("gain maps")
    class GainMaps {
        static final ColorProfile P3 = ColorProfile.rgb(new Chromaticity(0.680, 0.320), new Chromaticity(0.265,
                0.690), new Chromaticity(0.150, 0.060), new Chromaticity(0.3127, 0.329), 2.2);

        @ParameterizedTest(name = "alternate profile {0}")
        @ValueSource(booleans = {true, false})
        @DisplayName("are written in a jhgm box that decodes back")
        void roundTrip(boolean profile) throws IOException, MediaException.Unsupported, MediaException,
                InterruptedException {
            var source = photo(160, 120, false, 121);
            var image = JxlEncoderTest.gray(40, 30);
            var metadata = GainMapMetadata.of(0, 2.0, new GainMapChannel(0, 2.0, 1, 1.0 / 64, 1.0 / 64));
            var gainMap = new GainMap(metadata, image);
            if (profile) {
                gainMap = gainMap.withAlternateProfile(java.util.Optional.of(P3));
            }
            var file = JxlEncoder.encode(source, gainMap, JxlEncoderOptions.defaults(), JxlEncoderOptions.lossless());
            var decoded = JxlDecoder.decodeGainMap(MediaSource.of(file)).orElseThrow();
            assertEquals(0, decoded.version());
            assertArrayEquals(metadata.toByteArray(), decoded.metadata());
            assertEquals(metadata, decoded.toGainMap().metadata());
            if (profile) {
                assertArrayEquals(P3.toByteArray(), decoded.alternateIcc().orElseThrow());
            } else {
                assertTrue(decoded.alternateIcc().isEmpty());
            }
            assertSamePixels("gain map", withAlpha(image), withAlpha((RgbaPicture) decoded.image().picture()));
            DECODERS.assertWithin("djxl", tight(withAlpha(decode(file))), tight(djxl(file, "gainmap-" + profile)));
        }
    }

    @Test
    @DisplayName("options reject invalid feature settings")
    void options() {
        var builder = JxlEncoderOptions.defaults().toBuilder();
        assertThrows(IllegalArgumentException.class, () -> builder.alphaDistance(-1).build());
        assertThrows(IllegalArgumentException.class, () -> JxlEncoderOptions.defaults().toBuilder()
                .alphaDistance(26).build());
        assertThrows(IllegalArgumentException.class, () -> JxlEncoderOptions.defaults().toBuilder()
                .photonNoiseIso(Float.NaN).build());
        var options = JxlEncoderOptions.defaults().toBuilder().progressive(true).modular(true).alphaDistance(1)
                .photonNoiseIso(100).patches(true).bitDepth(10).build();
        assertEquals(options, options.toBuilder().build());
        assertEquals(options.hashCode(), options.toBuilder().build().hashCode());
        assertNotEquals(options, JxlEncoderOptions.defaults());
    }
}
