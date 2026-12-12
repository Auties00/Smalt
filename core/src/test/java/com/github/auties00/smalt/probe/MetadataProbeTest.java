package com.github.auties00.smalt.probe;

import com.github.auties00.smalt.Media;
import com.github.auties00.smalt.container.AttachedPicture;
import com.github.auties00.smalt.container.Chapter;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.ogg.OggMuxer;
import com.github.auties00.smalt.container.ogg.OggMuxerOptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Covers the metadata the probe reads where ffmpeg cannot write a fixture: Vorbis comment chapters
 * and pictures in Ogg, and the normalization of tag names.
 */
@DisplayName("Probed metadata")
class MetadataProbeTest {
    /** Builds a FLAC picture block, the form METADATA_BLOCK_PICTURE base64-encodes. */
    static byte[] pictureBlock(int type, String mime, String description, byte[] data) {
        var mimeBytes = mime.getBytes(StandardCharsets.US_ASCII);
        var text = description.getBytes(StandardCharsets.UTF_8);
        var buffer = ByteBuffer.allocate(32 + mimeBytes.length + text.length + data.length);
        buffer.putInt(type).putInt(mimeBytes.length).put(mimeBytes).putInt(text.length).put(text);
        buffer.putInt(64).putInt(48).putInt(24).putInt(0).putInt(data.length).put(data);
        return buffer.array();
    }

    @Test
    @DisplayName("reads Ogg Vorbis comment chapters and pictures and keeps them out of the tags")
    void oggComments() throws IOException, MediaException, MediaException.Malformed, InterruptedException {
        var cover = Fixtures.read(Fixtures.testImage("png", 64, 48, List.of()));
        var source = Fixtures.read(Fixtures.tone("opus", 440, 48_000, 1, 3, List.of("-c:a", "libopus", "-f", "ogg")));
        var comments = new LinkedHashMap<String, String>();
        comments.put("TITLE", "Chaptered");
        comments.put("ARTIST", "Somebody");
        comments.put("CHAPTER001", "00:00:00.000");
        comments.put("CHAPTER001NAME", "Opening");
        comments.put("CHAPTER002", "00:00:01.250");
        comments.put("CHAPTER002NAME", "Second");
        comments.put("METADATA_BLOCK_PICTURE", Base64.getEncoder().encodeToString(pictureBlock(3, "image/png", "front", cover)));
        var output = MediaSink.memory();
        try (var demuxer = Containers.openDemuxer(MediaSource.of(source));
             var muxer = new OggMuxer(output, OggMuxerOptions.builder().comments(comments).build())) {
            for (var element : demuxer.tracks()) {
                muxer.addTrack(element);
            }
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        var info = Media.probe(MediaSource.of(output.toByteArray()));
        assertEquals("Chaptered", info.tags().get("title"));
        assertEquals("Somebody", info.tags().get("artist"));
        assertFalse(info.tags().containsKey("CHAPTER001"));
        assertFalse(info.tags().containsKey("METADATA_BLOCK_PICTURE"));
        assertEquals(List.of(Chapter.of(0, 1_250_000, "Opening"), Chapter.of(1_250_000, info.durationMicros().orElseThrow(),
                "Second")), info.chapters());
        assertEquals(1, info.attachedPictures().size());
        var picture = info.attachedPictures().getFirst();
        assertEquals(AttachedPicture.Type.FRONT_COVER, picture.type());
        assertEquals("image/png", picture.mediaType());
        assertEquals("front", picture.description());
        assertEquals(ImageFormat.PNG, picture.format().orElseThrow());
        assertArrayEquals(cover, picture.data());
    }

    @Test
    @DisplayName("normalizes the common tag names of every container")
    void tagNames() {
        var tags = new LinkedHashMap<String, String>();
        tags.put("TIT2", "a");
        tags.put("INAM", "b");
        tags.put("ALBUMARTIST", "c");
        tags.put("TRACKNUMBER", "4");
        tags.put("TXXX:MOOD", "calm");
        tags.put("custom", "kept");
        assertEquals(Map.of("title", "a", "album_artist", "c", "track", "4", "mood", "calm", "custom", "kept"),
                TagNames.normalize(tags));
    }
}
