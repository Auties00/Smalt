package com.github.auties00.smalt.harness.privacy;

import com.github.auties00.smalt.testkit.harness.ExifTool;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The search for a position in bytes finds every form it is meant to find, and none in noise. */
@Tag("harness")
@Tag("harness-privacy")
@DisplayName("Privacy: the search for a position in a maker note")
class MakerNotesTest {
    /** A made-up position. */
    private static final MakerNotes.Position POSITION = new MakerNotes.Position(12.3456, 65.4321);

    @Test
    @DisplayName("finds a position as floats, scaled integers and rationals in both byte orders")
    void numbers() {
        for (var order : List.of(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)) {
            found(order, ByteBuffer::putDouble);
            found(order, (data, degrees) -> data.putFloat(degrees.floatValue()));
            found(order, (data, degrees) -> data.putDouble(minutes(degrees)));
            found(order, (data, degrees) -> data.putDouble(-degrees));
            for (var scale : List.of(1e5, 1e6, 1e7, 60e4, 3600e2, 3600e3, 0x1p31 / 180)) {
                found(order, (data, degrees) -> data.putInt((int) Math.round(degrees * scale)));
            }
            found(order, (data, degrees) -> data.putInt(degrees.intValue()).putInt(1)
                    .putInt((int) Math.round(degrees % 1 * 60 * 10_000)).putInt(10_000).putInt(0).putInt(1));
        }
    }

    @Test
    @DisplayName("finds a position as text")
    void texts() {
        for (var text : List.of("12.3456,65.4321", "N12.34560 E065.43210", "12,20.736N 65,25.926E",
                "12 deg 20' 44.16\" N, 65 deg 25' 55.56\" E", "1220.7360,N,06525.9260,E")) {
            assertEquals(1, MakerNotes.search(noise(text.getBytes(StandardCharsets.US_ASCII)), POSITION).stream()
                    .filter(at -> at >= 1000 && at < 1000 + text.length()).limit(1).count(), text);
        }
    }

    @Test
    @DisplayName("finds a position as text of two bytes a character, in both orders")
    void wide() {
        for (var charset : List.of(StandardCharsets.UTF_16LE, StandardCharsets.UTF_16BE)) {
            assertFalse(MakerNotes.search(noise("12.3456,65.4321".getBytes(charset)), POSITION).isEmpty(),
                    charset.toString());
        }
    }

    @Test
    @DisplayName("finds two exact numbers 900 bytes apart, and one number alone as a 64-bit float")
    void apart() {
        var data = ByteBuffer.allocate(1000).putInt(0, 123_456_000).putInt(900, 654_321_000);
        assertTrue(MakerNotes.search(noise(data.array()), POSITION).contains(1000));
        assertTrue(MakerNotes.search(noise(ByteBuffer.allocate(8).putDouble(POSITION.longitude()).array()), POSITION)
                .contains(1000));
    }

    @Test
    @DisplayName("city number 0 of a Pentax is Pago Pago, in the original and where an edit wrote it, and 0 elsewhere says nothing")
    void pagoPago() {
        for (var name : List.of("HometownCity", "DestinationCity")) {
            var tag = new ExifTool.Tag("MakerNotes", "Pentax", "Time", "Main", "", "JPEG-APP1-IFD0-ExifIFD-Pentax", name, "0");
            assertEquals(List.of(tag), PrivacyJudge.places(List.of(tag)));
            assertEquals(List.of(tag), PrivacyJudge.positions(List.of(tag)));
        }
        assertTrue(PrivacyJudge.places(List.of(new ExifTool.Tag("MakerNotes", "Canon", "Time", "Main", "", "JPEG-APP1-IFD0-ExifIFD-Canon",
                "TimeZoneCity", "0"))).isEmpty());
    }

    @Test
    @DisplayName("finds degrees and minutes as an integer, and the fixed point of ISO files")
    void minutes() {
        for (var pair : List.of(new int[]{12_207_360, 65_259_260}, new int[]{(int) (POSITION.latitude() * 65536),
                (int) (POSITION.longitude() * 65536)})) {
            assertTrue(MakerNotes.search(noise(ByteBuffer.allocate(8).putInt(pair[0]).putInt(pair[1]).array()), POSITION)
                    .contains(1000));
        }
    }

