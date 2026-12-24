package com.github.auties00.smalt.desktop.harness.ways;

import com.github.auties00.smalt.desktop.imageio.SmaltImageReader;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.harness.Albums;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.PlainPictures;
import com.github.auties00.smalt.testkit.harness.Programs;
import com.github.auties00.smalt.testkit.harness.Stills;
import com.github.auties00.smalt.testkit.harness.Ways;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import javax.imageio.IIOException;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.FileCacheImageInputStream;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/**
 * Every way to open a picture through {@link ImageIO} gives what the {@code File} gives, and one reader asked for
 * pictures, parts, thumbnails and metadata in any order answers as a fresh one does.
 */
@Tag("harness")
@Tag("harness-ways")
@DisplayName("Every way to open a file agrees: ImageIO")
class ImageWaysTest {
    /** Programs of a case, and the operations of each. */
    private static final int PROGRAMS = 6;
    private static final int OPERATIONS = 10;

    /** The pixels at the edge of a region whose chroma may be interpolated: those of one chroma sample. */
    private static final int EDGE = 2;

    private static List<Case<Stills.Image>> images() {
        return Stream.concat(Stills.cases().stream(), Albums.cases().stream()).toList();
    }

    @TestFactory
    @DisplayName("a picture is the same however it is opened")
    Stream<DynamicTest> ways() throws Exception {
        return Check.of(ImageWaysTest.class).cases("imageio", images(), ImageWaysTest::agree);
    }

    @TestFactory
    @DisplayName("a reader that was used answers as a fresh one")
    Stream<DynamicTest> sequences() throws Exception {
        return Check.of(ImageWaysTest.class).cases("imageio-sequence", images(), ImageWaysTest::sequence);
    }

    @TestFactory
    @DisplayName("a region is that part of the picture")
    Stream<DynamicTest> regions() throws Exception {
        return Check.of(ImageWaysTest.class).cases("imageio-region", images(), ImageWaysTest::region);
    }

    /** Compares a region a fresh reader reads with the same pixels of the whole picture, its edge apart. */
    private static void region(Stills.Image image, CaseRun run) throws Exception {
        var file = Corpus.file(image.width(Stills.SMALL)).toFile();
        var whole = ImageIO.read(file);
        // off the grid of the blocks and of the chroma
        var region = new Rectangle(whole.getWidth() / 3 | 1, whole.getHeight() / 5 | 1, whole.getWidth() / 2 | 1,
                whole.getHeight() / 2 | 1);
        BufferedImage part;
        try (var input = ImageIO.createImageInputStream(file)) {
            var reader = reader(input);
            try {
                reader.setInput(input);
                var param = new ImageReadParam();
                param.setSourceRegion(region);
                part = reader.read(0, param);
            } finally {
                reader.dispose();
            }
        }
        run.expect("size", part.getWidth() == region.width && part.getHeight() == region.height, part.getWidth() + "x"
                + part.getHeight() + ", asked for " + region);
        var inside = 0L;
        var edge = 0L;
        var edges = 0L;
        var largest = 0;
        for (var y = 0; y < part.getHeight(); y++) {
            for (var x = 0; x < part.getWidth(); x++) {
                var outer = Math.min(x, part.getWidth() - 1 - x) < EDGE || Math.min(y, part.getHeight() - 1 - y) < EDGE;
                var differs = part.getRGB(x, y) != whole.getRGB(region.x + x, region.y + y) ? 1 : 0;
                inside += outer ? 0 : differs;
                for (var shift = 0; !outer && shift < 24; shift += 8) {
                    largest = Math.max(largest, Math.abs((part.getRGB(x, y) >> shift & 0xFF)
                            - (whole.getRGB(region.x + x, region.y + y) >> shift & 0xFF)));
                }
                edge += outer ? differs : 0;
                edges += outer ? 1 : 0;
            }
        }
        run.expect("inside", inside == 0, inside + " pixels away from the edge differ from the whole picture, by"
                + " up to " + largest + " of 255");
        run.expect("edge", edge == 0, edge + " of " + edges + " pixels at the edge differ from the whole picture");
    }

