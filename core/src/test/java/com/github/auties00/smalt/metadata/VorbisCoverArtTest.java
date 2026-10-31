package com.github.auties00.smalt.metadata;

import com.github.auties00.smalt.container.AttachedPicture;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the legacy Vorbis comment cover art, the {@code COVERART} field holding a base64 image file and the
 * {@code COVERARTMIME} field naming its media type (the convention before {@code METADATA_BLOCK_PICTURE}), on files
 * ffmpeg writes with those fields: the tag editor and the demuxers read the image as a front cover, and a rewrite
 * stores it as a FLAC picture that ffprobe reads as an attached picture.
 */
@DisplayName("Legacy Vorbis COVERART")
class VorbisCoverArtTest {
    @ParameterizedTest(name = "{0}")
    @CsvSource({"flac, flac, true", "ogg, libvorbis, true", "opus, libopus, true", "flac, flac, false"})
    @DisplayName("reads the COVERART image as a front cover and rewrites it as a FLAC picture")
    void coverArt(String extension, String codec, boolean withMime, @TempDir Path directory) throws Exception {
        var image = Fixtures.read(TagFixtures.cover());
        var output = new ArrayList<>(List.of("-map", "0:a", "-c:a", codec, "-metadata", "title=Legacy", "-metadata",
                "COVERART=" + Base64.getEncoder().encodeToString(image)));
        if (withMime) {
            output.addAll(List.of("-metadata", "COVERARTMIME=image/png"));
        }
        var fixture = Fixtures.ffmpeg(extension, List.of("-f", "lavfi", "-i", TagFixtures.AUDIO), output);
        var file = TagFixtures.copy(fixture, directory);
        assertTrue(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1).contains("COVERART="),
                "ffmpeg wrote the legacy field");

        var read = TagEditor.read(file);
        assertEquals(1, read.pictures().size(), read.toString());
        var picture = read.pictures().getFirst();
        assertEquals(AttachedPicture.Type.FRONT_COVER, picture.type());
        assertEquals(withMime ? "image/png" : "", picture.mediaType());
        assertArrayEquals(image, picture.data());
        assertTrue(read.get("COVERART").isEmpty() && read.get("COVERARTMIME").isEmpty(), read.toString());
        assertEquals("Legacy", read.get(StandardTag.TITLE).orElseThrow());

        try (var demuxer = Containers.openDemuxer(MediaSource.of(Files.readAllBytes(file)))) {
            assertEquals(1, demuxer.attachedPictures().size());
            assertArrayEquals(image, demuxer.attachedPictures().getFirst().data());
            assertFalse(demuxer.metadata().containsKey("COVERART"), demuxer.metadata().toString());
        }

        TagEditor.write(file, read.toBuilder().set(StandardTag.TITLE, "Modern").build());
        var bytes = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
        assertFalse(bytes.contains("COVERART="), "the legacy field is replaced");
        var again = TagEditor.read(file);
        assertEquals(1, again.pictures().size());
        assertArrayEquals(image, again.pictures().getFirst().data());
        assertEquals(AttachedPicture.Type.FRONT_COVER, again.pictures().getFirst().type());
        if (extension.equals("flac")) {
            // ffmpeg reads a FLAC picture block as an attached picture stream
            assertEquals(1, TagFixtures.ffprobeAttachedPictures(file));
        }
    }

    @Test
    @DisplayName("moves a picture of a FLAC Vorbis comment to a PICTURE block when the comment is rewritten")
    void flacCommentPicture(@TempDir Path directory) throws Exception {
        var image = Fixtures.read(TagFixtures.cover());
        // a FLAC picture block (RFC 9639 section 8.8): front cover, media type, empty description, 64x48, 24 bits
        var mime = "image/png".getBytes(StandardCharsets.US_ASCII);
        var block = ByteBuffer.allocate(32 + mime.length + image.length).putInt(3).putInt(mime.length).put(mime)
                .putInt(0).putInt(64).putInt(48).putInt(24).putInt(0).putInt(image.length).put(image).array();
        var fixture = Fixtures.ffmpeg("flac", List.of("-f", "lavfi", "-i", TagFixtures.AUDIO), List.of("-map", "0:a",
                "-c:a", "flac", "-metadata", "METADATA_BLOCK_PICTURE=" + Base64.getEncoder().encodeToString(block)));
        var file = TagFixtures.copy(fixture, directory);
        assertEquals(1, TagEditor.read(file).pictures().size());
        TagEditor.write(file, TagEditor.read(file).toBuilder().set(StandardTag.TITLE, "Rewritten").build());
        var again = TagEditor.read(file);
        assertEquals(1, again.pictures().size(), "the picture survives the rewrite of the comment");
        assertArrayEquals(image, again.pictures().getFirst().data());
        assertEquals(1, TagFixtures.ffprobeAttachedPictures(file));
        assertEquals(TagWriteResult.UNCHANGED, TagEditor.write(file, again));
    }
}