    @Test
    @DisplayName("finds each position of a route, wherever the others are gone, and none of a route elsewhere")
    void route() {
        var way = java.util.stream.IntStream.range(0, 500).mapToObj(i -> new MakerNotes.Position(12.3456 + i * 3e-5,
                65.4321 + i * 4e-5)).toList();
        for (var i : List.of(0, 1, 37, 250, 499)) {
            var data = ByteBuffer.allocate(20).putInt((int) Math.round(way.get(i).latitude() * 1e7)).putInt((int) Math.round(
                    way.get(i).longitude() * 1e7));
            assertEquals(java.util.Set.of(i), MakerNotes.route(noise(data.array()), way));
        }
        assertEquals(java.util.Set.of(), MakerNotes.route(noise(new byte[0]), way));
    }

    @Test
    @DisplayName("finds a route in each form of a number, in both byte orders")
    void routeForms() {
        for (var order : List.of(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)) {
            for (BiConsumer<ByteBuffer, Double> form : List.<BiConsumer<ByteBuffer, Double>>of(ByteBuffer::putDouble,
                    (data, degrees) -> data.putFloat(degrees.floatValue()), (data, degrees) -> data.putDouble(-minutes(degrees)),
                    (data, degrees) -> data.putInt((int) Math.round(degrees * 0x1p31 / 180)),
                    (data, degrees) -> data.putInt((int) Math.round(minutes(degrees) * 1e4)))) {
                var data = ByteBuffer.allocate(16).order(order);
                form.accept(data, POSITION.latitude());
                form.accept(data, POSITION.longitude());
                assertEquals(java.util.Set.of(0), MakerNotes.route(noise(java.util.Arrays.copyOf(data.array(),
                        data.position())), List.of(POSITION)));
            }
        }
    }

    @Test
    @DisplayName("does not take two numbers in different forms for a position")
    void forms() {
        assertTrue(MakerNotes.search(noise(ByteBuffer.allocate(8).putInt(12_345_600).putInt(654_321_000).array()),
                POSITION).isEmpty());
    }

    @Test
    @DisplayName("finds radians, 64-bit integers, rationals of other shapes, and numbers of protocol buffers")
    void further() {
        for (var order : List.of(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)) {
            found(order, (data, degrees) -> data.putDouble(Math.toRadians(degrees)));
            found(order, (data, degrees) -> data.putDouble(-Math.toRadians(degrees)));
            found(order, (data, degrees) -> data.putFloat((float) Math.toRadians(degrees)));
            found(order, (data, degrees) -> data.putLong(Math.round(degrees * 1e9)));
            found(order, (data, degrees) -> data.putInt((int) Math.round(degrees * 1e6)).putInt(1_000_000));
            found(order, (data, degrees) -> data.putInt(degrees.intValue()).putInt(1)
                    .putInt((int) Math.round(degrees % 1 * 60 * 10_000)).putInt(10_000));
            // cameras write 0/0 for seconds that the minutes hold already
            found(order, (data, degrees) -> data.putInt(degrees.intValue()).putInt(1)
                    .putInt((int) Math.round(degrees % 1 * 60 * 10_000)).putInt(10_000).putInt(0).putInt(0));
        }
        found(ByteOrder.LITTLE_ENDIAN, (data, degrees) -> variable(data.put((byte) 8), Math.round(degrees * 1e7) << 1));
        found(ByteOrder.LITTLE_ENDIAN, (data, degrees) -> variable(data.put((byte) 8),
                Math.round(degrees * 1e7) << 1 ^ 1));
        found(ByteOrder.LITTLE_ENDIAN, (data, degrees) -> variable(data.put((byte) 8), Math.round(degrees * 1e7)));
        found(ByteOrder.LITTLE_ENDIAN, (data, degrees) -> variable(data.put((byte) 8), -Math.round(degrees * 1e7)));
        found(ByteOrder.LITTLE_ENDIAN, (data, degrees) -> data.put((byte) 9).putDouble(degrees));
    }

    @Test
    @DisplayName("finds numbers with a decimal comma")
    void commas() {
        for (var text : List.of("12,3456; 65,4321", "12,34560, 65,43210", "1220,7360 N 6525,9260 E")) {
            assertTrue(MakerNotes.search(noise(text.getBytes(StandardCharsets.US_ASCII)), POSITION).contains(1000), text);
        }
    }

