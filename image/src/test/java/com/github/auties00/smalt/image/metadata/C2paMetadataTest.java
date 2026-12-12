package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.jxl.JxlEncoder;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.image.PictureDump;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers the C2PA Content Credentials of {@link ImageMetadata#c2pa()} and their edits through
 * {@link ImageMetadataEdit.Builder#c2pa(C2paManifestStore)}.
 *
 * <p>The vectors are signed by c2patool 0.27.23, the command line tool of the C2PA reference implementation
 * (tools/testdata/c2pa/make-vectors.py), and two c2pa-rs fixtures; each comes with c2patool's detailed report, the
 * reference for the decoded manifests, claims and CBOR assertions. exiftool reads the JUMBF tree of the files Smalt
 * reads and writes. Removing the store from a signed file must give back c2patool's unsigned input byte for byte, and
 * embedding the store in that input must give back the signed file byte for byte, which c2patool validated: the
 * store sits where the reference implementation puts it, so its hard binding holds.
 */
@DisplayName("C2PA manifest stores")
class C2paMetadataTest {
    /**
     * The formats c2patool signs.
     */
    private static final List<String> SIGNED = List.of("jpg", "png", "webp", "gif", "tiff", "heic", "avif", "jxl");

    private static byte[] vector(String name) throws IOException {
        return Files.readAllBytes(Conformance.vector(name));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> report(String name) throws IOException {
        return (Map<String, Object>) Json.parse(new String(vector(name + ".json"), StandardCharsets.UTF_8));
    }

    @Nested
    @DisplayName("reading")
    class Reading {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"c2pa-c2patool-signed.jpg", "c2pa-c2patool-signed.png", "c2pa-c2patool-signed.webp",
                "c2pa-c2patool-signed.gif", "c2pa-c2patool-signed.tiff", "c2pa-c2patool-signed.heic",
                "c2pa-c2patool-signed.avif", "c2pa-c2patool-signed.jxl", "c2pa-c2patool-signed-large.jpg",
                "c2pa-c2patool-signed-large.png", "c2pa-rs-CA.jpg", "c2pa-rs-CACA.jpg"})
        @DisplayName("decodes the manifests c2patool reports")
        void againstC2patool(String name) throws IOException, MediaException, InterruptedException {
            var store = ImageMetadata.read(vector(name)).c2pa().orElseThrow(() -> new AssertionError(name + ": no store"));
            var report = report(name);
            assertEquals(report.get("active_manifest"), store.activeManifest().orElseThrow().label(), name);
            @SuppressWarnings("unchecked")
            var manifests = (Map<String, Object>) report.get("manifests");
            assertEquals(manifests.keySet(), new LinkedHashSet<>(store.manifests().stream().map(C2paManifest::label).toList()),
                    name);
            for (var manifest : store.manifests()) {
                @SuppressWarnings("unchecked")
                var expected = (Map<String, Object>) manifests.get(manifest.label());
                // c2patool adds the version the claim's label gives to the fields of the claim
                @SuppressWarnings("unchecked")
                var claim = new LinkedHashMap<>((Map<String, Object>) expected.get("claim"));
                assertEquals((long) manifest.claimVersion(), claim.remove("claim_version"), name + " claim version");
                assertEquals(claim, json(manifest.claim().orElseThrow()), name + " claim");
                @SuppressWarnings("unchecked")
                var assertions = (Map<String, Object>) expected.get("assertion_store");
                assertEquals(assertions.keySet(), new LinkedHashSet<>(manifest.assertionLabels()), name + " assertions");
                var decoded = 0;
                for (var label : manifest.assertionLabels()) {
                    var data = manifest.assertionData(label);
                    if (data.isPresent()) {
                        assertEquals(assertions.get(label), json(data.get()), name + " " + label);
                        decoded++;
                    }
                }
                assertTrue(decoded > 0, name + ": no CBOR assertion");
                assertTrue(manifest.signature().isPresent(), name + " signature");
                assertEquals(generator(claim), manifest.claimGenerator().orElseThrow(), name + " generator");
            }
        }

        /** {@return the claim generator a c2patool report gives: claim_generator, or the first claim_generator_info} */
        private static String generator(Map<String, Object> claim) {
            if (claim.get("claim_generator") instanceof String generator) {
                return generator;
            }
            var info = claim.get("claim_generator_info");
            var first = (Map<?, ?>) (info instanceof List<?> list ? list.getFirst() : info);
            return first.get("name") + " " + first.get("version");
        }

        @Test
        @DisplayName("records the title and instance identifier of the claim")
        void claimFields() throws IOException, MediaException, InterruptedException {
            var manifest = ImageMetadata.read(vector("c2pa-c2patool-signed.png")).c2pa().orElseThrow().activeManifest()
                    .orElseThrow();
            assertEquals(2, manifest.claimVersion());
            assertEquals("Smalt C2PA vector", manifest.title().orElseThrow());
            assertEquals("smalt-test-vectors 1.0", manifest.claimGenerator().orElseThrow());
            assertTrue(manifest.instanceId().orElseThrow().startsWith("xmp:iid:"));
            assertFalse(manifest.isUpdate());
            assertEquals(List.of("c2pa.thumbnail.claim", "c2pa.actions.v2", "c2pa.hash.data"), manifest.assertionLabels());
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"c2pa-c2patool-signed.jpg", "c2pa-c2patool-signed.png", "c2pa-c2patool-signed.webp",
                "c2pa-c2patool-signed.gif", "c2pa-c2patool-signed.tiff", "c2pa-c2patool-signed.heic",
                "c2pa-c2patool-signed.jxl", "c2pa-c2patool-signed-large.jpg", "c2pa-rs-CACA.jpg"})
        @DisplayName("parses the JUMBF tree exiftool reads")
        void againstExiftool(String name) throws IOException, MediaException, InterruptedException {
            Oracle.assume(Oracle.Tool.EXIFTOOL);
            var path = Conformance.vector(name);
            var metadata = ImageMetadata.read(path);
            assertEquals(exiftoolLabels(path.toString()), labels(metadata.jumbf()), name);
        }

        @Test
        @DisplayName("leaves out a store whose superbox is cut short")
        void truncatedStore() throws IOException, MediaException, InterruptedException {
            var png = vector("c2pa-c2patool-signed.png");
            // the caBX chunk follows IHDR; shrink the length of its superbox by one byte
            var lbox = 33 + 8;
            var length = ((png[lbox] & 0xFF) << 24 | (png[lbox + 1] & 0xFF) << 16 | (png[lbox + 2] & 0xFF) << 8
                    | (png[lbox + 3] & 0xFF)) + 1;
            png[lbox] = (byte) (length >>> 24);
            png[lbox + 1] = (byte) (length >>> 16);
            png[lbox + 2] = (byte) (length >>> 8);
            png[lbox + 3] = (byte) length;
            var metadata = ImageMetadata.read(png);
            assertTrue(metadata.c2pa().isEmpty());
            assertTrue(metadata.jumbf().isEmpty());
        }

        @Test
        @DisplayName("parses a sidecar store and rejects other boxes")
        void sidecar() throws IOException, MediaException, InterruptedException {
            var store = ImageMetadata.read(vector("c2pa-rs-CACA.jpg")).c2pa().orElseThrow();
            var copy = C2paManifestStore.parse(store.toByteArray());
            assertEquals(store, copy);
            assertEquals(2, copy.manifests().size());
            assertEquals(copy.manifests().getLast(), copy.activeManifest().orElseThrow());
            assertEquals(copy.manifests().getFirst(), copy.manifest(copy.manifests().getFirst().label()).orElseThrow());
            var bytes = store.toByteArray();
            assertThrows(MediaException.Malformed.class, () -> C2paManifestStore.parse(Arrays.copyOf(bytes, bytes.length - 1)));
            var claim = store.activeManifest().orElseThrow().box().superboxes().getFirst();
            assertThrows(MediaException.Malformed.class, () -> C2paManifestStore.of(claim));
        }
    }

    @Nested
    @DisplayName("editing")
    class Editing {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"jpg", "png", "webp", "gif", "jxl"})
        @DisplayName("removing the store gives back c2patool's input, embedding it gives back the signed file")
        void referenceLayout(String extension) throws IOException, MediaException, InterruptedException {
            var input = vector("c2pa-c2patool-input." + extension);
            for (var signedName : signedNames(extension)) {
                var signed = vector(signedName);
                var store = ImageMetadata.read(signed).c2pa().orElseThrow();
                var stripped = ImageMetadataEditor.apply(signed, ImageMetadataEdit.builder().removeC2pa().build());
                assertArrayEquals(input, stripped, signedName + " without its store");
                var embedded = ImageMetadataEditor.apply(input, ImageMetadataEdit.builder().c2pa(store).build());
                assertArrayEquals(signed, embedded, signedName + " rebuilt");
                assertSame(signed, ImageMetadataEditor.apply(signed, ImageMetadataEdit.builder().c2pa(store).build()));
            }
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"heic", "avif", "tiff"})
        @DisplayName("removes and embeds the store with the image unchanged")
        void relocatingFormats(String extension) throws IOException, MediaException, InterruptedException {
            var input = vector("c2pa-c2patool-input." + extension);
            var signed = vector("c2pa-c2patool-signed." + extension);
            var store = ImageMetadata.read(signed).c2pa().orElseThrow();
            var pixels = image(input);
            assertEquals(pixels, image(signed), "the signed file");
            if (extension.equals("tiff")) {
                // the directory of the store ends the chain, but is no page
                try (var pages = Images.openPages(MediaSource.of(signed))) {
                    assertEquals(1, pages.pageCount());
                }
            }
            var stripped = ImageMetadataEditor.apply(signed, ImageMetadataEdit.builder().removeC2pa().build());
            assertTrue(ImageMetadata.read(stripped).c2pa().isEmpty());
            assertEquals(pixels, image(stripped));
            var embedded = ImageMetadataEditor.apply(input, ImageMetadataEdit.builder().c2pa(store).build());
            assertEquals(store, ImageMetadata.read(embedded).c2pa().orElseThrow());
            assertEquals(pixels, image(embedded));
            var replaced = ImageMetadataEditor.apply(embedded, ImageMetadataEdit.builder().c2pa(otherStore()).build());
            assertEquals(otherStore(), ImageMetadata.read(replaced).c2pa().orElseThrow());
            assertEquals(pixels, image(replaced));
            if (Oracle.find(Oracle.Tool.EXIFTOOL).isPresent()) {
                var name = "c2pa-embedded." + extension;
                MetadataSupport.save(name, embedded);
                assertEquals(labels(List.of(store.box())), exiftoolLabels(MetadataSupport.directory().resolve(name).toString()));
                assertEquals(MetadataSupport.exiftoolWarnings(input, "c2pa-input." + extension),
                        MetadataSupport.exiftoolWarnings(embedded, name));
            }
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"jpeg", "png", "webp", "webp-lossless", "gif", "tiff", "bigtiff", "jxl",
                "jxl-codestream", "heic"})
        @DisplayName("embeds, replaces and removes a store in every format that holds one, the image kept")
        void everyFormat(String kind) throws IOException, MediaException.Unsupported, MediaException,
                InterruptedException {
            var image = switch (kind) {
                case "jpeg" -> MetadataSupport.jpeg();
                case "png" -> MetadataSupport.png();
                case "webp" -> MetadataSupport.webp();
                case "webp-lossless" -> MetadataSupport.webpLossless();
                case "gif" -> MetadataSupport.gif();
                case "tiff" -> TiffStructure.build(true, false, List.of(List.of(), List.of()));
                case "bigtiff" -> TiffStructure.build(false, true, List.of(List.of(), List.of()));
                case "jxl" -> vector("c2pa-c2patool-input.jxl");
                case "jxl-codestream" -> JxlEncoder.encode(MetadataSupport.picture());
                default -> vector("c2pa-c2patool-input.heic");
            };
            var first = C2paManifestStore.parse(MetadataSeeds.c2paStore("first"));
            var second = C2paManifestStore.parse(MetadataSeeds.c2paStore("a longer second title"));
            var pixels = image(image);
            var embedded = ImageMetadataEditor.apply(image, ImageMetadataEdit.builder().c2pa(first).build());
            assertEquals(first, ImageMetadata.read(embedded).c2pa().orElseThrow(), kind);
            assertEquals(pixels, image(embedded), kind);
            var replaced = ImageMetadataEditor.apply(embedded, ImageMetadataEdit.builder().c2pa(second).build());
            assertEquals(second, ImageMetadata.read(replaced).c2pa().orElseThrow(), kind);
            assertEquals(pixels, image(replaced), kind);
            var removed = ImageMetadataEditor.apply(replaced, ImageMetadataEdit.builder().removeC2pa().build());
            assertTrue(ImageMetadata.read(removed).c2pa().isEmpty(), kind);
            assertTrue(ImageMetadata.read(removed).jumbf().isEmpty(), kind);
            assertEquals(pixels, image(removed), kind);
            if (Oracle.find(Oracle.Tool.EXIFTOOL).isPresent()) {
                var name = "c2pa-every-" + kind + "." + ImageMetadata.read(image).format().name().toLowerCase(Locale.ROOT);
                MetadataSupport.save(name, replaced);
                assertEquals(labels(List.of(second.box())),
                        exiftoolLabels(MetadataSupport.directory().resolve(name).toString()), kind);
                assertEquals(MetadataSupport.exiftoolWarnings(image, "c2pa-before-" + name),
                        MetadataSupport.exiftoolWarnings(replaced, name), kind);
            }
        }

        @Test
        @DisplayName("decodes a store built by hand")
        void handMade() throws MediaException {
            var store = C2paManifestStore.parse(MetadataSeeds.c2paStore("built"));
            var manifest = store.activeManifest().orElseThrow();
            assertEquals("urn:c2pa:00000000-0000-0000-0000-000000000000", manifest.label());
            assertEquals(2, manifest.claimVersion());
            assertEquals("built", manifest.title().orElseThrow());
            assertEquals("smalt", manifest.claimGenerator().orElseThrow());
            assertEquals(Map.of("actions", List.of()), manifest.assertionData("c2pa.actions.v2").orElseThrow());
            assertEquals(List.of("c2pa.actions.v2"), manifest.assertionLabels());
            assertTrue(manifest.assertionData("missing").isEmpty());
            assertEquals("c2pa", store.box().label().orElseThrow());
            assertTrue(store.box().requestable());
            assertTrue(store.box().id().isEmpty());
            assertTrue(store.box().signature().isEmpty());
        }

        @Test
        @DisplayName("the hard binding of a store re-embedded in its JPEG still matches")
        void dataHash() throws IOException, MediaException, NoSuchAlgorithmException, InterruptedException {
            var input = vector("c2pa-c2patool-input.jpg");
            var store = ImageMetadata.read(vector("c2pa-c2patool-signed-large.jpg")).c2pa().orElseThrow();
            var embedded = ImageMetadataEditor.apply(input, ImageMetadataEdit.builder().c2pa(store).build());
            @SuppressWarnings("unchecked")
            var binding = (Map<String, Object>) store.activeManifest().orElseThrow().assertionData("c2pa.hash.data")
                    .orElseThrow();
            var digest = MessageDigest.getInstance("SHA-256");
            var position = 0;
            for (var exclusion : (List<?>) binding.get("exclusions")) {
                var start = ((Long) ((Map<?, ?>) exclusion).get("start")).intValue();
                var length = ((Long) ((Map<?, ?>) exclusion).get("length")).intValue();
                digest.update(embedded, position, start - position);
                position = start + length;
            }
            digest.update(embedded, position, embedded.length - position);
            assertArrayEquals((byte[]) binding.get("hash"), digest.digest());
        }

        @Test
        @DisplayName("strips the store with the other metadata and keeps it when only other metadata goes")
        void stripping() throws IOException, MediaException, InterruptedException {
            var signed = vector("c2pa-c2patool-signed.png");
            assertTrue(ImageMetadata.read(ImageMetadataEditor.stripAll(signed)).c2pa().isEmpty());
            var other = ImageMetadataEditor.apply(signed, ImageMetadataEdit.builder().removeOtherMetadata(true).build());
            assertTrue(ImageMetadata.read(other).c2pa().isPresent());
            var gif = vector("c2pa-c2patool-signed.gif");
            var gifOther = ImageMetadataEditor.apply(gif, ImageMetadataEdit.builder().removeOtherMetadata(true).build());
            assertTrue(ImageMetadata.read(gifOther).c2pa().isPresent());
        }

        @Test
        @DisplayName("refuses a store in a format that cannot hold one")
        void unsupportedFormat() throws IOException, MediaException, InterruptedException {
            var store = ImageMetadata.read(vector("c2pa-c2patool-signed.png")).c2pa().orElseThrow();
            var bmp = Fixtures.read(Fixtures.testImage("bmp", 16, 16, List.of()));
            assertThrows(MediaException.Unsupported.class,
                    () -> ImageMetadataEditor.apply(bmp, ImageMetadataEdit.builder().c2pa(store).build()));
            assertSame(bmp, ImageMetadataEditor.apply(bmp, ImageMetadataEdit.builder().removeC2pa().build()));
        }

        /**
         * {@return the decoded picture of an image, or for HEIC and AVIF, whose decoders live in other modules, the
         * payloads of its top-level mdat boxes, which hold the coded image}
         */
        private static String image(byte[] image) throws IOException, MediaException, InterruptedException {
            var format = Images.detect(MediaSource.of(image)).orElseThrow();
            if (format != ImageFormat.HEIC && format != ImageFormat.AVIF) {
                return PictureDump.picture(Images.decode(MediaSource.of(image)).picture());
            }
            var out = new StringBuilder();
            var position = 0;
            while (position + 8 <= image.length) {
                var size = (int) ByteArrays.u32be(image, position);
                if (new String(image, position + 4, 4, StandardCharsets.ISO_8859_1).equals("mdat")) {
                    out.append(HexFormat.of().formatHex(image, position + 8, position + size));
                }
                position += size;
            }
            return out.toString();
        }

        private static List<String> signedNames(String extension) {
            return extension.equals("jpg") || extension.equals("png")
                    ? List.of("c2pa-c2patool-signed." + extension, "c2pa-c2patool-signed-large." + extension)
                    : List.of("c2pa-c2patool-signed." + extension);
        }

        private static C2paManifestStore otherStore() throws IOException, MediaException, InterruptedException {
            return ImageMetadata.read(vector("c2pa-rs-CA.jpg")).c2pa().orElseThrow();
        }
    }

    /** {@return the JUMDLabel values exiftool reads from a file, in its order} */
    private static List<String> exiftoolLabels(String file) throws IOException {
        var output = new String(Oracle.run(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1),
                List.of("-a", "-s", "-charset", "UTF8", "-JUMBF:JUMDLabel", file)), StandardCharsets.UTF_8);
        var labels = new ArrayList<String>();
        for (var line : output.split("\\R")) {
            var colon = line.indexOf(':');
            if (line.startsWith("JUMDLabel") && colon > 0) {
                labels.add(line.substring(colon + 1).trim());
            }
        }
        return labels;
    }

    /** {@return the labels of a JUMBF tree, depth first} */
    private static List<String> labels(List<JumbfBox> boxes) {
        var labels = new ArrayList<String>();
        for (var box : boxes) {
            box.label().ifPresent(labels::add);
            labels.addAll(labels(box.superboxes()));
        }
        return labels;
    }

    /** {@return a decoded CBOR value as c2patool prints it: byte strings in base64, integers as numbers} */
    private static Object json(Object value) {
        return switch (value) {
            case byte[] bytes -> Base64.getEncoder().encodeToString(bytes);
            case Map<?, ?> map -> {
                var result = new LinkedHashMap<String, Object>();
                map.forEach((key, entry) -> result.put((String) key, json(entry)));
                yield result;
            }
            case List<?> list -> list.stream().map(C2paMetadataTest::json).toList();
            case BigInteger integer -> integer;
            case null -> null;
            default -> value;
        };
    }

    /**
     * A JSON reader for the c2patool reports: objects become maps, arrays lists, integers {@link Long}, other numbers
     * {@link Double}.
     */
    private static final class Json {
        private final String text;
        private int position;

        private Json(String text) {
            this.text = text;
        }

        static Object parse(String text) {
            var json = new Json(text);
            var value = json.value();
            json.skip();
            assertEquals(text.length(), json.position, "trailing JSON");
            return value;
        }

        private void skip() {
            while (position < text.length() && Character.isWhitespace(text.charAt(position))) {
                position++;
            }
        }

        private Object value() {
            skip();
            var c = text.charAt(position);
            switch (c) {
                case '{' -> {
                    position++;
                    var map = new LinkedHashMap<String, Object>();
                    skip();
                    if (text.charAt(position) == '}') {
                        position++;
                        return map;
                    }
                    while (true) {
                        skip();
                        var key = string();
                        skip();
                        position++;
                        map.put(key, value());
                        skip();
                        if (text.charAt(position++) == '}') {
                            return map;
                        }
                    }
                }
                case '[' -> {
                    position++;
                    var list = new ArrayList<>();
                    skip();
                    if (text.charAt(position) == ']') {
                        position++;
                        return list;
                    }
                    while (true) {
                        list.add(value());
                        skip();
                        if (text.charAt(position++) == ']') {
                            return list;
                        }
                    }
                }
                case '"' -> {
                    return string();
                }
                default -> {
                    if (text.startsWith("true", position)) {
                        position += 4;
                        return Boolean.TRUE;
                    }
                    if (text.startsWith("false", position)) {
                        position += 5;
                        return Boolean.FALSE;
                    }
                    if (text.startsWith("null", position)) {
                        position += 4;
                        return null;
                    }
                    var start = position;
                    while (position < text.length() && "+-0123456789.eE".indexOf(text.charAt(position)) >= 0) {
                        position++;
                    }
                    var number = text.substring(start, position);
                    return number.contains(".") || number.contains("e") || number.contains("E")
                            ? (Object) Double.parseDouble(number) : (Object) Long.parseLong(number);
                }
            }
        }

        private String string() {
            position++;
            var out = new StringBuilder();
            while (true) {
                var c = text.charAt(position++);
                if (c == '"') {
                    return out.toString();
                }
                if (c != '\\') {
                    out.append(c);
                    continue;
                }
                var escape = text.charAt(position++);
                switch (escape) {
                    case 'n' -> out.append('\n');
                    case 't' -> out.append('\t');
                    case 'r' -> out.append('\r');
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'u' -> {
                        out.append((char) Integer.parseInt(text.substring(position, position + 4), 16));
                        position += 4;
                    }
                    default -> out.append(escape);
                }
            }
        }
    }
}
