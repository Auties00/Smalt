package com.github.auties00.smalt.image.jpeg;

import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.exif.ExifData;
import com.github.auties00.smalt.image.exif.ExifReader;
import com.github.auties00.smalt.image.exif.ExifValue;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.ops.Region;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.MediaSink;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the lossless JPEG transforms: byte identity with libjpeg-turbo's {@code jpegtran} (when it
 * is on {@code PATH}) over every transform, crop (with crop extension and its flags), wipe, trim,
 * grayscale, progressive, arithmetic, Huffman, copy and restart switch and a range of subsamplings,
 * sizes and source codings; algebraic identities of the transforms; the EXIF orientation and thumbnail
 * handling of {@link JpegTransforms#autoOrient}; and robustness against hostile input. The drop switch
 * and the coefficient-level checks of the extensions are in {@link JpegTransformEditsTest}.
 */
class JpegTransformsTest {
    private static Path scratch;

    private static synchronized Path scratch() throws IOException {
        if (scratch == null) {
            scratch = createScratch();
        }
        return scratch;
    }

    private static Path createScratch() throws IOException {
        return Files.createTempDirectory("smalt-jpegtran");
    }

    private static Optional<Path> tool(String name) {
        return Oracle.find(name);
    }

    static byte[] run(String name, List<String> arguments, byte[] input) throws IOException {
        var executable = tool(name);
        Oracle.assume(name);
        try {
            var in = Files.createTempFile(scratch(), "in", ".bin");
            var out = Files.createTempFile(scratch(), "out", ".bin");
            Files.write(in, input);
            var command = new ArrayList<String>();
            command.add(executable.get().toString());
            var drops = new ArrayList<Path>();
            for (var argument : arguments) {
                if (argument.startsWith("drop:") || argument.endsWith(".jpg")) {
                    var drop = Files.createTempFile(scratch(), "drop", ".jpg");
                    Files.write(drop, JpegtranSwitches.dropImage(argument));
                    drops.add(drop);
                    command.add(drop.toString());
                } else {
                    command.add(argument);
                }
            }
            command.add("-outfile");
            command.add(out.toString());
            command.add(in.toString());
            var process = new ProcessBuilder(command).redirectErrorStream(true).start();
            var log = process.getInputStream().readAllBytes();
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new AssertionError(name + " timed out");
            }
            if (process.exitValue() != 0) {
                throw new ToolFailure(name + " failed: " + new String(log));
            }
            var result = Files.readAllBytes(out);
            Files.delete(in);
            Files.delete(out);
            for (var drop : drops) {
                Files.delete(drop);
            }
            return result;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    static final class ToolFailure extends IOException {
        ToolFailure(String message) {
            super(message);
        }
    }

    static RgbaPicture picture(int width, int height, int seed) {
        var random = new Random(seed);
        var picture = RgbaPicture.allocate(width, height, false);
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                var i = (y * width + x) * 4;
                // texture plus noise, so refinement scans and long runs both occur
                picture.pixels()[i] = (byte) (128 + 90 * Math.sin(x * 0.11 + seed) + random.nextInt(24));
                picture.pixels()[i + 1] = (byte) (128 + 90 * Math.cos(y * 0.07) + random.nextInt(24));
                picture.pixels()[i + 2] = (byte) ((x * 3 + y * 2) + random.nextInt(24));
                picture.pixels()[i + 3] = (byte) 255;
            }
        }
        return picture;
    }

    static byte[] encode(int width, int height, ChromaFormat format, int restart) throws MediaException.Unsupported,
            MediaException.CapacityExceeded, InterruptedException {
        return encode(width, height, format, restart, 88);
    }

    static byte[] encode(int width, int height, ChromaFormat format, int restart, int quality)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        var options = JpegEncoderOptions.ofQuality(quality).toBuilder().chromaFormat(format).optimizeHuffman(false)
                .restartInterval(restart).build();
        return JpegEncoder.encode(picture(width, height, width * 31 + height), options);
    }

    private static byte[] ppm(int width, int height) {
        var picture = picture(width, height, 7);
        var rgb = new byte[width * height * 3];
        for (var i = 0; i < width * height; i++) {
            System.arraycopy(picture.pixels(), i * 4, rgb, i * 3, 3);
        }
        var header = ("P6\n" + width + " " + height + "\n255\n").getBytes();
        var out = new byte[header.length + rgb.length];
        System.arraycopy(header, 0, out, 0, header.length);
        System.arraycopy(rgb, 0, out, header.length, rgb.length);
        return out;
    }

    // cjpeg -precision 12 outputs of tools/testdata/jpeg12/make-vectors.sh
    private static final List<String> TWELVE_BIT = List.of("33x65-yuv422-progressive-arithmetic.jpg",
            "227x149-yuv411-baseline.jpg", "227x149-yuv420-arithmetic-rst3.jpg", "227x149-rgb-progressive.jpg",
            "33x65-monochrome-baseline.jpg", "64x48-yuv444-baseline-q100.jpg", "64x48-yuv420-progressive-q100.jpg");

    static byte[] twelveBit(String name) throws IOException {
        try (var input = JpegTransformsTest.class.getResourceAsStream("cjpeg12/" + name)) {
            return input.readAllBytes();
        }
    }

    private static Map<String, byte[]> sources() throws IOException, MediaException, InterruptedException {
        var sources = new LinkedHashMap<String, byte[]>();
        sources.put("testorig", JpegTestVectors.testorig());
        sources.put("testimgari", JpegTestVectors.testimgari());
        sources.put("testprog", JpegTestVectors.ijgTestprog());
        sources.put("420 61x47", encode(61, 47, ChromaFormat.YUV420, 0));
        sources.put("422 75x33 restart", encode(75, 33, ChromaFormat.YUV422, 5));
        sources.put("444 41x29", encode(41, 29, ChromaFormat.YUV444, 0));
        sources.put("gray 53x37", encode(53, 37, ChromaFormat.MONOCHROME, 0));
        sources.put("420 64x48", encode(64, 48, ChromaFormat.YUV420, 0));
        sources.put("exif first", withExif(encode(50, 34, ChromaFormat.YUV420, 0), 6, true));
        sources.put("12-bit testorig12", JpegTestVectors.testorig12());
        for (var name : TWELVE_BIT) {
            sources.put("12-bit " + name, twelveBit(name));
        }
        if (tool("cjpeg").isPresent()) {
            var image = ppm(45, 39);
            sources.put("cjpeg rgb", run("cjpeg", List.of("-rgb"), image));
            sources.put("cjpeg 411", run("cjpeg", List.of("-sample", "4x1,1x1,1x1"), image));
            sources.put("cjpeg 1x2", run("cjpeg", List.of("-sample", "1x2,1x1,1x1"), image));
            sources.put("cjpeg 2x1 chroma", run("cjpeg", List.of("-sample", "2x2,2x1,1x2"), image));
            sources.put("cjpeg q100", run("cjpeg", List.of("-quality", "100", "-sample", "1x1"), image));
            sources.put("cjpeg comment icc", withSegments(run("cjpeg", List.of("-optimize"), image)));
        }
        return sources;
    }

    private static final List<List<String>> SWITCHES = List.of(
            List.of(),
            List.of("-optimize"),
            List.of("-progressive"),
            List.of("-rotate", "90"),
            List.of("-rotate", "180"),
            List.of("-rotate", "270"),
            List.of("-flip", "horizontal"),
            List.of("-flip", "vertical"),
            List.of("-transpose"),
            List.of("-transverse"),
            List.of("-rotate", "90", "-trim"),
            List.of("-rotate", "180", "-trim"),
            List.of("-rotate", "270", "-trim"),
            List.of("-flip", "horizontal", "-trim"),
            List.of("-flip", "vertical", "-trim"),
            List.of("-transverse", "-trim"),
            List.of("-crop", "20x18+9+5"),
            List.of("-crop", "20x18+9+5", "-rotate", "90"),
            List.of("-crop", "17x13+16+16", "-flip", "horizontal"),
            List.of("-crop", "11x11+3+0", "-flip", "horizontal"),
            List.of("-crop", "21x19+1+17", "-transverse", "-trim"),
            List.of("-grayscale"),
            List.of("-grayscale", "-rotate", "270", "-progressive"),
            List.of("-rotate", "90", "-progressive"),
            List.of("-transpose", "-optimize", "-restart", "3B"),
            List.of("-flip", "vertical", "-progressive", "-restart", "2B"),
            List.of("-copy", "all", "-rotate", "90"),
            List.of("-copy", "all", "-crop", "20x18+9+5"),
            List.of("-copy", "none"),
            List.of("-copy", "icc", "-flip", "horizontal"),
            List.of("-perfect", "-rotate", "180"),
            List.of("-arithmetic"),
            List.of("-arithmetic", "-progressive"),
            List.of("-arithmetic", "-rotate", "90", "-restart", "2"),
            List.of("-arithmetic", "-grayscale", "-restart", "3B"),
            List.of("-arithmetic", "-progressive", "-transverse", "-trim", "-restart", "1"),
            List.of("-restart", "1"),
            List.of("-restart", "2", "-progressive"),
            List.of("-restart", "1", "-grayscale", "-progressive", "-optimize"),
            List.of("-restart", "3", "-crop", "20x18+9+5", "-transverse"),
            List.of("-restart", "65535"),
            List.of("-restart", "2", "-restart", "5B"),
            List.of("-restart", "5B", "-restart", "2"),
            List.of("-restart", "5B", "-restart", "0"),
            List.of("-restart", "2", "-restart", "0B"),
            List.of("-crop", "300x200+16+8"),
            List.of("-crop", "300fx200+16+8"),
            List.of("-crop", "300rx200+40+8"),
            List.of("-crop", "300rx20+40+3"),
            List.of("-crop", "300fx20f+33+3"),
            List.of("-crop", "20x240+9+24"),
            List.of("-crop", "20rx240+9+24"),
            List.of("-crop", "20fx240+9+24"),
            List.of("-crop", "20fx18f+9+5"),
            List.of("-crop", "20x18f+9+5"),
            List.of("-crop", "20fx18+9+5", "-rotate", "270"),
            List.of("-crop", "21x19f+1+17", "-transverse", "-trim"),
            List.of("-crop", "300x200+16+8", "-rotate", "90"),
            List.of("-crop", "300x200+120+8"),
            List.of("-crop", "300rx200+40+8", "-progressive", "-arithmetic"),
            List.of("-crop", "300fx200+16+8", "-grayscale", "-copy", "all"),
            List.of("-wipe", "20x18+9+5"),
            List.of("-wipe", "20fx18+9+5"),
            List.of("-wipe", "17fx13+0+16"),
            List.of("-wipe", "20rx18+9+5"),
            List.of("-wipe", "20fx18+9+5", "-grayscale", "-progressive"),
            List.of("-wipe", "20x18+9+5", "-arithmetic", "-restart", "1"),
            List.of("-wipe", "20x18+9+5", "-rotate", "90"),
            List.of("-wipe", "20x18+9+5", "-crop", "8x8+0+0"),
            List.of("-wipe", "300x18+9+5")
    );

    // switches whose geometry depends on the image size: reflections that need the full height and an
    // edge, flat wipes against one edge, multi-period reflections and one-pixel extensions
    private static List<List<String>> sized(int width, int height) {
        return List.of(
                List.of("-wipe", "16rx" + height + "+0+0"),
                List.of("-wipe", (width - 24) + "rx" + height + "+24+0"),
                List.of("-wipe", (width - 9) + "rx" + height + "+9+0", "-grayscale"),
                List.of("-wipe", "8rx" + (height - 8) + "+0+8"),
                List.of("-wipe", "16fx" + height + "+0+0"),
                List.of("-wipe", (width - 16) + "fx8+16+0"),
                List.of("-wipe", width + "fx" + height + "+0+0"),
                List.of("-crop", (width + 40) + "rx" + height + "+40+0"),
                List.of("-crop", (3 * width) + "rx" + (height + 8) + "+" + width + "+8"),
                List.of("-crop", (2 * width + 8) + "fx" + (height + 16) + "+" + width + "+16"),
                List.of("-crop", width + "x" + height + "+0+0"),
                List.of("-crop", (width + 1) + "x" + height + "+1+0"),
                List.of("-crop", (width + 1) + "fx" + (height + 1) + "+0+1", "-progressive"));
    }

    static Stream<Arguments> pairs() throws IOException, MediaException, InterruptedException {
        var list = new ArrayList<Arguments>();
        for (var entry : sources().entrySet()) {
            var info = JpegDecoder.probe(MediaSource.of(entry.getValue()));
            var switchLists = new ArrayList<>(SWITCHES);
            switchLists.addAll(sized(info.width(), info.height()));
            for (var switches : switchLists) {
                list.add(Arguments.of(entry.getKey() + " " + String.join(" ", switches), entry.getValue(), switches));
            }
        }
        return list.stream();
    }

    static JpegTransformOptions options(List<String> switches) throws IOException {
        return JpegtranSwitches.options(switches);
    }

    static Stream<Arguments> recordedTwelveBit() throws IOException {
        var list = new ArrayList<Arguments>();
        try (var input = JpegTransformsTest.class.getResourceAsStream("jpegtran12-md5.csv")) {
            for (var line : new String(input.readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII).split("\n")) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                var fields = line.strip().split(";");
                list.add(Arguments.of(fields[0] + " " + fields[1], fields[0], List.of(fields[1].split(" ")), fields[2]));
            }
        }
        return list.stream();
    }

    @Nested
    @DisplayName("12-bit sources against recorded jpegtran output")
    class RecordedTwelveBit {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.smalt.image.jpeg.JpegTransformsTest#recordedTwelveBit")
        @DisplayName("writes the bytes libjpeg-turbo 3.1.3 jpegtran wrote")
        void identical(String name, String file, List<String> switches, String md5) throws IOException, MediaException,
                InterruptedException {
            var source = twelveBit(file);
            if (md5.equals("fails")) {
                if (JpegTransformEditsTest.jpegtranCannotDrop(source, switches)) {
                    return;
                }
                var thrown = assertThrows(Exception.class,
                        () -> JpegTransforms.transform(MediaSource.of(source), options(switches)));
                assertTrue(thrown instanceof MediaException || thrown instanceof IllegalArgumentException, thrown.toString());
                return;
            }
            var actual = JpegTransforms.transform(MediaSource.of(source), options(switches));
            assertEquals(md5, JpegTestSupport.md5(actual));
            var coefficients = new com.github.auties00.smalt.image.jpeg.internal.JpegReader(actual, 0, actual.length,
                    com.github.auties00.smalt.MediaLimits.DEFAULT).decodeCoefficients();
            assertEquals(12, coefficients.frame().precision());
        }

        @Test
        @DisplayName("four quarter turns give back the source's coefficients")
        void fourTurns() throws IOException, MediaException, InterruptedException {
            var source = twelveBit("64x48-yuv444-baseline-q100.jpg");
            var turned = source;
            for (var i = 0; i < 4; i++) {
                turned = JpegTransforms.rotate(MediaSource.of(turned), 90);
            }
            var a = new com.github.auties00.smalt.image.jpeg.internal.JpegReader(source, 0, source.length,
                    com.github.auties00.smalt.MediaLimits.DEFAULT).decodeCoefficients();
            var b = new com.github.auties00.smalt.image.jpeg.internal.JpegReader(turned, 0, turned.length,
                    com.github.auties00.smalt.MediaLimits.DEFAULT).decodeCoefficients();
            for (var c = 0; c < 3; c++) {
                assertArrayEquals(a.coefficients(c), b.coefficients(c));
                assertArrayEquals(a.quantization(c), b.quantization(c));
            }
        }
    }

    @Nested
    @DisplayName("against jpegtran")
    class Jpegtran {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.smalt.image.jpeg.JpegTransformsTest#pairs")
        @DisplayName("writes the same bytes as jpegtran")
        void identical(String name, byte[] source, List<String> switches) throws IOException, MediaException,
                InterruptedException {
            byte[] expected;
            try {
                expected = run("jpegtran", switches, source);
            } catch (ToolFailure failure) {
                // a crop that does not fit the transformed image is an argument error, anything else a media error
                var thrown = assertThrows(Exception.class,
                        () -> JpegTransforms.transform(MediaSource.of(source), options(switches)));
                assertTrue(thrown instanceof MediaException || thrown instanceof IllegalArgumentException, thrown.toString());
                return;
            }
            var actual = JpegTransforms.transform(MediaSource.of(source), options(switches));
            if (!Arrays.equals(expected, actual)) {
                var at = Arrays.mismatch(expected, actual);
                throw new AssertionError(name + ": " + actual.length + " bytes instead of " + expected.length
                        + ", first difference at " + at);
            }
        }
    }

    @Nested
    @DisplayName("transform algebra")
    class Algebra {
        @Test
        @DisplayName("four quarter turns of a perfect image give back the original coefficients")
        void fourTurns() throws IOException, MediaException, InterruptedException {
            var source = encode(64, 48, ChromaFormat.YUV420, 0);
            var options = JpegTransformOptions.jpegtran().toBuilder().transform(Orientation.ROTATE_90).build();
            var rotated = source;
            for (var i = 0; i < 4; i++) {
                rotated = JpegTransforms.transform(MediaSource.of(rotated), options);
            }
            var identity = JpegTransforms.transform(MediaSource.of(source), JpegTransformOptions.jpegtran());
            assertArrayEquals(identity, rotated);
        }

        @Test
        @DisplayName("two flips, two transposes and two half turns cancel out")
        void involutions() throws IOException, MediaException, InterruptedException {
            var source = encode(48, 64, ChromaFormat.YUV422, 0);
            var identity = JpegTransforms.transform(MediaSource.of(source), JpegTransformOptions.jpegtran());
            for (var transform : List.of(Orientation.FLIP_HORIZONTAL, Orientation.FLIP_VERTICAL,
                    Orientation.TRANSPOSE, Orientation.TRANSVERSE, Orientation.ROTATE_180)) {
                var options = JpegTransformOptions.jpegtran().toBuilder().transform(transform).build();
                var twice = JpegTransforms.transform(MediaSource.of(JpegTransforms.transform(MediaSource.of(source), options)), options);
                assertArrayEquals(identity, twice, transform.name());
            }
        }

        @Test
        @DisplayName("progressive and sequential codings of the same coefficients decode identically")
        void codings() throws IOException, MediaException, InterruptedException {
            var source = encode(61, 47, ChromaFormat.YUV420, 0);
            var progressive = JpegTransforms.progressive(MediaSource.of(source));
            var baseline = JpegTransforms.sequential(MediaSource.of(progressive));
            var direct = JpegTransforms.sequential(MediaSource.of(source));
            assertArrayEquals(direct, baseline);
            assertTrue(direct.length < source.length, "optimized tables shrink a standard-table file");
            var decodedSource = (YuvPicture) JpegDecoder.decode(MediaSource.of(source), ImageDecoderOptions.defaults()).picture();
            var decodedProgressive = (YuvPicture) JpegDecoder.decode(MediaSource.of(progressive), ImageDecoderOptions.defaults()).picture();
            assertArrayEquals(JpegTestSupport.planar(decodedSource), JpegTestSupport.planar(decodedProgressive));
        }

        @Test
        @DisplayName("rotation swaps the dimensions and trimming drops the partial MCU")
        void dimensions() throws IOException, MediaException, InterruptedException {
            var source = encode(61, 47, ChromaFormat.YUV420, 0);
            var rotated = JpegTransforms.rotate(MediaSource.of(source), 90);
            var info = JpegDecoder.probe(MediaSource.of(rotated));
            assertEquals(32, info.width());
            assertEquals(61, info.height());
            var untrimmed = JpegTransforms.transform(MediaSource.of(source),
                    JpegTransformOptions.of(Orientation.ROTATE_90).toBuilder().trim(false).build());
            var full = JpegDecoder.probe(MediaSource.of(untrimmed));
            assertEquals(47, full.width());
            assertEquals(61, full.height());
            assertThrows(MediaException.Unsupported.class, () -> JpegTransforms.transform(MediaSource.of(source),
                    JpegTransformOptions.of(Orientation.ROTATE_90).toBuilder().perfect(true).build()));
        }

        @Test
        @DisplayName("a crop outside the image or a grayscale conversion of RGB is rejected")
        void rejects() throws IOException, MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
            var source = encode(32, 32, ChromaFormat.YUV420, 0);
            assertThrows(IllegalArgumentException.class, () -> JpegTransforms.crop(MediaSource.of(source), new Region(30, 0, 8, 8)));
            assertThrows(IllegalArgumentException.class, () -> new Region(-1, 0, 8, 8));
            assertThrows(IllegalArgumentException.class, () -> JpegTransforms.rotate(MediaSource.of(source), 45));
            Oracle.assume(Oracle.Tool.CJPEG);
            var rgb = run("cjpeg", List.of("-rgb"), ppm(16, 16));
            assertThrows(MediaException.Unsupported.class, () -> JpegTransforms.grayscale(MediaSource.of(rgb)));
        }
    }

    @Nested
    @DisplayName("EXIF handling")
    class Exif {
        @Test
        @DisplayName("auto-orientation rotates the image and its thumbnail and resets the orientation")
        void autoOrient() throws IOException, MediaException, InterruptedException {
            var source = withExif(encode(64, 48, ChromaFormat.YUV420, 0), 6, true);
            var upright = JpegTransforms.autoOrient(MediaSource.of(source));
            var info = JpegDecoder.probe(MediaSource.of(upright));
            assertEquals(48, info.width());
            assertEquals(64, info.height());
            var exif = exifBlock(upright);
            assertEquals(Orientation.NORMAL, ExifReader.orientation(exif));
            var thumbnail = ExifReader.parse(exif).thumbnail().orElseThrow();
            var thumbnailInfo = JpegDecoder.probe(MediaSource.of(thumbnail));
            assertEquals(16, thumbnailInfo.width());
            assertEquals(24, thumbnailInfo.height());
            assertEquals(Orientation.NORMAL, JpegDecoder.probe(MediaSource.of(upright)).orientation());
            if (tool("jpegtran").isPresent()) {
                var expected = run("jpegtran", List.of("-copy", "all", "-rotate", "90", "-trim", "-optimize"), source);
                assertArrayEquals(withoutApp1(expected), withoutApp1(upright));
            }
        }

        @Test
        @DisplayName("an image already upright is only re-encoded")
        void alreadyUpright() throws IOException, MediaException, InterruptedException {
            var source = withExif(encode(40, 24, ChromaFormat.YUV444, 0), 1, false);
            var upright = JpegTransforms.autoOrient(MediaSource.of(source));
            var info = JpegDecoder.probe(MediaSource.of(upright));
            assertEquals(40, info.width());
            assertEquals(24, info.height());
            assertArrayEquals(exifBlock(source), exifBlock(upright));
        }

        @Test
        @DisplayName("a rotation keeps the EXIF segment and records the new size in it")
        void imageSize() throws IOException, MediaException, InterruptedException {
            var source = withExif(encode(64, 48, ChromaFormat.YUV420, 0), 1, false);
            var rotated = JpegTransforms.rotate(MediaSource.of(source), 270);
            var exif = ExifReader.parse(exifBlock(rotated));
            var width = (ExifValue.Integers) exif.get(ExifData.Directory.EXIF, 0xA002).orElseThrow();
            var height = (ExifValue.Integers) exif.get(ExifData.Directory.EXIF, 0xA003).orElseThrow();
            assertEquals(48L, width.get(0));
            assertEquals(64L, height.get(0));
            assertEquals(ExifValue.Type.LONG, width.type());
        }
    }

    @Nested
    @DisplayName("robustness")
    class Robustness {
        @Test
        @DisplayName("mutated files fail only with media exceptions, promptly")
        void mutations() throws IOException, MediaException, InterruptedException {
            var base = encode(40, 30, ChromaFormat.YUV420, 2);
            var progressive = JpegTransforms.progressive(MediaSource.of(base));
            var random = new Random(29);
            assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
                for (var round = 0; round < 400; round++) {
                    var data = (round % 2 == 0 ? base : progressive).clone();
                    var flips = 1 + random.nextInt(8);
                    for (var i = 0; i < flips; i++) {
                        data[random.nextInt(data.length)] = (byte) random.nextInt(256);
                    }
                    if (random.nextInt(4) == 0) {
                        data = Arrays.copyOf(data, random.nextInt(data.length));
                    }
                    var transform = Orientation.values()[random.nextInt(Orientation.values().length)];
                    var options = JpegTransformOptions.of(transform).toBuilder().progressive(random.nextBoolean())
                            .build();
                    try {
                        JpegTransforms.transform(MediaSource.of(data), options);
                    } catch (MediaException expected) {
                        // hostile input is reported as a media exception
                    }
                }
            });
        }

        @Test
        @DisplayName("non-JPEG input is rejected as malformed")
        void garbage() {
            assertThrows(MediaException.class, () -> JpegTransforms.transform(MediaSource.of(new byte[0]), JpegTransformOptions.defaults()));
            assertThrows(MediaException.class, () -> JpegTransforms.rotate(MediaSource.of("not a jpeg".getBytes()), 90));
            assertFalse(JpegTransformOptions.defaults().equals(JpegTransformOptions.jpegtran()));
            assertEquals(JpegTransformOptions.defaults(), JpegTransformOptions.builder().build());
        }
    }

    private static byte[] tiff(int orientation, int width, int height, byte[] thumbnail) {
        var buffer = ByteBuffer.allocate(512 + (thumbnail == null ? 0 : thumbnail.length)).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8);
        // IFD0 at 8: orientation, Exif pointer; next IFD (thumbnail) after the Exif directory
        var exifOffset = 8 + 2 + 2 * 12 + 4;
        var ifd1Offset = exifOffset + 2 + 2 * 12 + 4;
        var thumbOffset = ifd1Offset + 2 + 2 * 12 + 4;
        buffer.putShort((short) 2);
        buffer.putShort((short) 0x0112).putShort((short) 3).putInt(1).putShort((short) orientation).putShort((short) 0);
        buffer.putShort((short) 0x8769).putShort((short) 4).putInt(1).putInt(exifOffset);
        buffer.putInt(thumbnail == null ? 0 : ifd1Offset);
        buffer.putShort((short) 2);
        buffer.putShort((short) 0xA002).putShort((short) 3).putInt(1).putShort((short) width).putShort((short) 0);
        buffer.putShort((short) 0xA003).putShort((short) 3).putInt(1).putShort((short) height).putShort((short) 0);
        buffer.putInt(0);
        if (thumbnail != null) {
            buffer.putShort((short) 2);
            buffer.putShort((short) 0x0201).putShort((short) 4).putInt(1).putInt(thumbOffset);
            buffer.putShort((short) 0x0202).putShort((short) 4).putInt(1).putInt(thumbnail.length);
            buffer.putInt(0);
            buffer.put(thumbnail);
        }
        return Arrays.copyOf(buffer.array(), buffer.position());
    }

    static byte[] withExif(byte[] jpeg, int orientation, boolean thumbnail) throws IOException, MediaException,
            InterruptedException {
        var info = JpegDecoder.probe(MediaSource.of(jpeg));
        var thumb = thumbnail ? encode(24, 16, ChromaFormat.YUV420, 0) : null;
        var block = tiff(orientation, info.width(), info.height(), thumb);
        var out = new ByteArrayOutputStream();
        out.write(0xFF);
        out.write(0xD8);
        out.write(0xFF);
        out.write(0xE1);
        var length = block.length + 8;
        out.write(length >> 8);
        out.write(length);
        out.writeBytes("Exif\0\0".getBytes());
        out.writeBytes(block);
        out.write(jpeg, 2, jpeg.length - 2);
        return out.toByteArray();
    }

    private static byte[] withSegments(byte[] jpeg) {
        var out = new ByteArrayOutputStream();
        out.write(jpeg, 0, 2);
        var comment = "hello jpegtran".getBytes();
        out.write(0xFF);
        out.write(0xFE);
        out.write((comment.length + 2) >> 8);
        out.write(comment.length + 2);
        out.writeBytes(comment);
        var icc = new byte[14 + 40];
        System.arraycopy("ICC_PROFILE ".getBytes(), 0, icc, 0, 12);
        icc[12] = 1;
        icc[13] = 1;
        out.write(0xFF);
        out.write(0xE2);
        out.write((icc.length + 2) >> 8);
        out.write(icc.length + 2);
        out.writeBytes(icc);
        out.write(jpeg, 2, jpeg.length - 2);
        return out.toByteArray();
    }

    private static byte[] exifBlock(byte[] jpeg) {
        var position = 2;
        while (position + 4 <= jpeg.length) {
            var marker = jpeg[position + 1] & 0xFF;
            var length = ((jpeg[position + 2] & 0xFF) << 8) | (jpeg[position + 3] & 0xFF);
            if (marker == 0xE1) {
                return Arrays.copyOfRange(jpeg, position + 10, position + 2 + length);
            }
            if (marker == 0xDA) {
                break;
            }
            position += 2 + length;
        }
        throw new AssertionError("no EXIF segment");
    }

    private static byte[] withoutApp1(byte[] jpeg) {
        var out = new ByteArrayOutputStream();
        out.write(jpeg, 0, 2);
        var position = 2;
        while (position + 4 <= jpeg.length) {
            var marker = jpeg[position + 1] & 0xFF;
            if (marker == 0xDA) {
                break;
            }
            var length = ((jpeg[position + 2] & 0xFF) << 8) | (jpeg[position + 3] & 0xFF);
            if (marker != 0xE1) {
                out.write(jpeg, position, 2 + length);
            }
            position += 2 + length;
        }
        out.write(jpeg, position, jpeg.length - position);
        return out.toByteArray();
    }

    @Nested
    @DisplayName("sink-last transform and sequential")
    class SinkLastAndSequential {
        private static byte[] progressiveJpeg() throws IOException, MediaException, InterruptedException {
            var picture = RgbaPicture.allocate(40, 24, false);
            var pixels = picture.pixels();
            for (var i = 0; i < pixels.length; i += 4) {
                pixels[i] = (byte) i;
                pixels[i + 1] = (byte) (i >> 2);
                pixels[i + 2] = (byte) (i >> 4);
                pixels[i + 3] = (byte) 255;
            }
            return JpegTransforms.progressive(MediaSource.of(JpegEncoder.encode(picture)));
        }

        @Test
        @DisplayName("transform(source, sink, options) writes what transform(source, options) returns")
        void sinkLast() throws IOException, MediaException, InterruptedException {
            var jpeg = progressiveJpeg();
            var options = JpegTransformOptions.of(Orientation.ROTATE_90);
            var sink = MediaSink.memory();
            JpegTransforms.transform(MediaSource.of(jpeg), sink, options);
            assertArrayEquals(JpegTransforms.transform(MediaSource.of(jpeg), options), sink.toByteArray());
        }

        @Test
        @DisplayName("sequential(source) transforms under the defaults")
        void sequential() throws IOException, MediaException, InterruptedException {
            var jpeg = progressiveJpeg();
            assertArrayEquals(JpegTransforms.transform(MediaSource.of(jpeg), JpegTransformOptions.defaults()),
                    JpegTransforms.sequential(MediaSource.of(jpeg)));
        }
    }
}