    @Test
    @DisplayName("unpacks zlib, gzip, Base64, hexadecimal text, cut XMP, unsynchronised ID3 and brob boxes")
    void packed() throws java.io.IOException {
        var plain = ByteBuffer.allocate(40).putInt(123_456_000).putInt(654_321_000).array();
        for (var packed : List.of(zlib(plain), gzip(plain), base64(plain, true), base64(plain, false),
                java.util.HexFormat.of().formatHex(plain).getBytes(StandardCharsets.US_ASCII), base64(zlib(plain), false),
                zlib(base64(plain, true)))) {
            assertTrue(held(noise(packed)));
        }
        // stated offsets, in either order of the segments, and offsets a writer left at zero
        for (var offset : new int[]{14, 0}) {
            assertTrue(held(extended("latitude 12.3456 longitude 65.4321", 14, offset, false)));
        }
        assertTrue(held(extended("latitude 12.3456 longitude 65.4321", 14, 14, true)));
        assertTrue(held(extended(new String(base64(java.util.Arrays.copyOf(plain, 400), false), StandardCharsets.US_ASCII),
                6, 6, true)));
        // what is cut off or has a wrong checksum is read as far as it goes
        var cut = gzip(plain);
        assertTrue(held(noise(java.util.Arrays.copyOf(cut, cut.length - 6))));
        // FF before the sync pattern E0 gets a zero behind it, which cuts the first of two 64-bit integers
        var id3 = new byte[60];
        System.arraycopy(new byte[]{'I', 'D', '3', 3, 0, (byte) 0x80, 0, 0, 0, 50}, 0, id3, 0, 10);
        System.arraycopy(cut(), 0, id3, 20, cut().length);
        assertTrue(Packed.of(id3).parts().stream().anyMatch(content -> !MakerNotes.search(content, CUT).isEmpty()));
        assertTrue(MakerNotes.search(id3, CUT).isEmpty());
        assertTrue(held(brob(plain)));
        assertFalse(held(noise(new byte[0])));
    }

    /** The latitude is 06FFE012 in units of 1e-7 degree: a zero goes between FF and E0. */
    private static final MakerNotes.Position CUT = new MakerNotes.Position(0x6FFE012 / 1e7, 6.54321);

    private static byte[] cut() {
        return ByteBuffer.allocate(9).put(new byte[]{0x06, (byte) 0xFF, 0, (byte) 0xE0, 0x12}).putInt(65_432_100).array();
    }

    private static boolean held(byte[] file) throws java.io.IOException {
        return Packed.of(file).parts().stream().anyMatch(content -> !MakerNotes.search(content, POSITION).isEmpty());
    }

    private static byte[] zlib(byte[] plain) throws java.io.IOException {
        var out = new java.io.ByteArrayOutputStream();
        try (var zip = new java.util.zip.DeflaterOutputStream(out)) {
            zip.write(plain);
        }
        return out.toByteArray();
    }

    private static byte[] gzip(byte[] plain) throws java.io.IOException {
        var out = new java.io.ByteArrayOutputStream();
        try (var zip = new java.util.zip.GZIPOutputStream(out)) {
            zip.write(plain);
        }
        return out.toByteArray();
    }

    private static byte[] base64(byte[] plain, boolean url) {
        return (url ? java.util.Base64.getUrlEncoder().withoutPadding() : java.util.Base64.getMimeEncoder()).encode(plain);
    }

    /** Returns extended XMP as a JPEG has it, cut into two segments after some characters. */
    private static byte[] extended(String text, int cut, int offset, boolean reversed) {
        var first = extension(text.substring(0, cut), 0);
        var second = extension(text.substring(cut), offset);
        return reversed ? joined(second, first) : joined(first, second);
    }

    private static byte[] extension(String piece, int offset) {
        return joined(new byte[]{(byte) 0xFF, (byte) 0xE1, 0, (byte) (piece.length() + 77)}, latin(
                "http://ns.adobe.com/xmp/extension/\0" + "0123456789ABCDEF0123456789ABCDEF" + "\0\0\0\0\0\0\0"
                        + (char) offset + piece));
    }

