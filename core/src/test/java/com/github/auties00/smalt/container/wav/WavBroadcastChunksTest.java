package com.github.auties00.smalt.container.wav;

import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.metadata.TagWriteOptions;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the AES46 {@code cart}, ACID {@code acid}, text {@code DISP} and Dolby {@code dbmd} (EBU Tech 3285
 * Supplement 6) chunks of WAV files: chunks laid out by hand from their specifications read into their keys, written
 * back byte for byte by {@link WavMuxer} and the tag editor, and the {@code acid} fields checked with exiftool.
 */
@DisplayName("WAV cart, acid, DISP and dbmd chunks")
class WavBroadcastChunksTest {
    private static byte[] plain() throws IOException {
        return Fixtures.read(Fixtures.tone("wav", 440, 48000, 1, 0.2, List.of("-c:a", "pcm_s16le")));
    }

    private static byte[] mux(byte[] file, MediaTags tags) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException, MediaException.CapacityExceeded, MediaException.LimitExceeded,
            InterruptedException {
        var source = MuxSupport.demux(file);
        var sink = MediaSink.memory();
        try (var muxer = new WavMuxer(sink)) {
            for (var element : source.tracks()) {
                muxer.addTrack(element);
            }
            muxer.setTags(tags);
            for (var element : source.order()) {
                muxer.writePacket(element);
            }
            muxer.finish();
        }
        return sink.toByteArray();
    }

    private static byte[] chunk(String id, byte[] payload) {
        var buffer = ByteBuffer.allocate(8 + payload.length + (payload.length & 1)).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put(id.getBytes(StandardCharsets.ISO_8859_1)).putInt(payload.length).put(payload);
        return buffer.array();
    }

