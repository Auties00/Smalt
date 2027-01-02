package com.github.auties00.smalt.harness.content;

import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Samples16;
import com.github.auties00.smalt.testkit.harness.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * What a picture carries beside its samples, byte for byte: XMP and Exif blocks of many sizes and kinds, packed by
 * other programs and by Smalt, and the shape of a pixel in every form a format has for it.
 */
@Tag("harness")
@Tag("harness-content")
@DisplayName("Content of metadata")
class MetadataContentTest {
    /** One more and one less than what a byte, a stored block of Deflate and a window of it hold; the last needs several blocks. */
    private static final int[] SIZES = {0, 1, 255, 4000, 32_769, 60_000, 65_536, 400_000};

    /** Text that packs in other ways: again and again the same, nothing twice, and something between. */
    private static final List<String> KINDS = List.of("one-letter", "random", "words");

    /**
     * A block in a picture.
     *
     * @param format the format, or the way it is packed
     * @param kind the kind of its text, of {@link #KINDS}
     */
    private record Input(String format, String kind, int size) {
    }

    private static String text(String kind, int size) {
        var random = new Random(size);
        var text = new StringBuilder();
        while (text.length() < size) {
            switch (kind) {
                case "one-letter" -> text.append('a');
                case "random" -> {
                    var letter = (char) ('!' + random.nextInt(90));
                    text.append("<>&".indexOf(letter) < 0 ? letter : 'x');
                }
                default -> text.append(List.of("rdf:Description ", "photoshop ", "a ", "Instance ", "2027-01-0", "\n  ").get(random.nextInt(
                        6))).append(random.nextInt(50));
            }
        }
        return text.substring(0, size);
    }

    private static byte[] xmp(Input input) {
        return ("<x:xmpmeta xmlns:x='adobe:ns:meta/'><rdf:RDF xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#'><rdf:Description "
                + "rdf:about='' xmlns:dc='http://purl.org/dc/elements/1.1/' dc:source='x'><dc:description>" + text(input.kind(), input.size())
                + "</dc:description></rdf:Description></rdf:RDF></x:xmpmeta>").getBytes(StandardCharsets.UTF_8);
    }

    /** An Exif block with one tag, an image description of the size (Exif 3.0, section 4.6.5.4.1). */
    private static byte[] exif(Input input) {
        var text = (text(input.kind(), input.size()) + "abcd").getBytes(StandardCharsets.US_ASCII);
        return ByteBuffer.allocate(8 + 2 + 12 + 4 + text.length + 2 + text.length % 2).put("MM".getBytes(StandardCharsets.US_ASCII)).putShort(
                (short) 42).putInt(8).putShort((short) 1).putShort((short) 0x010E).putShort((short) 2).putInt(text.length + 1).putInt(26)
                .putInt(0).put(text).array();
    }

    private static List<Case<Input>> inputs(List<String> formats) {
        var cases = new ArrayList<Case<Input>>();
        for (var format : formats) {
            for (var kind : KINDS) {
                for (var size : SIZES) {
                    // a segment of JPEG holds 64 KiB, and what is more is extended XMP, which has rules of its own
                    if (!format.equals("jpeg") || size <= 60_000) {
                        cases.add(new Case<>(format, kind + "-" + size, new Input(format, kind, size)));
                    }
                }
            }
        }
        return cases;
    }

    @TestFactory
    @DisplayName("a block another program packed is unpacked as it was")
    Stream<DynamicTest> unpacked() throws Exception {
        return Check.of(MetadataContentTest.class).cases("unpack", inputs(List.of("png-stored", "png-fast", "png-best", "png-huffman",
                "png-filtered", "jxl-brotli-1", "jxl-brotli-9", "jxl-brotli-11", "jxl-plain")), (input, run) -> {
            var file = Scratch.directory("content").resolve("unpack-" + input.format() + "-" + input.kind() + input.size() + "."
                    + input.format().substring(0, 3));
            var xmp = xmp(input);
            if (input.format().startsWith("png")) {
                Files.write(file, png(input.format(), xmp));
                // ExifTool reads the same, so that the file is right
                same(run, "judge.xmp", xmp, run.judge(Oracle.Tool.EXIFTOOL, "-b", "-XMP", file.toString()));
                same(run, "xmp", xmp, Images.decode(file).xmp().orElse(null));
            } else {
                var exif = exif(input);
                jxl(input.format(), file, xmp, exif);
                var decoded = Images.decode(file);
                same(run, "xmp", xmp, decoded.xmp().orElse(null));
                same(run, "exif", exif, decoded.exif().orElse(null));
            }
            Files.delete(file);
        });
    }

