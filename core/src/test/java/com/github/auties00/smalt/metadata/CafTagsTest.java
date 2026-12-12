package com.github.auties00.smalt.metadata;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.caf.CafMuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static com.github.auties00.smalt.metadata.ApeAndAppendedTagsTest.write;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers the {@code info} chunk of CAF files through {@link TagEditor}: files ffmpeg's CAF muxer wrote, with and
 * without tags and with a {@code data} chunk of unknown size, read against the entries ffmpeg stored, and edits
 * read back by ffprobe (whose CAF demuxer reads the {@code info} chunk) with the packets ffmpeg hashes unchanged.
 */
@DisplayName("CAF tags")
class CafTagsTest {
    static Path tagged() throws IOException {
        return Fixtures.ffmpeg("caf", List.of("-f", "lavfi", "-i", TagFixtures.AUDIO), List.of("-c:a", "pcm_s16le",
                "-metadata", "title=Caf Title", "-metadata", "artist=Caf Artist", "-metadata", "track number=4",
                "-metadata", "key signature=C#m"));
    }

    static Path bare(String codec) throws IOException {
        return Fixtures.ffmpeg("caf", List.of("-f", "lavfi", "-i", TagFixtures.AUDIO), List.of("-c:a", codec,
                "-map_metadata", "-1", "-fflags", "+bitexact"));
    }

    /** Returns the four-character types of the chunks of a CAF file, in order. */
    static List<String> chunks(byte[] file) {
        var types = new ArrayList<String>();
        var position = 8;
        while (position + 12 <= file.length) {
            types.add(new String(file, position, 4, StandardCharsets.US_ASCII));
            var size = ByteBuffer.wrap(file, position + 4, 8).getLong();
            if (size < 0) {
                break;
            }
            position += 12 + (int) size;
        }
        return types;
    }

    /** Returns the size field of the data chunk of a CAF file. */
    static long dataSize(byte[] file) {
        var position = 8;
        while (position + 12 <= file.length) {
            var size = ByteBuffer.wrap(file, position + 4, 8).getLong();
            if (new String(file, position, 4, StandardCharsets.US_ASCII).equals("data")) {
                return size;
            }
            position += 12 + (int) size;
        }
        throw new AssertionError("no data chunk");
    }

    static MediaTags edit() {
        return MediaTags.builder().set(StandardTag.TITLE, "Edited è Title").set(StandardTag.ARTIST, "Edited Artist")
                .set(StandardTag.ALBUM, "Edited Album").set(StandardTag.TRACK, "7").set(StandardTag.DATE, "2020")
                .set(StandardTag.COMMENT, "a comment").set(StandardTag.COMPOSER, "A Composer")
                .set("recorded date", "2019-03-04").build();
    }

    @Test
    @DisplayName("is a tag-editable container")
    void supported() {
        assertTrue(TagEditor.isSupported(ContainerFormat.CAF));
    }

    @Test
    @DisplayName("reads the entries ffmpeg wrote, standard keys as standard tags")
    void reads() throws IOException, MediaException, InterruptedException {
        var tags = TagEditor.read(MediaSource.of(Fixtures.read(tagged())));
        assertEquals("Caf Title", tags.get(StandardTag.TITLE).orElseThrow());
        assertEquals("Caf Artist", tags.get(StandardTag.ARTIST).orElseThrow());
        assertEquals("4", tags.get(StandardTag.TRACK).orElseThrow());
        assertEquals("C#m", tags.get("key signature").orElseThrow());
        assertTrue(tags.get(StandardTag.ENCODER).isPresent(), "ffmpeg's encoder entry");
    }

