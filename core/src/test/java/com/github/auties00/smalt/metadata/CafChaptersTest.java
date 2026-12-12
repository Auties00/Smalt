package com.github.auties00.smalt.metadata;

import com.github.auties00.smalt.container.Chapter;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.caf.CafDemuxer;
import com.github.auties00.smalt.container.caf.CafMuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;

import static com.github.auties00.smalt.metadata.ApeAndAppendedTagsTest.write;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers CAF markers ({@code mark}) and regions ({@code regn}) as chapters, named by the strings chunk
 * ({@code strg}), through {@link CafDemuxer} and {@link TagEditor}, against chunks built by hand from Apple's Core
 * Audio Format Specification and inserted into a file ffmpeg wrote (44.1 kHz, 2 s), and the regions the muxer and
 * the editor write, whose audio ffmpeg still hashes unchanged.
 */
@DisplayName("CAF markers and regions as chapters")
class CafChaptersTest {
    private static final double RATE = 44_100;

    /** Encodes a 28-byte marker. */
    private static byte[] marker(String type, double frame, int id) {
        var buffer = ByteBuffer.allocate(28);
        buffer.put(type == null ? new byte[4] : type.getBytes(StandardCharsets.US_ASCII));
        buffer.putDouble(frame);
        buffer.putInt(id);
        buffer.put(new byte[8]);
        buffer.putInt(0);
        return buffer.array();
    }

    /** Encodes a chunk. */
    private static byte[] chunk(String type, byte[] body) {
        return ByteBuffer.allocate(12 + body.length).put(type.getBytes(StandardCharsets.US_ASCII))
                .putLong(body.length).put(body).array();
    }

    /** Encodes a {@code strg} chunk body from identifier and text pairs. */
    private static byte[] strings(Object... pairs) {
        var text = new ByteArrayOutputStream();
        var table = ByteBuffer.allocate(4 + pairs.length / 2 * 12).putInt(pairs.length / 2);
        for (var index = 0; index < pairs.length; index += 2) {
            table.putInt((Integer) pairs[index]).putLong(text.size());
            text.writeBytes(((String) pairs[index + 1]).getBytes(StandardCharsets.UTF_8));
            text.write(0);
        }
        var out = new ByteArrayOutputStream();
        out.writeBytes(table.array());
        out.writeBytes(text.toByteArray());
        return out.toByteArray();
    }

