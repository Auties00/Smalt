package com.github.auties00.smalt.metadata;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.EOFException;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the in-memory methods of {@link TagEditor}: {@code read}, {@code write} and {@code stripLocation} of a
 * {@code byte[]}. Each call goes through a helper whose {@code throws} clause names only {@link MediaException},
 * which proves at compile time that they declare neither {@link java.io.IOException} nor
 * {@link InterruptedException}; each result equals the one of the {@link MediaSource} methods, and an input cut short
 * fails as through a source (an exact read past the end being {@link MediaException.Malformed}).
 */
@DisplayName("TagEditor in memory")
class TagEditorInMemoryTest {
    private static final Path SAMPLES = Path.of("src", "test", "resources", "samples");

    private static MediaTags readInMemory(byte[] file) throws MediaException, InterruptedException {
        return TagEditor.read(file);
    }

    private static MediaTags readInMemory(byte[] file, TagReadOptions options) throws MediaException, InterruptedException {
        return TagEditor.read(file, options);
    }

    private static byte[] writeInMemory(byte[] file, MediaTags tags) throws MediaException, InterruptedException {
        return TagEditor.write(file, tags, TagWriteOptions.defaults());
    }

    private static byte[] stripInMemory(byte[] file) throws MediaException, InterruptedException {
        return TagEditor.stripLocation(file, TagWriteOptions.defaults());
    }

    private static byte[] sample(String name) throws Exception {
        return Fixtures.read(SAMPLES.resolve(name));
    }

    @ParameterizedTest
    @ValueSource(strings = {"mp4/phone-keyed.mov", "mp4/location-xmp.mp4", "mp4/fragmented.mp4",
            "matroska/editions.mkv", "mp3/cbr.mp3", "flac/cuesheet.flac", "ts/h264-aac.ts", "ogg/vorbis.ogg"})
    @DisplayName("read(byte[]) equals read(MediaSource), and the input is not modified")
    void read(String name) throws Exception {
        var data = sample(name);
        var copy = data.clone();
        assertEquals(TagEditor.read(MediaSource.of(data)), readInMemory(data));
        var options = TagReadOptions.defaults();
        assertEquals(TagEditor.read(MediaSource.of(data), options), readInMemory(data, options));
        assertArrayEquals(copy, data, "the input is not modified");
    }

    @ParameterizedTest
    @ValueSource(strings = {"mp4/phone-keyed.mov", "matroska/editions.mkv", "mp3/cbr.mp3", "flac/cuesheet.flac",
            "ts/h264-aac.ts"})
    @DisplayName("write(byte[]) writes what write(MediaSource, MediaSink) writes, and reads back")
    void write(String name) throws Exception {
        var data = sample(name);
        var copy = data.clone();
        var original = readInMemory(data);
        var tags = name.startsWith("ts/") ? original : original.toBuilder().set(StandardTag.TITLE, "In memory").build();
        var written = writeInMemory(data, tags);
        var sink = MediaSink.memory();
        TagEditor.write(MediaSource.of(data), sink, tags, TagWriteOptions.defaults());
        assertArrayEquals(sink.toByteArray(), written);
        if (!name.startsWith("ts/")) {
            assertEquals("In memory", readInMemory(written).get(StandardTag.TITLE).orElseThrow());
        }
        assertArrayEquals(copy, data, "the input is not modified");
    }

    @Test
    @DisplayName("stripLocation(byte[]) removes the location, and returns a file without one as it is")
    void stripLocation() throws Exception {
        var data = sample("mp4/phone-keyed.mov");
        assertTrue(readInMemory(data).hasLocation());
        var stripped = stripInMemory(data);
        assertFalse(readInMemory(stripped).hasLocation());
        assertSame(stripped, stripInMemory(stripped));
    }

    @ParameterizedTest
    @ValueSource(strings = {"mp4/phone-keyed.mov", "matroska/editions.mkv", "mp3/cbr.mp3", "flac/cuesheet.flac",
            "ts/h264-aac.ts"})
    @DisplayName("a file cut short fails in memory as through a MediaSource")
    void truncated(String name) throws Exception {
        var data = sample(name);
        for (var length : new int[]{12, 40, data.length / 3, data.length / 2}) {
            var cut = Arrays.copyOf(data, length);
            Class<? extends Exception> expected = null;
            MediaTags tags = null;
            try {
                tags = TagEditor.read((MediaSource) MediaSource.of(cut));
            } catch (EOFException exception) {
                expected = MediaException.Malformed.class;
            } catch (MediaException exception) {
                expected = exception.getClass();
            }
            if (expected == null) {
                assertEquals(tags, readInMemory(cut), name + " cut to " + length);
            } else {
                assertThrows(expected, () -> readInMemory(cut), name + " cut to " + length);
            }
        }
    }

    @Test
    @DisplayName("bytes of no supported container are Unsupported")
    void unknown() {
        assertThrows(MediaException.Unsupported.class, () -> readInMemory(new byte[64]));
    }
}