    @TestFactory
    @DisplayName("a block Smalt stores is found as it was")
    Stream<DynamicTest> stored() throws Exception {
        return Check.of(MetadataContentTest.class).cases("store", inputs(List.of("jpeg", "png", "webp", "tiff", "jxl", "avif", "heic")),
                (input, run) -> {
                    var format = ImageFormat.valueOf(input.format().toUpperCase(Locale.ROOT));
                    var file = Scratch.directory("content").resolve("store-" + input.kind() + input.size() + "." + input.format());
                    var xmp = xmp(input);
                    var exif = exif(input);
                    Files.write(file, Images.encode(Samples16.of("waves", "solid", 16, 16, 8, 0).picture(8), format, ImageEncoderOptions
                            .builder().xmp(xmp).exif(exif).build()));
                    var theirs = run.judge(Oracle.Tool.EXIFTOOL, "-b", "-XMP", file.toString());
                    if (format == ImageFormat.TIFF) {
                        // TiffEncoderOptions takes a parsed packet and writes it in canonical form: the properties stay, not the bytes
                        var property = new String(run.judge(Oracle.Tool.EXIFTOOL, "-b", "-XMP-dc:Source", "-XMP-dc:Description", file
                                .toString()), StandardCharsets.UTF_8);
                        run.expect("judge.xmp", property.replace("\r\n", "\n").equals("x" + text(input.kind(), input.size())), "ExifTool finds "
                                + property.length() + " letters of " + (input.size() + 1) + ", or others");
                        xmp = theirs;
                    }
                    same(run, "judge.xmp", xmp, theirs);
                    var text = new String(run.judge(Oracle.Tool.EXIFTOOL, "-b", "-IFD0:ImageDescription", file.toString()), StandardCharsets
                            .US_ASCII);
                    run.expect("judge.exif", text.equals(text(input.kind(), input.size()) + "abcd"), "ExifTool finds " + text.length()
                            + " letters of " + (input.size() + 4) + ", or others");
                    var decoded = Images.decode(file);
                    same(run, "xmp", xmp, decoded.xmp().orElse(null));
                    if (format != ImageFormat.TIFF) {
                        // the tags of a TIFF file are its own: there is no block to give back
                        same(run, "exif", exif, decoded.exif().orElse(null));
                    }
                    Files.delete(file);
                });
    }

    private static void same(CaseRun run, String rule, byte[] expected, byte[] found) {
        var at = found == null ? 0 : Arrays.mismatch(expected, found);
        run.expect(rule, found != null && at < 0, found == null ? "nothing is found of " + expected.length + " bytes" : found.length
                + " bytes of " + expected.length + ", different from " + at + " on");
    }

    private static byte[] deflate(byte[] data, int level, int strategy) {
        var deflater = new Deflater(level);
        deflater.setStrategy(strategy);
        deflater.setInput(data);
        deflater.finish();
        var out = new ByteArrayOutputStream();
        var buffer = new byte[8192];
        while (!deflater.finished()) {
            out.write(buffer, 0, deflater.deflate(buffer));
        }
        deflater.end();
        return out.toByteArray();
    }

