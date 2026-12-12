package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reads the images of TTML documents of the IMSC image profile (IMSC 1.0.1 {@code smpte:backgroundImage}, IMSC 1.1
 * {@code image}) and of SMPTE-TT as bitmap cues.
 *
 * <p>The image documents of the W3C IMSC test suite are read with their images beside them: every cue must show the
 * image imscJS shows, at the times and in the region it computes ({@code imsc-styles.tsv}, see
 * {@code ImscStylesConformanceTest}), with the pixels libpng decodes from the image file. The other
 * ways an image reaches a document (embedded in {@code smpte:image}, a TTML2 resource or a {@code data:} URI,
 * following the document in an MP4 sample) must give the same pixels.
 */
@DisplayName("TTML image profile")
class TtmlImageProfileTest {
    private static final String VECTOR = "imsc-tests-b7f88fe.zip";

    private static final String PREFIX = "imsc-tests-b7f88fee6a181126931a254408440f38d8985224/";

    private static final Path REFERENCE = Path.of("src", "test", "resources", "subtitle", "imsc-styles.tsv");

    private static final Pattern EXTENT = Pattern.compile("<tt[^>]*\\stts:extent=\"\\s*(\\d+)px\\s+(\\d+)px\\s*\"");

    private static final String IMAGE = "imsc1_1/ttml/image/image001-img.png";

    private static final String HEAD = "<tt xmlns=\"http://www.w3.org/ns/ttml\" "
            + "xmlns:tts=\"http://www.w3.org/ns/ttml#styling\" xmlns:ttp=\"http://www.w3.org/ns/ttml#parameter\" "
            + "xmlns:itts=\"http://www.w3.org/ns/ttml/profile/imsc1#styling\" ";