    @Test
    @DisplayName("rewrites the info chunk, which ffprobe reads, keeping the packets; a smaller edit stays in place")
    void writes(@TempDir Path directory) throws IOException, MediaException, InterruptedException {
        var file = TagFixtures.copy(tagged(), directory);
        var hash = TagFixtures.packetHash(file);
        assertEquals(TagWriteResult.REWRITTEN, TagEditor.write(file, edit()));
        var probe = TagFixtures.ffprobeTags(file);
        assertEquals("Edited è Title", probe.get("title"));
        assertEquals("Edited Artist", probe.get("artist"));
        assertEquals("Edited Album", probe.get("album"));
        assertEquals("7", probe.get("track_number"));
        assertEquals("2020", probe.get("year"));
        assertEquals("a comment", probe.get("comments"));
        assertEquals("A Composer", probe.get("composer"));
        assertEquals("2019-03-04", probe.get("recorded_date"));
        assertNull(probe.get("key_signature"), "the entries are replaced");
        assertEquals(hash, TagFixtures.packetHash(file));
        assertEquals(edit().entries(), TagEditor.read(file).entries());
        var smaller = MediaTags.builder().set(StandardTag.TITLE, "Short").build();
        assertEquals(TagWriteResult.IN_PLACE, TagEditor.write(file, smaller));
        assertEquals(List.of("desc", "chan", "info", "free", "data"), chunks(Fixtures.read(file)));
        assertEquals("Short", TagFixtures.ffprobeTags(file).get("title"));
        assertEquals(hash, TagFixtures.packetHash(file));
        assertEquals(TagWriteResult.IN_PLACE, TagEditor.write(file, MediaTags.empty()));
        assertEquals(List.of("desc", "chan", "free", "data"), chunks(Fixtures.read(file)));
        assertTrue(TagEditor.read(file).isEmpty());
        assertEquals(hash, TagFixtures.packetHash(file));
    }

    @Test
    @DisplayName("adds an info chunk before the data chunk, also of unknown size, and of a variable-packet file")
    void adds(@TempDir Path directory) throws IOException, MediaException, InterruptedException {
        for (var codec : List.of("pcm_s16le", "alac")) {
            var file = TagFixtures.copy(bare(codec), directory);
            var hash = TagFixtures.packetHash(file);
            TagEditor.write(file, edit());
            var types = chunks(Fixtures.read(file));
            assertTrue(types.indexOf("info") >= 0 && types.indexOf("info") < types.indexOf("data"), types.toString());
            assertEquals("Edited Artist", TagFixtures.ffprobeTags(file).get("artist"));
            assertEquals(hash, TagFixtures.packetHash(file), codec);
        }
        Oracle.assume(Oracle.Tool.FFMPEG);
        var streamed = Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-v", "error", "-f", "lavfi",
                "-i", TagFixtures.AUDIO, "-c:a", "pcm_s16le", "-map_metadata", "-1", "-f", "caf", "-"));
        var edited = TagEditor.write(streamed, edit(), TagWriteOptions.defaults());
        var types = chunks(edited);
        assertTrue(types.indexOf("info") >= 0 && types.indexOf("info") < types.indexOf("data"), types.toString());
        assertEquals(-1, dataSize(edited), "the data chunk still runs to the end of the file");
        var file = write(directory, "streamed.caf", edited);
        assertEquals("Edited Album", TagFixtures.ffprobeTags(file).get("album"));
        assertEquals(TagFixtures.packetHash(write(directory, "original.caf", streamed)), TagFixtures.packetHash(file));
    }

    @Test
    @DisplayName("the muxer and the editor store tags under the same keys")
    void muxer() throws IOException, MediaException, MediaException.Malformed, MediaException.Unsupported,
            InterruptedException {
        var sink = MediaSink.memory();
        try (var demuxer = Containers.openDemuxer(MediaSource.of(Fixtures.read(bare("pcm_s16le"))));
             var muxer = new CafMuxer(sink)) {
            muxer.addTrack(demuxer.tracks().getFirst());
            muxer.setTags(edit());
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        assertEquals(edit().entries(), TagEditor.read(MediaSource.of(sink.toByteArray())).entries());
    }

    @Test
    @DisplayName("refuses pictures, which CAF cannot store")
    void refuses() throws IOException {
        var file = Fixtures.read(bare("pcm_s16le"));
        assertThrows(MediaException.Unsupported.class, () -> TagEditor.write(file, TagFixtures.sample(),
                TagWriteOptions.defaults()));
    }

    @Test
    @DisplayName("mutated chunk headers and info entries raise nothing but MediaException")
    void robustness() throws IOException, InterruptedException {
        var base = Fixtures.read(tagged());
        var random = new Random(0xCAF);
        for (var round = 0; round < 400; round++) {
            var mutated = base.clone();
            for (var flips = 0; flips < 3; flips++) {
                mutated[random.nextInt(Math.min(mutated.length, 200))] = (byte) random.nextInt(256);
            }
            try {
                var read = TagEditor.read(MediaSource.of(mutated));
                TagEditor.write(mutated, read, TagWriteOptions.defaults());
            } catch (MediaException expected) {
                // corrupt input may be rejected, but only with a MediaException
            }
        }
    }
}