    private static void agree(Stills.Image image, CaseRun run) throws Exception {
        var path = Corpus.file(image.width(Stills.SMALL));
        var file = path.toFile();
        try (var ways = new Ways(path)) {
            var plain = whole(() -> ImageIO.createImageInputStream(file));
            var simple = describe(ImageIO.read(file));
            if (plain.get("format").startsWith(SmaltImageReader.class.getSimpleName())) {
                // the JDK's reader of GIF gives the parts of a frame that changed, not the picture
                PlainPictures.judge(run, path, image, shown(file));
            }
            run.measure("plain", plain.toString());
            if (image.options().startsWith("six-")) {
                run.expect("file.count", plain.get("format").endsWith(" of " + Albums.PICTURES), plain.get("format")
                        + ", written " + Albums.PICTURES);
                run.expect("file.different", plain.get("format").endsWith(" of " + plain.get("different")),
                        plain.get("different") + " different pictures: " + plain.get("format"));
            }
            var streams = new LinkedHashMap<String, Throwing.Supplier<ImageInputStream>>();
            streams.put("buffered-stream", () -> ImageIO.createImageInputStream(ways.buffered()));
            streams.put("reluctant-stream", () -> ImageIO.createImageInputStream(ways.reluctant()));
            streams.put("memory-cache", () -> new MemoryCacheImageInputStream(ways.reluctant()));
            streams.put("file-cache", () -> new FileCacheImageInputStream(ways.reluctant(), null));
            for (var stream : streams.entrySet()) {
                compare(run, stream.getKey(), plain, () -> whole(stream.getValue()));
            }
            var pictures = new LinkedHashMap<String, Throwing.Supplier<BufferedImage>>();
            pictures.put("file-url", () -> ImageIO.read(file.toURI().toURL()));
            for (var way : Ways.Way.values()) {
                if (way.http()) {
                    pictures.put(way.id(), () -> ImageIO.read(ways.uri(way).toURL()));
                }
            }
            pictures.put("read-stream", () -> ImageIO.read(ways.reluctant()));
            for (var picture : pictures.entrySet()) {
                compare(run, picture.getKey(), Map.of("picture", simple), () -> Map.of("picture", describe(
                        picture.getValue().get())));
            }
        }
    }

    private static void compare(CaseRun run, String way, Map<String, String> plain,
                                Throwing.Supplier<Map<String, String>> read) throws Exception {
        try {
            var parts = read.get();
            for (var part : plain.entrySet()) {
                run.expect(way + "." + part.getKey(), part.getValue().equals(parts.get(part.getKey())), "gives "
                        + brief(parts.get(part.getKey())) + ", the file " + brief(part.getValue()));
            }
        } catch (IOException refused) {
            run.expect(way + ".opens", false, "the file opens, this way gives " + refused);
        }
    }

    /** Reads everything a reader gives of an input. */
    private static Map<String, String> whole(Throwing.Supplier<ImageInputStream> open) throws Exception {
        try (var input = open.get()) {
            var reader = reader(input);
            try {
                reader.setInput(input);
                var parts = new LinkedHashMap<String, String>();
                var count = reader.getNumImages(true);
                // the JDK's own readers stay in charge of the formats they read
                parts.put("format", reader.getClass().getSimpleName() + " " + reader.getFormatName() + " of " + count);
                var pictures = new ArrayList<String>();
                for (var index = 0; index < count; index++) {
                    pictures.add(describe(reader.read(index)));
                    parts.put("metadata-" + index, metadata(reader, index));
                }
                parts.put("pictures", pictures.toString());
                parts.put("different", Long.toString(pictures.stream().distinct().count()));
                return parts;
            } finally {
                reader.dispose();
            }
        }
    }

    /** Returns Smalt's reader of an input where it has one: the JDK reads some formats too. */
    private static ImageReader reader(ImageInputStream input) throws IOException {
        var readers = ImageIO.getImageReaders(input);
        ImageReader first = null;
        while (readers.hasNext()) {
            var reader = readers.next();
            if (reader instanceof SmaltImageReader) {
                return reader;
            }
            first = first == null ? reader : first;
        }
        if (first == null) {
            throw new IIOException("no reader takes the input");
        }
        return first;
    }

    private static List<PlainPictures.Shown> shown(File file) throws IOException {
        var shown = new ArrayList<PlainPictures.Shown>();
        try (var input = ImageIO.createImageInputStream(file)) {
            var reader = reader(input);
            try {
                reader.setInput(input);
                for (var index = 0; index < reader.getNumImages(true); index++) {
                    var picture = reader.read(index);
                    shown.add(new PlainPictures.Shown(picture.getWidth(), picture.getHeight(), picture.getRGB(0, 0,
                            picture.getWidth(), picture.getHeight(), null, 0, picture.getWidth())));
                }
            } finally {
                reader.dispose();
            }
        }
        return shown;
    }

    private static String metadata(ImageReader reader, int index) throws IOException {
        var metadata = reader.getImageMetadata(index);
        return metadata == null ? "none" : text(metadata.getAsTree(metadata.getNativeMetadataFormatName()));
    }

    private static String text(org.w3c.dom.Node node) {
        var text = new StringBuilder("<").append(node.getNodeName());
        var attributes = node.getAttributes();
        for (var index = 0; attributes != null && index < attributes.getLength(); index++) {
            text.append(' ').append(attributes.item(index).getNodeName()).append('=')
                    .append(attributes.item(index).getNodeValue());
        }
        if (node instanceof javax.imageio.metadata.IIOMetadataNode own && own.getUserObject() instanceof byte[] data) {
            text.append(' ').append(java.util.Arrays.hashCode(data));
        }
        for (var child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
            text.append(text(child));
        }
        return text.append('>').toString();
    }