    /** Encodes a {@code mark} chunk body. */
    private static byte[] marks(byte[]... markers) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(ByteBuffer.allocate(8).putInt(0).putInt(markers.length).array());
        for (var marker : markers) {
            out.writeBytes(marker);
        }
        return out.toByteArray();
    }

    /** Encodes one region of a {@code regn} chunk body. */
    private static byte[] region(int id, byte[]... markers) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(ByteBuffer.allocate(12).putInt(id).putInt(0).putInt(markers.length).array());
        for (var marker : markers) {
            out.writeBytes(marker);
        }
        return out.toByteArray();
    }

    /** Encodes a {@code regn} chunk body. */
    private static byte[] regions(byte[]... regions) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(ByteBuffer.allocate(8).putInt(0).putInt(regions.length).array());
        for (var region : regions) {
            out.writeBytes(region);
        }
        return out.toByteArray();
    }

    /** Returns the ffmpeg file with chunks inserted before its {@code data} chunk. */
    private static byte[] with(byte[]... chunks) throws IOException {
        var file = Fixtures.read(CafTagsTest.bare("pcm_s16le"));
        var position = 8;
        while (!new String(file, position, 4, StandardCharsets.US_ASCII).equals("data")) {
            position += 12 + (int) ByteBuffer.wrap(file, position + 4, 8).getLong();
        }
        var out = new ByteArrayOutputStream();
        out.write(file, 0, position);
        for (var chunk : chunks) {
            out.writeBytes(chunk);
        }
        out.write(file, position, file.length - position);
        return out.toByteArray();
    }

    private static List<Chapter> demuxed(byte[] file) throws IOException, MediaException, InterruptedException {
        try (var demuxer = new CafDemuxer(MediaSource.of(file))) {
            return demuxer.chapters();
        }
    }

    @Test
    @DisplayName("reads each region as a chapter from its region start to its region end, named by its string")
    void regions() throws IOException, MediaException, InterruptedException {
        var file = with(chunk("regn", regions(
                        region(7, marker("rbeg", RATE * 0.5, 0), marker("rend", RATE * 1.25, 0)),
                        region(3, marker("rsyc", RATE * 0.3, 0), marker("rbeg", 0, 0), marker("rend", RATE * 0.5, 0)),
                        region(9, marker(null, RATE, 0), marker(null, RATE * 1.5, 0)))),
                chunk("strg", strings(7, "Verse", 3, "Intro è")));
        var expected = List.of(Chapter.of(0, 500_000, "Intro è"), Chapter.of(500_000, 1_250_000, "Verse"),
                Chapter.of(1_000_000, 1_500_000, null));
        assertEquals(expected, demuxed(file));
        assertEquals(expected, TagEditor.read(MediaSource.of(file)).chapters());
    }

    @Test
    @DisplayName("reads generic, track start and index markers as chapters, a track start ending at its track end")
    void markers() throws IOException, MediaException, InterruptedException {
        var file = with(chunk("mark", marks(
                        marker("indx", RATE * 1.5, 4),
                        marker("tbeg", RATE * 0.5, 2),
                        marker("tend", RATE * 0.75, 2),
                        marker(null, 0, 1),
                        marker("sbeg", RATE * 0.2, 5),
                        marker("tbeg", Double.NaN, 6),
                        marker("tbeg", -RATE, 6))),
                chunk("strg", strings(1, "One", 2, "Two", 4, "Four", 5, "Selection")));
        var expected = List.of(Chapter.of(0, 500_000, "One"), Chapter.of(500_000, 750_000, "Two"),
                Chapter.of(1_500_000, 2_000_000, "Four"));
        assertEquals(expected, demuxed(file));
        assertEquals(expected, TagEditor.read(MediaSource.of(file)).chapters());
    }

    @Test
    @DisplayName("regions take precedence over markers")
    void precedence() throws IOException, MediaException, InterruptedException {
        var file = with(chunk("mark", marks(marker(null, 0, 1))),
                chunk("regn", regions(region(2, marker("rbeg", RATE, 0), marker("rend", RATE * 2, 0)))),
                chunk("strg", strings(1, "Marker", 2, "Region")));
        assertEquals(List.of(Chapter.of(1_000_000, 2_000_000, "Region")), demuxed(file));
    }

    @Test
    @DisplayName("the editor writes chapters as regions, keeping the audio and the info entries")
    void editor(@TempDir Path directory) throws IOException, MediaException, InterruptedException {
        var original = with(chunk("mark", marks(marker(null, 0, 1))), chunk("strg", strings(1, "Old")));
        var file = write(directory, "chapters.caf", original);
        var hash = TagFixtures.packetHash(file);
        var chapters = List.of(Chapter.of(0, 800_000, "Opening"), Chapter.of(800_000, 2_000_000, "Été"),
                Chapter.of(1_000_000, 1_200_000, null));
        var tags = TagEditor.read(file).toBuilder().set(StandardTag.TITLE, "With chapters").chapters(chapters).build();
        assertEquals(TagWriteResult.REWRITTEN, TagEditor.write(file, tags));
        var types = CafTagsTest.chunks(Fixtures.read(file));
        assertFalse(types.contains("mark"), types.toString());
        assertTrue(types.indexOf("regn") >= 0 && types.indexOf("strg") > types.indexOf("regn")
                && types.indexOf("data") > types.indexOf("strg"), types.toString());
        var read = TagEditor.read(file);
        assertEquals(chapters, read.chapters());
        assertEquals("With chapters", read.get(StandardTag.TITLE).orElseThrow());
        assertEquals(chapters, demuxed(Fixtures.read(file)));
        assertEquals(hash, TagFixtures.packetHash(file));
        assertEquals("With chapters", TagFixtures.ffprobeTags(file).get("title"));
        // an edit of the entries alone keeps the chapters in place
        TagEditor.write(file, read.toBuilder().set(StandardTag.TITLE, "Retitled").build());
        assertEquals(chapters, TagEditor.read(file).chapters());
        TagEditor.write(file, TagEditor.read(file).toBuilder().chapters(List.of()).build());
        assertTrue(TagEditor.read(file).chapters().isEmpty());
        assertFalse(CafTagsTest.chunks(Fixtures.read(file)).contains("regn"));
        assertEquals(hash, TagFixtures.packetHash(file));
    }

    @Test
    @DisplayName("the muxer writes the chapters as regions the demuxer reads back")
    void muxer() throws IOException, MediaException, MediaException.Malformed, MediaException.Unsupported,
            InterruptedException {
        var chapters = List.of(Chapter.of(0, 1_000_000, "A"), Chapter.of(1_000_000, 2_000_000, "B"));
        var sink = MediaSink.memory();
        try (var demuxer = Containers.openDemuxer(MediaSource.of(Fixtures.read(CafTagsTest.bare("pcm_s16le"))));
             var muxer = new CafMuxer(sink)) {
            muxer.addTrack(demuxer.tracks().getFirst());
            muxer.setTags(MediaTags.builder().set(StandardTag.TITLE, "muxed").chapters(chapters).build());
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        assertEquals(chapters, demuxed(sink.toByteArray()));
        assertEquals(chapters, TagEditor.read(MediaSource.of(sink.toByteArray())).chapters());
    }

    @Test
    @DisplayName("mutated marker, region and string chunks raise nothing but MediaException")
    void robustness() throws IOException, InterruptedException {
        var base = with(chunk("mark", marks(marker("tbeg", RATE * 0.5, 2), marker("tend", RATE, 2))),
                chunk("regn", regions(region(1, marker("rbeg", 0, 0), marker("rend", RATE, 0)))),
                chunk("strg", strings(1, "Region", 2, "Track")));
        var start = new String(base, StandardCharsets.ISO_8859_1).indexOf("mark");
        var length = new String(base, StandardCharsets.ISO_8859_1).indexOf("data") - start;
        var random = new Random(0xCAFE);
        for (var round = 0; round < 400; round++) {
            var mutated = base.clone();
            for (var flips = 0; flips < 4; flips++) {
                mutated[start + random.nextInt(length)] = (byte) random.nextInt(256);
            }
            try {
                demuxed(mutated);
                var read = TagEditor.read(MediaSource.of(mutated));
                TagEditor.write(mutated, read, TagWriteOptions.defaults());
            } catch (MediaException expected) {
                // corrupt input may be rejected, but only with a MediaException
            }
        }
    }
}