    /** Extracts the suite into the cache, once, and returns its root. */
    private static synchronized Path suite() throws IOException {
        var root = Conformance.cache("imsc-tests-b7f88fe");
        var marker = root.resolve(".complete");
        if (Files.exists(marker)) {
            return root.resolve(PREFIX);
        }
        try (var zip = new ZipInputStream(Conformance.open(Conformance.vector(VECTOR)))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                var target = root.resolve(entry.getName()).normalize();
                assertTrue(target.startsWith(root), entry.getName());
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.write(target, zip.readAllBytes());
                }
            }
        }
        Files.writeString(marker, "");
        return root.resolve(PREFIX);
    }

    /** Decodes a PNG datastream with libpng (the smalt-pngdump oracle), as straight-alpha 8-bit RGBA bytes. */
    private static byte[] reference(byte[] png) throws IOException {
        var file = Files.createTempFile(Conformance.cache("ttml-image-profile"), "image", ".png");
        try {
            Files.write(file, png);
            var pixels = Oracle.run(Oracle.Tool.PNGDUMP, Duration.ofMinutes(1), List.of("pixels", file.toString()));
            assertEquals((long) width(png) * height(png) * 4, pixels.length, "an 8-bit image expands to RGBA");
            return pixels;
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static int width(byte[] png) {
        return ByteBuffer.wrap(png, 16, 4).getInt();
    }

    private static int height(byte[] png) {
        return ByteBuffer.wrap(png, 20, 4).getInt();
    }

    /** Returns the pixels of a picture without row padding. */
    private static byte[] pixels(RgbaPicture picture) {
        var out = new byte[picture.width() * picture.height() * 4];
        for (var row = 0; row < picture.height(); row++) {
            System.arraycopy(picture.pixels(), row * picture.stride(), out, row * picture.width() * 4,
                    picture.width() * 4);
        }
        return out;
    }

    private static List<BitmapCue> read(byte[] document, DataReferenceResolver resolver) throws IOException,
            MediaException, InterruptedException {
        return Subtitles.readBitmaps(MediaSource.of(document), SubtitleReaderOptions.builder()
                .dataReferences(resolver).build());
    }

    @TestFactory
    @DisplayName("every image document of the W3C suite shows its images where and when imscJS shows them")
    Stream<DynamicTest> suiteDocuments() throws IOException {
        var expected = new LinkedHashMap<String, List<String[]>>();
        for (var line : Files.readAllLines(REFERENCE, StandardCharsets.UTF_8)) {
            if (line.startsWith("I\t")) {
                var fields = line.split("\t", -1);
                expected.computeIfAbsent(fields[1], ignored -> new ArrayList<>()).add(fields);
            }
        }
        assertEquals(7, expected.size(), "the image documents of the suite");
        var root = suite();
        var tests = new ArrayList<DynamicTest>();
        for (var entry : expected.entrySet()) {
            tests.add(DynamicTest.dynamicTest(entry.getKey(), () -> {
                var file = root.resolve(entry.getKey());
                var text = Files.readString(file, StandardCharsets.UTF_8);
                var matcher = EXTENT.matcher(text);
                assertTrue(matcher.find(), "the image profile gives the root extent in pixels");
                var width = Integer.parseInt(matcher.group(1));
                var height = Integer.parseInt(matcher.group(2));
                var cues = read(Files.readAllBytes(file), DataReferenceResolver.directory(file.getParent()));
                assertEquals(entry.getValue().size(), cues.size(), "one cue per image shown");
                for (var index = 0; index < cues.size(); index++) {
                    var fields = entry.getValue().get(index);
                    var cue = cues.get(index);
                    assertEquals(Long.parseLong(fields[2]), cue.startMicros());
                    assertEquals(Long.parseLong(fields[3]), cue.endMicros());
                    assertEquals(width, cue.canvasWidth());
                    assertEquals(height, cue.canvasHeight());
                    assertEquals(Boolean.parseBoolean(fields[9]), cue.forced());
                    assertEquals(1, cue.regions().size());
                    var region = cue.regions().getFirst();
                    assertEquals(Math.round(Double.parseDouble(fields[4]) * width), region.x(), 1.0);
                    assertEquals(Math.round(Double.parseDouble(fields[5]) * height), region.y(), 1.0);
                    var png = Files.readAllBytes(file.resolveSibling(fields[8]));
                    assertEquals(Math.round(Double.parseDouble(fields[6]) * width), region.width(), 1.0);
                    assertEquals(Math.round(Double.parseDouble(fields[7]) * height), region.height(), 1.0);
                    if (width(png) == region.width() && height(png) == region.height()) {
                        assertArrayEquals(reference(png), pixels(region.picture()), "the pixels of " + fields[8]);
                    }
                }
            }));
        }
        return tests.stream();
    }

    @Test
    @DisplayName("embedded images (smpte:image, a TTML2 resource, a data: URI) decode to the image's pixels")
    void embedded() throws IOException, MediaException, InterruptedException {
        var png = Files.readAllBytes(suite().resolve(IMAGE));
        var base64 = Base64.getMimeEncoder().encodeToString(png);
        var expected = reference(png);
        var documents = List.of(
                HEAD + "xmlns:smpte=\"http://www.smpte-ra.org/schemas/2052-1/2010/smpte-tt\" tts:extent=\"1280px 720px\">"
                        + "<head><metadata><smpte:image xml:id=\"logo\" imagetype=\"PNG\" encoding=\"Base64\">" + base64
                        + "</smpte:image></metadata><layout><region xml:id=\"r\" tts:origin=\"100px 500px\" "
                        + "tts:extent=\"640px 120px\"/></layout></head><body><div region=\"r\" begin=\"1s\" end=\"2s\" "
                        + "smpte:backgroundImage=\"#logo\"/></body></tt>",
                HEAD + "xmlns:smpte=\"http://www.smpte-ra.org/schemas/2052-1/2013/smpte-tt\" tts:extent=\"1280px 720px\">"
                        + "<head><metadata><smpte:image xml:id=\"logo\" imageType=\"PNG\" encoding=\"Base64\">" + base64
                        + "</smpte:image></metadata><layout><region xml:id=\"r\" tts:origin=\"100px 500px\" "
                        + "tts:extent=\"640px 120px\"/></layout></head><body><div region=\"r\" begin=\"1s\" end=\"2s\" "
                        + "smpte:backgroundImage=\"#logo\"/></body></tt>",
                HEAD + "tts:extent=\"1280px 720px\"><head><resources><data xml:id=\"logo\" type=\"image/png\" "
                        + "encoding=\"base64\">" + base64 + "</data></resources><layout><region xml:id=\"r\" "
                        + "tts:origin=\"100px 500px\" tts:extent=\"640px 120px\"/></layout></head><body>"
                        + "<div region=\"r\" begin=\"1s\" end=\"2s\"><image src=\"#logo\" type=\"image/png\"/></div>"
                        + "</body></tt>",
                HEAD + "tts:extent=\"1280px 720px\"><head><layout><region xml:id=\"r\" tts:origin=\"100px 500px\" "
                        + "tts:extent=\"640px 120px\"/></layout></head><body><div region=\"r\" begin=\"1s\" end=\"2s\">"
                        + "<image src=\"data:image/png;base64," + Base64.getEncoder().encodeToString(png)
                        + "\" type=\"image/png\"/></div></body></tt>");
        for (var document : documents) {
            var cues = read(document.getBytes(StandardCharsets.UTF_8), DataReferenceResolver.none());
            assertEquals(1, cues.size(), document);
            var cue = cues.getFirst();
            assertEquals(1_000_000, cue.startMicros());
            assertEquals(2_000_000, cue.endMicros());
            assertEquals(1280, cue.canvasWidth());
            assertEquals(720, cue.canvasHeight());
            assertFalse(cue.forced());
            var region = cue.regions().getFirst();
            assertEquals(100, region.x());
            assertEquals(500, region.y());
            assertArrayEquals(expected, pixels(region.picture()));
        }
    }

    @Test
    @DisplayName("images following the document of an MP4 sample are its urn:mpeg:14496-30:subs resources")
    void mp4Samples() throws Exception {
        var png = Files.readAllBytes(suite().resolve(IMAGE));
        var document = (HEAD + "xmlns:smpte=\"http://www.smpte-ra.org/schemas/2052-1/2010/smpte-tt\" "
                + "tts:extent=\"1920px 1080px\"><head><layout>"
                + "<region xml:id=\"a\" tts:origin=\"0px 0px\" tts:extent=\"640px 120px\"/>"
                + "<region xml:id=\"b\" tts:origin=\"640px 960px\" tts:extent=\"640px 120px\" itts:forcedDisplay=\"true\"/>"
                + "</layout></head><body>"
                + "<div region=\"a\" begin=\"0s\" end=\"2s\" smpte:backgroundImage=\"urn:mpeg:14496-30:subs:1\"/>"
                + "<div region=\"b\" begin=\"1s\" end=\"2s\" smpte:backgroundImage=\"urn:mpeg:14496-30:subs:2\"/>"
                + "</body></tt>\n").getBytes(StandardCharsets.UTF_8);
        var sample = new ByteArrayOutputStream();
        sample.writeBytes(document);
        sample.writeBytes(png);
        sample.writeBytes(png);
        var track = DataTrack.builder().id(1).codec(Codec.TTML).timeBase(Rational.MILLISECONDS).build();
        var packet = new Packet(1, sample.toByteArray(), 0, 0, 2000, true);
        var expected = reference(png);

        var decoder = new BitmapSubtitleDecoder(track);
        var cues = new ArrayList<>(decoder.decode(packet));
        cues.addAll(decoder.flush());
        checkTwoImages(cues, expected);

        var file = MuxSupport.toMemory(List.<Track>of(track), List.of(packet), Mp4Muxer::new);
        checkTwoImages(Subtitles.readBitmaps(MediaSource.of(file)), expected);
        // the text decoder reads the document of the same sample, which has no text
        assertEquals(List.of(), new SubtitleDecoder(track).decodeAll(packet));
    }

    private static void checkTwoImages(List<BitmapCue> cues, byte[] expected) {
        assertEquals(2, cues.size());
        assertEquals(0, cues.get(0).startMicros());
        assertEquals(1_000_000, cues.get(0).endMicros());
        assertEquals(1, cues.get(0).regions().size());
        assertFalse(cues.get(0).forced(), "a screen with an image that is not forced is not forced");
        assertEquals(1_000_000, cues.get(1).startMicros());
        assertEquals(2_000_000, cues.get(1).endMicros());
        assertEquals(2, cues.get(1).regions().size());
        assertEquals(640, cues.get(1).regions().get(1).x());
        assertEquals(960, cues.get(1).regions().get(1).y());
        for (var region : cues.get(1).regions()) {
            assertArrayEquals(expected, pixels(region.picture()));
        }
    }

    @Test
    @DisplayName("forced display, and stretching an image to its region")
    void forcedAndStretched() throws IOException, MediaException, InterruptedException {
        var png = Files.readAllBytes(suite().resolve(IMAGE));
        var document = HEAD + "tts:extent=\"1280px 720px\"><head><layout><region xml:id=\"r\" "
                + "tts:origin=\"0px 0px\" tts:extent=\"320px 60px\" itts:forcedDisplay=\"true\"/></layout></head>"
                + "<body><div region=\"r\" begin=\"0s\" end=\"1s\"><image src=\"data:image/png;base64,"
                + Base64.getEncoder().encodeToString(png) + "\" type=\"image/png\"/></div></body></tt>";
        var cue = read(document.getBytes(StandardCharsets.UTF_8), DataReferenceResolver.none()).getFirst();
        assertTrue(cue.forced());
        var picture = cue.regions().getFirst().picture();
        assertEquals(320, picture.width());
        assertEquals(60, picture.height());
    }

    @Test
    @DisplayName("a document without regions or root extent shows its image over the whole canvas, the image's size")
    void defaultRegion() throws IOException, MediaException, InterruptedException {
        var png = Files.readAllBytes(suite().resolve(IMAGE));
        var document = HEAD + "xmlns:smpte=\"http://www.smpte-ra.org/schemas/2052-1/2010/smpte-tt\"><body>"
                + "<div begin=\"0s\" end=\"1s\" smpte:backgroundImage=\"data:image/png;base64,"
                + Base64.getEncoder().encodeToString(png) + "\"/></body></tt>";
        var cue = read(document.getBytes(StandardCharsets.UTF_8), DataReferenceResolver.none()).getFirst();
        assertEquals(width(png), cue.canvasWidth());
        assertEquals(height(png), cue.canvasHeight());
        assertEquals(0, cue.regions().getFirst().x());
        assertArrayEquals(reference(png), pixels(cue.regions().getFirst().picture()));
    }

    @Test
    @DisplayName("an image stored beside the document needs a resolver that supplies it")
    void unresolved() throws IOException, MediaException, InterruptedException {
        var file = suite().resolve("imsc1_1/ttml/image/image001.ttml");
        var data = Files.readAllBytes(file);
        var exception = assertThrows(MediaException.Unsupported.class, () -> read(data, DataReferenceResolver.none()));
        assertTrue(exception.getMessage().contains("image001-img.png"), exception.getMessage());
        assertEquals(1, read(data, DataReferenceResolver.directory(file.getParent())).size());
    }

    @Test
    @DisplayName("a text document has no images, and an image document no text")
    void textAndImagesApart() throws IOException, MediaException, InterruptedException {
        var root = suite();
        var text = Files.readAllBytes(root.resolve("imsc1/ttml/textOutline/TextOutline002.ttml"));
        assertEquals(List.of(), read(text, DataReferenceResolver.none()));
        var image = Files.readAllBytes(root.resolve("imsc1/ttml/altText/altText1.ttml"));
        assertEquals(List.of(), Subtitles.read(MediaSource.of(image)));
    }
}