    private static String describe(BufferedImage image) {
        if (image == null) {
            return "null";
        }
        var checksum = new CRC32();
        var raster = image.getRaster();
        var samples = raster.getPixels(raster.getMinX(), raster.getMinY(), raster.getWidth(), raster.getHeight(),
                (int[]) null);
        var bytes = ByteBuffer.allocate(samples.length * Integer.BYTES);
        bytes.asIntBuffer().put(samples);
        checksum.update(bytes);
        return image.getWidth() + "x" + image.getHeight() + " type " + image.getType() + " "
                + image.getColorModel().getPixelSize() + " bits " + Long.toHexString(checksum.getValue());
    }

    private static String brief(String text) {
        return text == null || text.length() < 300 ? text : text.substring(0, 300) + "...";
    }

    /** One call of a reader; the numbers are turned into what the picture allows. */
    private record Operation(String name, int index, int first, int second) {
        static Operation draw(Random random) {
            var names = List.of("read", "read", "subsample", "region", "thumbnail", "metadata", "size", "tile",
                    "other-file");
            return new Operation(names.get(random.nextInt(names.size())), random.nextInt(Albums.PICTURES),
                    1 + random.nextInt(7), 1 + random.nextInt(7));
        }
    }

    private static final Operation READ = new Operation("read", 0, 1, 1);

    private static void sequence(Stills.Image image, CaseRun run) throws Exception {
        var path = Corpus.file(image.width(Stills.SMALL));
        var other = Corpus.file(image.width(Stills.SMALL / 2));
        try (var ways = new Ways(path)) {
            for (var opener : List.<Map.Entry<String, Throwing.Supplier<ImageInputStream>>>of(
                    Map.entry("file", () -> ImageIO.createImageInputStream(path.toFile())),
                    Map.entry("stream", () -> new MemoryCacheImageInputStream(ways.reluctant())))) {
                Programs.check(run, opener.getKey(), PROGRAMS, OPERATIONS, Operation::draw,
                        program -> execute(opener.getValue(), path, other, program));
            }
        }
    }

    private static String execute(Throwing.Supplier<ImageInputStream> open, Path path, Path other,
                                  List<Operation> program) throws Exception {
        var input = open.get();
        var reader = reader(input);
        try {
            reader.setInput(input);
            for (var operation : program) {
                if (operation.name().equals("other-file")) {
                    // the reader goes on to a smaller picture and comes back
                    var there = "";
                    try (var second = ImageIO.createImageInputStream(other.toFile())) {
                        reader.setInput(second);
                        there = apply(reader, READ);
                    }
                    input.close();
                    input = open.get();
                    reader.setInput(input);
                    var expected = fresh(other, READ);
                    if (!expected.equals(there)) {
                        return operation + " gives " + brief(there) + ", a fresh reader " + brief(expected);
                    }
                    continue;
                }
                var actual = apply(reader, operation);
                var expected = fresh(path, operation);
                if (!expected.equals(actual)) {
                    return operation + " gives " + brief(actual) + ", a fresh reader " + brief(expected);
                }
            }
            return null;
        } finally {
            reader.dispose();
            input.close();
        }
    }

    private static String fresh(Path path, Operation operation) throws IOException {
        try (var input = ImageIO.createImageInputStream(path.toFile())) {
            var reader = reader(input);
            try {
                reader.setInput(input);
                return apply(reader, operation);
            } finally {
                reader.dispose();
            }
        }
    }

    private static String apply(ImageReader reader, Operation operation) throws IOException {
        try {
            var index = operation.index() % reader.getNumImages(true);
            var width = reader.getWidth(index);
            var height = reader.getHeight(index);
            return switch (operation.name()) {
                case "read" -> describe(reader.read(index));
                case "subsample" -> {
                    var param = new ImageReadParam();
                    param.setSourceSubsampling(operation.first(), operation.second(), 0, 0);
                    yield describe(reader.read(index, param));
                }
                case "region" -> {
                    var param = new ImageReadParam();
                    param.setSourceRegion(new Rectangle(width / (operation.first() + 1), height / (operation.second()
                            + 1), 1 + width / 8, 1 + height / 8));
                    yield describe(reader.read(index, param));
                }
                case "thumbnail" -> {
                    var count = reader.readerSupportsThumbnails() ? reader.getNumThumbnails(index) : 0;
                    yield count == 0 ? "none" : describe(reader.readThumbnail(index, 0));
                }
                case "metadata" -> metadata(reader, index);
                case "tile" -> describe(reader.readTile(index, 0, 0));
                default -> width + "x" + height + " " + reader.isImageTiled(index);
            };
        } catch (IIOException refused) {
            return "refused: " + refused.getClass().getSimpleName();
        }
    }
}