    private static void chunk(ByteArrayOutputStream out, String type, byte[]... parts) {
        var body = new ByteArrayOutputStream();
        body.writeBytes(type.getBytes(StandardCharsets.US_ASCII));
        for (var part : parts) {
            body.writeBytes(part);
        }
        var crc = new CRC32();
        crc.update(body.toByteArray());
        out.writeBytes(ByteBuffer.allocate(4).putInt(body.size() - 4).array());
        out.writeBytes(body.toByteArray());
        out.writeBytes(ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
    }

    /** A gray picture of one pixel with XMP in a packed iTXt chunk (PNG 3, 11.3.3.4; XMP part 3, 1.1.5). */
    private static byte[] png(String packing, byte[] xmp) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10});
        chunk(out, "IHDR", new byte[]{0, 0, 0, 1, 0, 0, 0, 1, 8, 0, 0, 0, 0});
        var packed = switch (packing) {
            case "png-stored" -> deflate(xmp, 0, Deflater.DEFAULT_STRATEGY);
            case "png-fast" -> deflate(xmp, 1, Deflater.DEFAULT_STRATEGY);
            case "png-best" -> deflate(xmp, 9, Deflater.DEFAULT_STRATEGY);
            case "png-huffman" -> deflate(xmp, 6, Deflater.HUFFMAN_ONLY);
            default -> deflate(xmp, 6, Deflater.FILTERED);
        };
        chunk(out, "iTXt", "XML:com.adobe.xmp".getBytes(StandardCharsets.US_ASCII), new byte[]{0, 1, 0, 0, 0}, packed);
        chunk(out, "IDAT", deflate(new byte[]{0, 7}, 9, Deflater.DEFAULT_STRATEGY));
        chunk(out, "IEND");
        return out.toByteArray();
    }

    private static void jxl(String packing, Path file, byte[] xmp, byte[] exif) throws Exception {
        var picture = file.resolveSibling(file.getFileName() + ".ppm");
        var beside = List.of(file.resolveSibling(file.getFileName() + ".xmp"), file.resolveSibling(file.getFileName() + ".exif"));
        try {
            var pixels = new ByteArrayOutputStream();
            pixels.writeBytes("P6\n8 8\n255\n".getBytes(StandardCharsets.US_ASCII));
            pixels.writeBytes(new byte[8 * 8 * 3]);
            Files.write(picture, pixels.toByteArray());
            Files.write(beside.getFirst(), xmp);
            Files.write(beside.getLast(), exif);
            var plain = packing.endsWith("plain");
            Oracle.run(Oracle.Tool.CJXL, Duration.ofMinutes(1), List.of(picture.toString(), file.toString(), "-d", "0", "-x", "xmp="
                    + beside.getFirst(), "-x", "exif=" + beside.getLast(), "--compress_boxes=" + (plain ? 0 : 1), "--brotli_effort="
                    + (plain ? "9" : packing.substring(packing.lastIndexOf('-') + 1)), "--container=1", "--quiet"));
        } finally {
            Files.deleteIfExists(picture);
            for (var path : beside) {
                Files.deleteIfExists(path);
            }
        }
    }

    /**
     * The shape of a pixel as a file states it.
     *
     * @param file the file
     * @param across the samples in a length, across
     * @param down the samples in the same length, down
     */
    private record Shape(byte[] file, String extension, double across, double down) {
    }

    private static List<Case<Shape>> shapes() {
        var cases = new ArrayList<Case<Shape>>();
        // GIF89a, 18.c.vii: the width of a pixel over its height is (byte + 15) / 64, and 0 says nothing
        for (var value : new int[]{1, 2, 15, 49, 64, 97, 127, 128, 200, 254, 255}) {
            var gif = HexFormat.of().parseHex("474946383961" + "01000100" + "8000" + "%02x".formatted(value) + "000000ffffff" + "2c00000000"
                    + "0100010000" + "02024401003b");
            cases.add(new Case<>("gif", "aspect-" + value, new Shape(gif, "gif", 64, value + 15)));
        }
        for (var pair : new int[][]{{1, 1}, {72, 72}, {300, 150}, {2835, 5670}, {65_535, 1}, {3, 65_535}}) {
            var name = pair[0] + "x" + pair[1];
            for (var unit : List.of(0, 1)) {
                // PNG 3, 11.3.4.3: 0 is a ratio, 1 is the meter
                var out = new ByteArrayOutputStream();
                var plain = png("png-best", new byte[0]);
                out.write(plain, 0, 33);
                chunk(out, "pHYs", ByteBuffer.allocate(9).putInt(pair[0]).putInt(pair[1]).put((byte) (int) unit).array());
                out.write(plain, 33, plain.length - 33);
                cases.add(new Case<>("png", "unit-" + unit + "-" + name, new Shape(out.toByteArray(), "png", pair[0], pair[1])));
            }
        }
        return cases;
    }

    @TestFactory
    @DisplayName("the shape of a pixel is the one the file states")
    Stream<DynamicTest> shape() throws Exception {
        return Check.of(MetadataContentTest.class).cases("pixel-shape", shapes(), (shape, run) -> {
            var file = Scratch.directory("content").resolve("shape-" + Arrays.hashCode(shape.file()) + "." + shape.extension());
            Files.write(file, shape.file());
            var density = Images.decode(file).density();
            run.expect("density", density.isPresent() && density.get().horizontal() * shape.down() == density.get().vertical() * shape.across(),
                    density + " for " + shape.across() + " by " + shape.down());
            if (shape.extension().equals("png")) {
                // PNG 3, 11.3.4.3 counts the pixels in a unit; ffprobe takes the two numbers for the sides of a pixel, the other way round
                var said = run.judgeJson(Oracle.Tool.EXIFTOOL, "-j", "-n", "-PNG-pHYs:all", file.toString());
                var across = String.valueOf(Json.at(said, 0, "PixelsPerUnitX"));
                var down = String.valueOf(Json.at(said, 0, "PixelsPerUnitY"));
                run.expect("judge", density.isPresent() && density.get().horizontal() == Double.parseDouble(across) && density.get()
                        .vertical() == Double.parseDouble(down), density + ", exiftool says " + across + " by " + down);
                Files.delete(file);
                return;
            }
            var answer = run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-show_entries", "stream=sample_aspect_ratio", file
                    .toString());
            var ratio = String.valueOf(Json.at(answer, "streams", 0, "sample_aspect_ratio")).split(":");
            if (ratio.length == 2 && density.isPresent()) {
                // a pixel is as wide as few of them are in a length
                var theirs = Double.parseDouble(ratio[0]) / Double.parseDouble(ratio[1]);
                run.expect("judge", Math.abs(density.get().vertical() / density.get().horizontal() / theirs - 1) < 1e-6, density
                        + ", ffprobe says a pixel is " + theirs + " as wide as high");
            }
            Files.delete(file);
        });
    }
}