    /** Inserts chunks before the data chunk and fixes the RIFF size. */
    private static byte[] insert(byte[] file, byte[]... chunks) {
        var data = new String(file, StandardCharsets.ISO_8859_1).indexOf("data");
        var out = new ByteArrayOutputStream();
        out.write(file, 0, data);
        for (var chunk : chunks) {
            out.writeBytes(chunk);
        }
        out.write(file, data, file.length - data);
        var result = out.toByteArray();
        ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN).putInt(4, result.length - 8);
        return result;
    }

    /** Returns the payload of the first chunk of an identifier, or {@code null}. */
    private static byte[] payload(byte[] file, String id) {
        var position = 12;
        while (position + 8 <= file.length) {
            var size = ByteBuffer.wrap(file, position + 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            if (new String(file, position, 4, StandardCharsets.US_ASCII).equals(id)) {
                return Arrays.copyOfRange(file, position + 8, position + 8 + size);
            }
            position += 8 + size + (size & 1);
        }
        return null;
    }

    private static void put(byte[] data, int offset, String text) {
        var bytes = text.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, data, offset, bytes.length);
    }

    /** A cart chunk laid out as AES46-2002 defines CartChunk, with every field set. */
    static byte[] cart() {
        var data = new byte[2048 + 21];
        var fields = new String[]{"0101", "Morning news", "Newsroom", "CUT-0042", "Client 7", "NEWS", "Bulletin",
                "and finally", "2026/12/01", "06:00:00", "2026/12/31", "23:59:59", "Smalt", "1.0", "user"};
        var sizes = new int[]{4, 64, 64, 64, 64, 64, 64, 64, 10, 8, 10, 8, 64, 64, 64};
        var offset = 0;
        for (var index = 0; index < fields.length; index++) {
            put(data, offset, fields[index]);
            offset += sizes[index];
        }
        assertEquals(680, offset);
        var buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(680, -32768);
        put(data, 684, "SEC1");
        buffer.putInt(688, 48000);
        put(data, 692, "EOD ");
        buffer.putInt(696, 96000);
        put(data, 1024, "http://example.com/cut42");
        put(data, 2048, "<cart>tag text</cart>");
        return Arrays.copyOf(data, 2048 + 22);
    }

    static byte[] acid() {
        return ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).putInt(0x13).putShort((short) 57)
                .putShort((short) 0x8000).putFloat(0).putInt(16).putShort((short) 8).putShort((short) 6)
                .putFloat(97.25f).array();
    }

    static byte[] disp() {
        var text = "Sound scheme\0".getBytes(StandardCharsets.US_ASCII);
        return ByteBuffer.allocate(4 + text.length).order(ByteOrder.LITTLE_ENDIAN).putInt(1).put(text).array();
    }

    /** A dbmd chunk of version 1.0.0.6 with an audio info segment and a reserved one, checksums per section 3.3. */
    static byte[] dbmd() {
        var out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{6, 0, 0, 1});
        segment(out, 8, new byte[]{0x1F, 0x00, 0x10, 0x20, 0x30, (byte) 0xFF});
        segment(out, 9, new byte[]{1, 2, 3});
        out.write(0);
        return out.toByteArray();
    }

    private static void segment(ByteArrayOutputStream out, int id, byte[] payload) {
        out.write(id);
        out.write(payload.length);
        out.write(payload.length >> 8);
        out.writeBytes(payload);
        var sum = payload.length;
        for (var value : payload) {
            sum = (sum + (value & 0xFF)) & 0xFF;
        }
        out.write((~sum + 1) & 0xFF);
    }

    private static final Map<String, String> EXPECTED = Map.ofEntries(
            Map.entry("cart:version", "0101"), Map.entry("cart:title", "Morning news"),
            Map.entry("cart:artist", "Newsroom"), Map.entry("cart:cut_id", "CUT-0042"),
            Map.entry("cart:client_id", "Client 7"), Map.entry("cart:category", "NEWS"),
            Map.entry("cart:classification", "Bulletin"), Map.entry("cart:out_cue", "and finally"),
            Map.entry("cart:start_date", "2026/12/01"), Map.entry("cart:start_time", "06:00:00"),
            Map.entry("cart:end_date", "2026/12/31"), Map.entry("cart:end_time", "23:59:59"),
            Map.entry("cart:producer_app_id", "Smalt"), Map.entry("cart:producer_app_version", "1.0"),
            Map.entry("cart:user_def", "user"), Map.entry("cart:level_reference", "-32768"),
            Map.entry("cart:post_timer", "SEC1 48000; EOD  96000"), Map.entry("cart:url", "http://example.com/cut42"),
            Map.entry("cart:tag_text", "<cart>tag text</cart>"),
            Map.entry("acid:flags", "19"), Map.entry("acid:root_note", "57"), Map.entry("acid:beats", "16"),
            Map.entry("acid:meter", "6/8"), Map.entry("acid:tempo", "97.25"),
            Map.entry("disp", "Sound scheme"),
            Map.entry("dbmd:version", "1.0.0.6"), Map.entry("dbmd:segment", "8 1F00102030FF; 9 010203"));

    private static byte[] tagged() throws IOException {
        return insert(plain(), chunk("cart", cart()), chunk("acid", acid()), chunk("DISP", disp()),
                chunk("dbmd", dbmd()));
    }

    @Test
    @DisplayName("reads the chunks into their keys, in the demuxer and the tag editor")
    void read() throws IOException, MediaException, InterruptedException {
        var file = tagged();
        try (var demuxer = new WavDemuxer(MediaSource.of(file))) {
            for (var entry : EXPECTED.entrySet()) {
                assertEquals(entry.getValue(), demuxer.metadata().get(entry.getKey()), entry.getKey());
            }
        }
        var tags = TagEditor.read(MediaSource.of(file));
        assertEquals(List.of("SEC1 48000", "EOD  96000"), tags.getAll("cart:post_timer"));
        assertEquals(List.of("8 1F00102030FF", "9 010203"), tags.getAll("dbmd:segment"));
        assertEquals("97.25", tags.get("acid:tempo").orElseThrow());
    }

    @Test
    @DisplayName("writes the chunks back byte for byte through the muxer and the tag editor")
    void write() throws IOException, MediaException, InterruptedException {
        var tags = TagEditor.read(MediaSource.of(tagged()));
        var muxed = mux(plain(), tags);
        var edited = TagEditor.write(plain(), tags, TagWriteOptions.defaults());
        for (var output : List.of(muxed, edited)) {
            assertArrayEquals(cart(), payload(output, "cart"));
            assertArrayEquals(acid(), payload(output, "acid"));
            assertArrayEquals(disp(), payload(output, "DISP"));
            assertArrayEquals(dbmd(), payload(output, "dbmd"));
            assertTrue(TagEditor.read(MediaSource.of(output)).entries().containsAll(tags.entries()));
        }
        var retitled = TagEditor.write(edited, tags.toBuilder().remove("cart:title").add("cart:title", "Evening news").build(),
                TagWriteOptions.defaults());
        var cart = payload(retitled, "cart");
        assertEquals("Evening news", new String(cart, 4, 12, StandardCharsets.US_ASCII));
        assertArrayEquals(Arrays.copyOfRange(cart(), 68, cart().length), Arrays.copyOfRange(cart, 68, cart.length));
        var cleared = TagEditor.write(edited, MediaTags.empty(), TagWriteOptions.defaults());
        for (var id : List.of("cart", "acid", "DISP", "dbmd")) {
            assertEquals(null, payload(cleared, id), id);
        }
    }

    @Test
    @DisplayName("writes acid fields that exiftool reads")
    void exiftool() throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException,
            InterruptedException {
        Oracle.assume(Oracle.Tool.EXIFTOOL);
        var tags = MediaTags.builder().add("acid:flags", "2").add("acid:root_note", "60").add("acid:beats", "32")
                .add("acid:meter", "3/4").add("acid:tempo", "128.5").build();
        var file = MuxSupport.save("acid.wav", mux(plain(), tags));
        var json = new String(Oracle.run(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1), List.of("-j", "-n", "-s",
                "-AcidizerFlags", "-RootNote", "-Beats", "-Meter", "-Tempo", file.toString())), StandardCharsets.UTF_8);
        assertTrue(json.contains("\"AcidizerFlags\": 2"), json);
        assertTrue(json.contains("\"RootNote\": 60"), json);
        assertTrue(json.contains("\"Beats\": 32"), json);
        assertTrue(json.contains("\"Meter\": \"3/4\"") || json.contains("\"Meter\": \"4 3\""), json);
        assertTrue(json.contains("\"Tempo\": 128.5"), json);
    }

    @Test
    @DisplayName("keeps a DISP chunk of another clipboard format, drops dbmd segments with a wrong checksum")
    void foreign() throws IOException, MediaException, InterruptedException {
        var picture = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(8).putInt(0x01020304).putInt(5)
                .array();
        var badDbmd = dbmd();
        badDbmd[4 + 1 + 2 + 6] ^= 1;
        var file = insert(plain(), chunk("DISP", picture), chunk("dbmd", badDbmd));
        try (var demuxer = new WavDemuxer(MediaSource.of(file))) {
            assertFalse(demuxer.metadata().containsKey("disp"));
            assertEquals("9 010203", demuxer.metadata().get("dbmd:segment"));
        }
        var edited = TagEditor.write(file, MediaTags.builder().add("title", "x").build(), TagWriteOptions.defaults());
        assertArrayEquals(picture, payload(edited, "DISP"));
    }

    @Test
    @DisplayName("rejects malformed values")
    void malformed() {
        for (var tags : List.of(
                MediaTags.builder().add("cart:title", "x".repeat(65)).build(),
                MediaTags.builder().add("cart:level_reference", "big").build(),
                MediaTags.builder().add("cart:post_timer", "TOOLONG 5").build(),
                MediaTags.builder().add("acid:meter", "4").build(),
                MediaTags.builder().add("acid:tempo", "fast").build(),
                MediaTags.builder().add("dbmd:version", "1.0").build(),
                MediaTags.builder().add("dbmd:segment", "0 00").build(),
                MediaTags.builder().add("dbmd:segment", "3 xyz").build())) {
            assertThrows(IllegalArgumentException.class, () -> new WavMuxer(MediaSink.memory()).setTags(tags),
                    tags.toString());
        }
    }
}
