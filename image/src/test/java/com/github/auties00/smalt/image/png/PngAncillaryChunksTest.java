package com.github.auties00.smalt.image.png;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.png.PngAncillaryChunks.Background;
import com.github.auties00.smalt.image.png.PngAncillaryChunks.Equation;
import com.github.auties00.smalt.image.png.PngAncillaryChunks.ImageOffset;
import com.github.auties00.smalt.image.png.PngAncillaryChunks.ModificationTime;
import com.github.auties00.smalt.image.png.PngAncillaryChunks.OffsetUnit;
import com.github.auties00.smalt.image.png.PngAncillaryChunks.PhysicalScale;
import com.github.auties00.smalt.image.png.PngAncillaryChunks.PixelCalibration;
import com.github.auties00.smalt.image.png.PngAncillaryChunks.ScaleUnit;
import com.github.auties00.smalt.image.png.PngAncillaryChunks.SignificantBits;
import com.github.auties00.smalt.image.png.PngAncillaryChunks.StereoMode;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers {@link PngDecoder#readAncillaryChunks}: the PngSuite images against exiftool's reading of
 * {@code bKGD}, {@code sBIT}, {@code tIME}, {@code sPLT} and {@code hIST}, and hand-built datastreams
 * for {@code oFFs}, {@code pCAL}, {@code sCAL} and {@code sTER} (also against exiftool where it
 * interprets them) and for the placement and validity rules.
 */
@DisplayName("PNG ancillary chunks")
class PngAncillaryChunksTest {
    private static Path directory;

    private static synchronized Path directory() throws IOException {
        if (directory == null) {
            directory = Scratch.directory("png-ancillary");
        }
        return directory;
    }

    private static PngAncillaryChunks read(byte[] png) throws IOException, MediaException, InterruptedException {
        return PngDecoder.readAncillaryChunks(MediaSource.of(png));
    }

    private static Path write(String name, byte[] data) throws IOException {
        var file = directory().resolve(name);
        Files.write(file, data);
        return file;
    }

    /** Returns exiftool's PNG tags of each file, keyed by file name then tag name. */
    private static Map<String, Map<String, String>> exiftool(List<Path> files, String... tags) throws IOException {
        var arguments = new ArrayList<String>();
        arguments.add("-T");
        arguments.add("-FileName");
        for (var tag : tags) {
            arguments.add("-PNG:" + tag);
        }
        files.forEach(file -> arguments.add(file.toString()));
        var output = new String(Oracle.run(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(2), arguments),
                StandardCharsets.UTF_8);
        var result = new HashMap<String, Map<String, String>>();
        for (var line : output.lines().toList()) {
            var fields = line.split("\t", -1);
            var values = new HashMap<String, String>();
            for (var i = 0; i < tags.length; i++) {
                if (!fields[i + 1].equals("-")) {
                    values.put(tags[i], fields[i + 1]);
                }
            }
            result.put(fields[0], values);
        }
        return result;
    }

    /** Returns a binary tag exiftool extracts from a file, or an empty array. */
    private static byte[] exiftoolBinary(Path file, String tag) throws IOException {
        return Oracle.run(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1), List.of("-b", "-PNG:" + tag, file.toString()));
    }

    private static int u16(byte[] data, int at) {
        return (data[at] & 0xFF) << 8 | data[at + 1] & 0xFF;
    }

    private static String background(Background background) {
        return switch (background) {
            case Background.Gray gray -> Integer.toString(gray.level());
            case Background.Rgb rgb -> rgb.red() + " " + rgb.green() + " " + rgb.blue();
            case Background.Indexed indexed -> Integer.toString(indexed.index());
        };
    }

    private static String significantBits(SignificantBits bits, int colorType) {
        return switch (colorType) {
            case 0 -> Integer.toString(bits.gray());
            case 4 -> bits.gray() + " " + bits.alpha();
            case 2, 3 -> bits.red() + " " + bits.green() + " " + bits.blue();
            default -> bits.red() + " " + bits.green() + " " + bits.blue() + " " + bits.alpha();
        };
    }

    private static String time(ModificationTime time) {
        return String.format("%04d:%02d:%02d %02d:%02d:%02d", time.year(), time.month(), time.day(), time.hour(),
                time.minute(), time.second());
    }

    @Nested
    @DisplayName("PngSuite against exiftool")
    class Suite {
        @Test
        @DisplayName("bKGD, sBIT and tIME equal exiftool's reading of every valid image")
        void textualChunks() throws IOException, MediaException, InterruptedException {
            Oracle.assume(Oracle.Tool.EXIFTOOL);
            var names = PngSuiteTest.valid().toList();
            var files = new ArrayList<Path>();
            for (var name : names) {
                files.add(write(name + ".png", PngSuiteTest.file(name)));
            }
            var tags = exiftool(files, "BackgroundColor", "SignificantBits", "ModifyDate");
            var counts = new int[3];
            for (var name : names) {
                var data = PngSuiteTest.file(name);
                var chunks = read(data);
                var expected = tags.get(name + ".png");
                var colorType = data[25];
                assertEquals(expected.get("BackgroundColor"),
                        chunks.background().map(PngAncillaryChunksTest::background).orElse(null), name + " bKGD");
                assertEquals(expected.get("SignificantBits"), chunks.significantBits()
                        .map(bits -> significantBits(bits, colorType)).orElse(null), name + " sBIT");
                assertEquals(expected.get("ModifyDate"), chunks.modificationTime().map(PngAncillaryChunksTest::time)
                        .orElse(null), name + " tIME");
                counts[0] += chunks.background().isPresent() ? 1 : 0;
                counts[1] += chunks.significantBits().isPresent() ? 1 : 0;
                counts[2] += chunks.modificationTime().isPresent() ? 1 : 0;
            }
            assertTrue(counts[0] >= 10 && counts[1] >= 8 && counts[2] >= 3, "chunks found " + counts[0] + "/"
                    + counts[1] + "/" + counts[2]);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"ps1n0g08", "ps1n2c16", "ps2n0g08", "ps2n2c16"})
        @DisplayName("sPLT equals the chunk exiftool extracts, parsed by its layout")
        void suggestedPalette(String name) throws IOException, MediaException, InterruptedException {
            Oracle.assume(Oracle.Tool.EXIFTOOL);
            var file = write(name + ".png", PngSuiteTest.file(name));
            var raw = exiftoolBinary(file, "SuggestedPalette");
            var palettes = read(PngSuiteTest.file(name)).suggestedPalettes();
            assertEquals(1, palettes.size());
            var palette = palettes.getFirst();
            var end = 0;
            while (raw[end] != 0) {
                end++;
            }
            assertEquals(new String(raw, 0, end, StandardCharsets.ISO_8859_1), palette.name());
            var depth = raw[end + 1];
            assertEquals(depth, palette.sampleDepth());
            var size = depth == 8 ? 6 : 10;
            assertEquals((raw.length - end - 2) / size, palette.entries().size());
            assertEquals(216, palette.entries().size(), "PngSuite's six-cube palette");
            for (var i = 0; i < palette.entries().size(); i++) {
                var at = end + 2 + i * size;
                var entry = palette.entries().get(i);
                int[] stored = depth == 8
                        ? new int[]{raw[at] & 0xFF, raw[at + 1] & 0xFF, raw[at + 2] & 0xFF, raw[at + 3] & 0xFF,
                        u16(raw, at + 4)}
                        : new int[]{u16(raw, at), u16(raw, at + 2), u16(raw, at + 4), u16(raw, at + 6),
                        u16(raw, at + 8)};
                assertArrayEquals(stored, new int[]{entry.red(), entry.green(), entry.blue(), entry.alpha(),
                        entry.frequency()}, name + " entry " + i);
            }
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"ch1n3p04", "ch2n3p08"})
        @DisplayName("hIST equals the chunk exiftool extracts, one count per palette entry")
        void histogram(String name) throws IOException, MediaException, InterruptedException {
            Oracle.assume(Oracle.Tool.EXIFTOOL);
            var file = write(name + ".png", PngSuiteTest.file(name));
            var raw = exiftoolBinary(file, "PaletteHistogram");
            var palette = exiftoolBinary(file, "Palette");
            var histogram = read(PngSuiteTest.file(name)).histogram().orElseThrow();
            assertEquals(palette.length / 3, histogram.length);
            for (var i = 0; i < histogram.length; i++) {
                assertEquals(u16(raw, i * 2), histogram[i], name + " entry " + i);
            }
        }

        @Test
        @DisplayName("an image without these chunks reports none")
        void empty() throws IOException, MediaException, InterruptedException {
            var chunks = read(PngSuiteTest.file("basn2c08"));
            assertTrue(chunks.isEmpty(), chunks.toString());
        }
    }

    /** One chunk of a hand-built datastream. */
    private record Chunk(String type, byte[] data) {
    }

    /** Builds a datastream with chunks before and after its image data. */
    private static byte[] png(int colorType, int depth, List<Chunk> before, List<Chunk> after) {
        var channels = switch (colorType) {
            case 0, 3 -> 1;
            case 4 -> 2;
            case 2 -> 3;
            default -> 4;
        };
        var rowBytes = (2 * channels * depth + 7) / 8;
        var files = PngFiles.create().ihdr(2, 2, depth, colorType, 0);
        for (var chunk : before) {
            files.chunk(chunk.type(), chunk.data());
        }
        files.idat(PngFiles.zlib(PngFiles.unfiltered(new byte[rowBytes * 2], rowBytes)));
        for (var chunk : after) {
            files.chunk(chunk.type(), chunk.data());
        }
        return files.iend().bytes();
    }

    private static Chunk chunk(String type, byte[] data) {
        return new Chunk(type, data);
    }

    private static byte[] bytes(Object... parts) {
        var out = new ByteArrayOutputStream();
        for (var part : parts) {
            switch (part) {
                case String text -> out.writeBytes(text.getBytes(StandardCharsets.ISO_8859_1));
                case Integer value -> out.write(value);
                case byte[] data -> out.writeBytes(data);
                default -> throw new IllegalArgumentException(part.toString());
            }
        }
        return out.toByteArray();
    }

    private static byte[] i32(int value) {
        return PngFiles.be32(value);
    }

    @Nested
    @DisplayName("PNG Extensions chunks")
    class Extensions {
        private final byte[] file = png(2, 8, List.of(
                chunk("oFFs", bytes(i32(-5), i32(70000), 1)),
                chunk("pCAL", bytes("temperature", 0, i32(-100), i32(65535), 2, 4, "K", 0, "250.5", 0, "-1e2", 0, "10",
                        0, "+.5")),
                chunk("sCAL", bytes(1, "0.0254", 0, "3.5E-2")),
                chunk("sTER", bytes(1))), List.of());

        @Test
        @DisplayName("oFFs, pCAL, sCAL and sTER are read as stored")
        void read() throws IOException, MediaException, InterruptedException {
            var chunks = PngAncillaryChunksTest.read(file);
            assertEquals(new ImageOffset(-5, 70000, OffsetUnit.MICROMETER), chunks.offset().orElseThrow());
            var calibration = chunks.pixelCalibration().orElseThrow();
            assertEquals(new PixelCalibration("temperature", -100, 65535, Equation.ARBITRARY_BASE_EXPONENTIAL, "K",
                    List.of("250.5", "-1e2", "10", "+.5")), calibration);
            assertEquals(new PhysicalScale(ScaleUnit.METER, "0.0254", "3.5E-2"), chunks.physicalScale().orElseThrow());
            assertEquals(0.035, chunks.physicalScale().orElseThrow().heightValue());
            assertEquals(StereoMode.DIVERGING_FUSE, chunks.stereoMode().orElseThrow());
        }

        @Test
        @DisplayName("exiftool reads the same sCAL and sTER values")
        void againstExiftool() throws IOException, MediaException, InterruptedException {
            Oracle.assume(Oracle.Tool.EXIFTOOL);
            var path = write("extensions.png", file);
            var tags = exiftool(List.of(path), "SubjectUnits#", "SubjectPixelWidth", "SubjectPixelHeight",
                    "StereoMode#").get("extensions.png");
            var chunks = PngAncillaryChunksTest.read(file);
            var scale = chunks.physicalScale().orElseThrow();
            assertEquals(Integer.toString(scale.unit().ordinal() + 1), tags.get("SubjectUnits#"));
            assertEquals(scale.width(), tags.get("SubjectPixelWidth"));
            assertEquals(scale.height(), tags.get("SubjectPixelHeight"));
            assertEquals(Integer.toString(chunks.stereoMode().orElseThrow().ordinal()), tags.get("StereoMode#"));
            // exiftool reads the oFFs positions as unsigned, while PNG Extensions 4.1 makes them signed, so the
            // comparison uses positive positions
            var positive = png(2, 8, List.of(chunk("oFFs", bytes(i32(7), i32(70000), 1))), List.of());
            var offset = PngAncillaryChunksTest.read(positive).offset().orElseThrow();
            var printed = exiftool(List.of(write("offset.png", positive)), "ImageOffset").get("offset.png");
            assertEquals(offset.x() + ", " + offset.y() + " (microns)", printed.get("ImageOffset"));
        }

        @Test
        @DisplayName("pCAL maps stored samples to physical values with PNG Extensions 4.2's equations")
        void calibrationEquations() {
            var linear = new PixelCalibration("v", 0, 1000, Equation.LINEAR, "m", List.of("2", "3"));
            // original = 0 + (255 * 1000 + 127) / 255 = 1000, physical = 2 + 3 * 1000 / 1000
            assertEquals(1000, linear.originalValue(255, 255));
            assertEquals(500, linear.originalValue(32768, 65535));
            assertEquals(5.0, linear.physicalValue(1000));
            // physicalValue evaluates with StrictMath (fdlibm, the same bits on every platform); Math's intrinsics may
            // differ from it in the last ulp, so the expectations use StrictMath too
            var exponential = new PixelCalibration("v", 0, 10, Equation.BASE_E_EXPONENTIAL, "", List.of("1", "2", "3"));
            assertEquals(1 + 2 * StrictMath.exp(3 * 5 / 10.0), exponential.physicalValue(5));
            var power = new PixelCalibration("v", 0, 4, Equation.ARBITRARY_BASE_EXPONENTIAL, "", List.of("0", "1", "10",
                    "2"));
            assertEquals(100.0, power.physicalValue(4), 1e-9);
            var hyperbolic = new PixelCalibration("v", -2, 2, Equation.HYPERBOLIC, "", List.of("0", "1", "4", "1"));
            assertEquals(StrictMath.sinh(4 * (3 - 1) / 4.0), hyperbolic.physicalValue(3));
            assertThrows(IllegalArgumentException.class, () -> new PixelCalibration("v", 1, 1, Equation.LINEAR, "",
                    List.of("1", "2")));
            assertThrows(IllegalArgumentException.class, () -> new PixelCalibration("v", 0, 1, Equation.LINEAR, "",
                    List.of("1")));
            assertThrows(IllegalArgumentException.class, () -> new PixelCalibration("v", 0, 1, Equation.LINEAR, "",
                    List.of("1", "0x10")));
        }

        @Test
        @DisplayName("invalid extension chunks are ignored")
        void invalid() throws IOException, MediaException, InterruptedException {
            var chunks = PngAncillaryChunksTest.read(png(2, 8, List.of(
                    chunk("oFFs", bytes(i32(1), i32(2), 2)),
                    chunk("pCAL", bytes("x", 0, i32(5), i32(5), 0, 2, "", 0, "1", 0, "2")),
                    chunk("sCAL", bytes(3, "1", 0, "1")),
                    chunk("sTER", bytes(2))), List.of()));
            assertTrue(chunks.isEmpty(), chunks.toString());
            var negative = PngAncillaryChunksTest.read(png(2, 8, List.of(chunk("sCAL", bytes(1, "-1", 0, "1")),
                    chunk("pCAL", bytes("x", 0, i32(0), i32(5), 1, 2, "", 0, "1", 0, "2"))), List.of()));
            assertTrue(negative.isEmpty(), "a negative sCAL size and a pCAL with too few parameters");
        }

        @Test
        @DisplayName("these chunks after the image data are ignored")
        void afterImageData() throws IOException, MediaException, InterruptedException {
            var chunks = PngAncillaryChunksTest.read(png(2, 8, List.of(), List.of(chunk("oFFs", bytes(i32(1), i32(2),
                    0)), chunk("sTER", bytes(0)))));
            assertTrue(chunks.isEmpty());
        }
    }

    @Nested
    @DisplayName("PNG 3rd edition chunks")
    class Core {
        @Test
        @DisplayName("tIME is read wherever it is, including a leap second")
        void time() throws IOException, MediaException, InterruptedException {
            var stored = bytes(0x07, 0xE8, 2, 29, 23, 59, 60);
            var chunks = read(png(0, 8, List.of(), List.of(chunk("tIME", stored))));
            var time = chunks.modificationTime().orElseThrow();
            assertEquals(new ModificationTime(2024, 2, 29, 23, 59, 60), time);
            assertEquals(Instant.parse("2024-03-01T00:00:00Z"), time.toInstant());
            assertFalse(read(png(0, 8, List.of(chunk("tIME", bytes(0x07, 0xE8, 13, 1, 0, 0, 0))), List.of()))
                    .modificationTime().isPresent(), "month 13");
        }

        @Test
        @DisplayName("the first of each chunk wins, and sPLT repeats only under distinct names")
        void duplicates() throws IOException, MediaException, InterruptedException {
            var chunks = read(png(0, 8, List.of(
                    chunk("bKGD", bytes(0, 7)), chunk("bKGD", bytes(0, 9)),
                    chunk("sPLT", bytes("a", 0, 8, 1, 2, 3, 4, 0, 5)),
                    chunk("sPLT", bytes("a", 0, 8, 9, 9, 9, 9, 0, 9)),
                    chunk("sPLT", bytes("b", 0, 16, 0, 1, 0, 2, 0, 3, 0, 4, 0, 5))), List.of()));
            assertEquals(new Background.Gray(7), chunks.background().orElseThrow());
            var palettes = chunks.suggestedPalettes();
            assertEquals(2, palettes.size());
            assertEquals(List.of(new PngAncillaryChunks.SuggestedPalette.Entry(1, 2, 3, 4, 5)),
                    palettes.getFirst().entries());
            assertEquals("b", palettes.get(1).name());
            assertEquals(16, palettes.get(1).sampleDepth());
        }

        @Test
        @DisplayName("bKGD, sBIT and hIST follow the color type, the depth and the palette")
        void colorTypeRules() throws IOException, MediaException, InterruptedException {
            var palette = chunk("PLTE", bytes(1, 2, 3, 4, 5, 6));
            var indexed = read(png(3, 8, List.of(chunk("sBIT", bytes(5, 6, 7)), palette, chunk("bKGD", bytes(1)),
                    chunk("hIST", bytes(0, 10, 1, 0))), List.of()));
            assertEquals(new Background.Indexed(1), indexed.background().orElseThrow());
            assertEquals(new SignificantBits(5, 6, 7, 0, 0), indexed.significantBits().orElseThrow());
            assertArrayEquals(new int[]{10, 256}, indexed.histogram().orElseThrow());
            var wrong = read(png(3, 8, List.of(palette, chunk("sBIT", bytes(5, 6, 7)), chunk("bKGD", bytes(2)),
                    chunk("hIST", bytes(0, 10))), List.of()));
            assertTrue(wrong.isEmpty(), "sBIT after PLTE, an index past the palette, a short histogram");
            var gray = read(png(0, 4, List.of(chunk("sBIT", bytes(5)), chunk("bKGD", bytes(0, 16)),
                    chunk("hIST", bytes(0, 1))), List.of()));
            assertTrue(gray.isEmpty(), "5 bits of a 4-bit image, a level past 15, a histogram without palette");
            var rgba = read(png(6, 16, List.of(chunk("sBIT", bytes(12, 13, 14, 15)),
                    chunk("bKGD", bytes(0xFF, 0xFF, 0, 0, 0x12, 0x34))), List.of()));
            assertEquals(new SignificantBits(12, 13, 14, 0, 15), rgba.significantBits().orElseThrow());
            assertEquals(new Background.Rgb(65535, 0, 0x1234), rgba.background().orElseThrow());
        }

        @Test
        @DisplayName("a chunk with a bad CRC is ignored and a truncated tail ends the scan")
        void damage() throws IOException, MediaException, InterruptedException {
            var files = PngFiles.create().ihdr(2, 2, 8, 0, 0).chunk("bKGD", bytes(0, 7), true)
                    .idat(PngFiles.zlib(PngFiles.unfiltered(new byte[4], 2)));
            assertTrue(read(files.iend().bytes()).isEmpty());
            var whole = png(0, 8, List.of(), List.of(chunk("tIME", bytes(0x07, 0xD0, 1, 1, 0, 0, 0))));
            var cut = java.util.Arrays.copyOf(whole, whole.length - 15);
            assertTrue(read(cut).modificationTime().isEmpty());
            assertTrue(read(whole).modificationTime().isPresent());
        }
    }
}