    private static byte[] latin(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] joined(byte[]... parts) {
        var out = new java.io.ByteArrayOutputStream();
        for (var part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    @Test
    @DisplayName("unpacks deflate streams without a header where a format keeps data of its own")
    void headless() throws java.io.IOException {
        var zlib = zlib(ByteBuffer.allocate(40).putInt(123_456_000).putInt(654_321_000).array());
        var raw = java.util.Arrays.copyOfRange(zlib, 2, zlib.length - 4);
        var size = (char) raw.length;
        var free = joined(latin("\0\0\0" + (char) (size + 8) + "free"), raw);
        var files = new java.util.LinkedHashMap<String, byte[]>();
        files.put("chunk of PNG", joined(latin("\u0089PNG\r\n\u001A\n\0\0\0" + size + "prVt"), raw, new byte[4]));
        files.put("named text of PNG", joined(latin("\u0089PNG\r\n\u001A\n\0\0\0" + (char) (size + 9) + "zTXtComment\0\0"),
                raw, new byte[4]));
        files.put("segment of JPEG", joined(latin("\u00FF\u00D8\u00FF\u00E9\0" + (char) (size + 7) + "Acme\0"), raw,
                latin("\u00FF\u00DA")));
        files.put("chunk of RIFF", joined(latin("RIFF\0\0\0\0WEBPACME" + size + "\0\0\0"), raw));
        files.put("box", joined(latin("\0\0\0\u0010ftypmp42\0\0\0\0"), free));
        files.put("box in a box", joined(latin("\0\0\0\u0010ftypmp42\0\0\0\0\0\0\0" + (char) (size + 16) + "moov"), free));
        files.put("box with a UUID", joined(latin("\0\0\0\u0010ftypmp42\0\0\0\0\0\0\0" + (char) (size + 24)
                + "uuid0123456789abcdef"), raw));
        files.put("element of Matroska", joined(latin("\u001A\u0045\u00DF\u00A3\u0080\u0018\u0053\u0080\u0067"
                + (char) (0x80 + size + 2) + "\u00EC" + (char) (0x80 + size)), raw));
        files.put("frame of ID3", joined(latin("ID3\4\0\0\0\0\0" + (char) (size + 15) + "PRIV\0\0\0" + (char) (size + 5)
                + "\0\0Acme\0"), raw));
        files.put("block of FLAC", joined(latin("fLaC\u0082\0\0" + (char) (size + 4) + "ACME"), raw));
        files.put("entry of ZIP", joined(new byte[50], latin("PK\3\4\24\0\0\0\10\0" + "\0".repeat(16) + "\5\0\0\0a.txt"), raw));
        // an item of HEIF: a version of 0, offsets and lengths of 4 bytes, one item in one piece behind 40 bytes
        files.put("item of HEIF", joined(latin("\0\0\0\u001Eiloc\0\0\0\0\u0044\0\0\1\0\1\0\0\0\1\0\0\0\u0028\0\0\0"
                + size), new byte[10], raw));
        files.forEach((name, file) -> assertTrue(contains(file), name));
        assertFalse(contains(noise(raw)));
    }

    private static boolean contains(byte[] file) {
        try {
            return held(file);
        } catch (java.io.IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
    }

    @Test
    @DisplayName("says so when a limit keeps it from unpacking everything, and stays within its memory")
    void limits() throws java.io.IOException {
        var plain = ByteBuffer.allocate(40).putInt(123_456_000).putInt(654_321_000).array();
        assertEquals(java.util.Set.of(), java.util.Set.copyOf(Packed.of(noise(zlib(plain))).unsearched()));
        // a position behind more than is unpacked of one stream
        var stream = Packed.of(zlib(joined(new byte[17 << 20], plain)));
        assertEquals(java.util.Set.of("more than 16 MB unpacked of one stream"), java.util.Set.copyOf(stream.unsearched()));
        for (var filler : new byte[]{0, 'A'}) {
            var bomb = new byte[16 << 20];
            java.util.Arrays.fill(bomb, filler);
            var one = zlib(bomb);
            var many = new java.io.ByteArrayOutputStream();
            for (var i = 0; i < 100; i++) {
                many.writeBytes(one);
            }
            var packed = Packed.of(many.toByteArray());
            assertTrue(packed.unsearched().contains("more than 64 MB unpacked of one file"));
            assertTrue(packed.parts().stream().mapToLong(part -> part.length).sum() <= 64 << 20);
        }
        var nested = plain;
        for (var i = 0; i < 9; i++) {
            nested = zlib(nested);
        }
        assertEquals(java.util.Set.of("packed more than 8 times"), java.util.Set.copyOf(Packed.of(nested).unsearched()));
        // and a case that has any fails
        var outcome = new PrivacyJudge.Outcome();
        outcome.whole("a file", stream);
        assertEquals(java.util.Set.of(Packed.WHOLE), outcome.broken());
    }

    /** Returns a JPEG XL file with a compressed box of a vendor, stored without compression (RFC 7932, 9.2). */
    private static byte[] brob(byte[] plain) {
        var stored = ByteBuffer.allocate(plain.length + 5).order(ByteOrder.LITTLE_ENDIAN);
        // a window of 16 bits, not the last block, a length of 4 nibbles, not compressed; then an empty last block
        var head = (plain.length - 1) << 4 | 1 << 20;
        stored.put((byte) head).put((byte) (head >> 8)).put((byte) (head >> 16)).put(plain).put((byte) 3);
        var box = ByteBuffer.allocate(12 + 12 + stored.position()).putInt(12).put("JXL \r\n\u0087\n".getBytes(
                StandardCharsets.ISO_8859_1)).putInt(12 + stored.position()).put("brobacme".getBytes(
                StandardCharsets.ISO_8859_1)).put(stored.array(), 0, stored.position());
        return box.array();
    }

    private static void variable(ByteBuffer data, long value) {
        for (; (value & ~0x7FL) != 0; value >>>= 7) {
            data.put((byte) (value | 0x80));
        }
        data.put((byte) value);
    }

    @Test
    @DisplayName("lists a note that is dropped with its place, and fails for one that is dropped or changed without")
    void dropped() throws Exception {
        var city = picture("clock-city");
        var other = picture("clock-without-city");
        var none = java.nio.file.Files.readAllBytes(com.github.auties00.smalt.testkit.harness.Corpus.file(
                com.github.auties00.smalt.testkit.harness.RichImages.plain("jpeg")));
        var clock = List.of(tag("TimeZoneCity", "20"));
        assertEquals(java.util.Set.of("maker-note.given-up"), broken(city, none, clock));
        assertEquals(java.util.Set.of("maker-note.dropped"), broken(other, none, List.of()));
        assertEquals(java.util.Set.of(), broken(city, other, clock));
        assertEquals(java.util.Set.of("maker-note.changed"), broken(city, other, List.of()));

        // two pictures in a file, the first with the name of a place in its note
        var named = new String(other, StandardCharsets.ISO_8859_1).replace("EF50mm f/1.8", "Zquorvale   ").getBytes(
                StandardCharsets.ISO_8859_1);
        var place = List.of(tag("City", "Zquorvale"));
        assertEquals(java.util.Set.of("maker-note.given-up"), broken(joined(named, other), joined(none, other), place));
        assertEquals(java.util.Set.of("maker-note.dropped"), broken(joined(named, other), joined(none, none), place));
        assertEquals(java.util.Set.of("maker-note"), broken(joined(named, other), joined(named, other), place));
    }

    private static byte[] picture(String name) throws Exception {
        for (var ruled : com.github.auties00.smalt.testkit.harness.RichRules.images()) {
            if (ruled.image().name().equals(name)) {
                return java.nio.file.Files.readAllBytes(com.github.auties00.smalt.testkit.harness.Corpus.file(
                        ruled.image().recipe()));
            }
        }
        throw new IllegalArgumentException(name);
    }

    private static com.github.auties00.smalt.testkit.harness.ExifTool.Tag tag(String name, String value) {
        return new com.github.auties00.smalt.testkit.harness.ExifTool.Tag("MakerNotes", "Canon", "Camera", "Main", "",
                "JPEG-APP1-IFD0-ExifIFD-MakerNotes", name, value);
    }

    private static java.util.Set<String> broken(byte[] before, byte[] after,
            List<com.github.auties00.smalt.testkit.harness.ExifTool.Tag> places) throws java.io.IOException {
        var outcome = new PrivacyJudge.Outcome();
        MakerNotes.judge("a file", before, after, places, outcome);
        return outcome.broken();
    }

    @Test
    @DisplayName("finds none in noise")
    void none() {
        assertEquals(List.of(), MakerNotes.search(noise(new byte[0]), POSITION));
    }

    private static double minutes(double degrees) {
        return Math.floor(degrees) * 100 + degrees % 1 * 60;
    }

    private static void found(ByteOrder order, BiConsumer<ByteBuffer, Double> form) {
        var data = ByteBuffer.allocate(64).order(order);
        form.accept(data, POSITION.latitude());
        form.accept(data, POSITION.longitude());
        // the bytes next to a number may be one in another form, and a field may start with its tag
        assertTrue(MakerNotes.search(noise(java.util.Arrays.copyOf(data.array(), data.position())), POSITION).stream()
                .anyMatch(at -> at >= 1000 && at <= 1001));
    }

    /** Returns a megabyte of noise with some bytes at offset 1000. */
    private static byte[] noise(byte[] planted) {
        var file = new byte[1 << 20];
        new Random(1).nextBytes(file);
        // no digit next to what is planted as text
        java.util.Arrays.fill(file, 900, 1100, (byte) 0xAA);
        System.arraycopy(planted, 0, file, 1000, planted.length);
        return file;
    }
}
