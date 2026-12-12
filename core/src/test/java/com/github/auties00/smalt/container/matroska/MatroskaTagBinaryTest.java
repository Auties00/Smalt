package com.github.auties00.smalt.container.matroska;

import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.tags.EbmlIds;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MatroskaTag;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.metadata.TagWriteOptions;
import com.github.auties00.smalt.metadata.TrackTags;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static com.github.auties00.smalt.container.matroska.EbmlWriter.binary;
import static com.github.auties00.smalt.container.matroska.EbmlWriter.file;
import static com.github.auties00.smalt.container.matroska.EbmlWriter.master;
import static com.github.auties00.smalt.container.matroska.EbmlWriter.string;
import static com.github.auties00.smalt.container.matroska.EbmlWriter.uint;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reads the {@code TagBinary} values mkvmerge writes from a tags XML file (a global one and one of a track) and checks
 * that the tag editor keeps them when it rewrites the tags around them, as mkvextract then reads them.
 */
@DisplayName("Matroska TagBinary")
class MatroskaTagBinaryTest {
    /**
     * The file mkvmerge wrote with {@code tools/testdata/matroska-codecs/tags.xml} and {@code track-tags.xml}.
     */
    private static final String FILE = "smalt-mkvcodec-tagbinary.mkv";

    /**
     * The global binary value of {@code tags.xml}.
     */
    private static final byte[] BLOB = HexFormat.of().parseHex("00010203feff7f80");

    /**
     * The binary value of {@code track-tags.xml}, base64 {@code c21hbHQ=}.
     */
    private static final byte[] TRACK_BLOB = "smalt".getBytes(StandardCharsets.US_ASCII);

    private static void assertBinary(byte[] file) throws IOException, MediaException, InterruptedException {
        try (var demuxer = new MatroskaDemuxer(MediaSource.of(file))) {
            var global = demuxer.binaryMetadata();
            assertEquals(List.of("SMALT_BLOB"), List.copyOf(global.keySet()));
            assertArrayEquals(BLOB, global.get("SMALT_BLOB"));
            assertFalse(demuxer.metadata().containsKey("SMALT_BLOB"), "a binary value is not text metadata");
            var track = demuxer.tracks().getFirst().id();
            var binary = demuxer.binaryTrackMetadata(track);
            assertEquals(List.of("SMALT_TRACK_BLOB"), List.copyOf(binary.keySet()));
            assertArrayEquals(TRACK_BLOB, binary.get("SMALT_TRACK_BLOB"));
            assertTrue(demuxer.binaryTrackMetadata(track + 1).isEmpty());
        }
    }

    @Test
    @DisplayName("reads the global and track TagBinary values mkvmerge wrote")
    void reads() throws IOException, MediaException, InterruptedException {
        var file = Files.readAllBytes(Conformance.vector(FILE));
        assertBinary(file);
        try (var demuxer = new MatroskaDemuxer(MediaSource.of(file))) {
            assertEquals("Binary tag sample", demuxer.metadata().get("TITLE"));
            assertEquals("Smalt", demuxer.trackMetadata(demuxer.tracks().getFirst().id()).get("ARTIST"));
            var copy = demuxer.binaryMetadata().get("SMALT_BLOB");
            copy[0] = 42;
            assertArrayEquals(BLOB, demuxer.binaryMetadata().get("SMALT_BLOB"), "the values are copies");
        }
    }

    @Test
    @DisplayName("keeps the TagBinary values when the tag editor rewrites the global and the track tags")
    void keptByEdits() throws IOException, MediaException, InterruptedException {
        var original = Files.readAllBytes(Conformance.vector(FILE));
        var tags = TagEditor.read(MediaSource.of(original));
        var track = tags.tracks().getFirst();
        var edited = tags.toBuilder().set(StandardTag.TITLE, "Edited").set(StandardTag.ALBUM, "Album")
                .track(new TrackTags(track.trackId(), track.tags().toBuilder().set(StandardTag.ARTIST, "Somebody")
                        .build(), track.disposition())).build();
        var rewritten = TagEditor.write(original, edited, TagWriteOptions.defaults());
        MatroskaStructure.check(rewritten);
        assertBinary(rewritten);
        var read = TagEditor.read(MediaSource.of(rewritten));
        assertEquals("Edited", read.get(StandardTag.TITLE).orElseThrow());
        assertEquals("Somebody", read.tracks().getFirst().tags().get(StandardTag.ARTIST).orElseThrow());
        assertFalse(read.contains("SMALT_BLOB"), "a binary value is not a text tag");
        Oracle.assume("mkvextract");
        var saved = MuxSupport.save("tag-binary-edited.mkv", rewritten);
        var xml = saved.resolveSibling("tag-binary-edited.xml");
        Oracle.run("mkvextract", Duration.ofMinutes(1), null, List.of(saved.toString(), "tags", xml.toString()));
        var extracted = Files.readString(xml, StandardCharsets.UTF_8);
        assertTrue(extracted.contains("<Binary format=\"hex\">00010203feff7f80</Binary>"), extracted);
        assertTrue(extracted.contains("<Binary format=\"hex\">736d616c74</Binary>"), extracted);
        assertTrue(extracted.contains("<String>Album</String>") && extracted.contains("<String>Somebody</String>"),
                extracted);
    }

    @Test
    @DisplayName("keeps a TagBinary nested under a text tag out of the text tags, as a Matroska tag the editor keeps")
    void nested() throws IOException, MediaException, InterruptedException {
        var nested = master(EbmlIds.SIMPLE_TAG, string(EbmlIds.TAG_NAME, "COVER"),
                string(EbmlIds.TAG_STRING, "described"),
                master(EbmlIds.SIMPLE_TAG, string(EbmlIds.TAG_NAME, "THUMB"), binary(EbmlIds.TAG_BINARY, BLOB)));
        var data = file("matroska", false, master(EbmlIds.INFO, uint(EbmlIds.TIMESTAMP_SCALE, 1_000_000)),
                MatroskaDemuxerTest.pcmTrack(1, 0),
                master(EbmlIds.TAGS, master(EbmlIds.TAG, master(EbmlIds.TARGETS), nested)));
        try (var demuxer = new MatroskaDemuxer(MediaSource.of(data))) {
            assertEquals(Map.of("COVER", "described"), demuxer.metadata());
            assertEquals(List.of("COVER/THUMB"), List.copyOf(demuxer.binaryMetadata().keySet()));
            assertArrayEquals(BLOB, demuxer.binaryMetadata().get("COVER/THUMB"));
        }
        var read = TagEditor.read(MediaSource.of(data));
        var cover = read.matroskaTags().getFirst().simpleTags().getFirst();
        assertEquals(List.of(MatroskaTag.SimpleTag.text("COVER", "described").withChildren(
                List.of(MatroskaTag.SimpleTag.binary("THUMB", BLOB)))), List.of(cover));
        var rewritten = TagEditor.write(data, read.toBuilder().set(StandardTag.TITLE, "T").build(),
                TagWriteOptions.defaults());
        try (var demuxer = new MatroskaDemuxer(MediaSource.of(rewritten))) {
            assertArrayEquals(BLOB, demuxer.binaryMetadata().get("COVER/THUMB"), "the editor keeps the subtree");
        }
        assertEquals("T", TagEditor.read(MediaSource.of(rewritten)).get(StandardTag.TITLE).orElseThrow());
    }
}
