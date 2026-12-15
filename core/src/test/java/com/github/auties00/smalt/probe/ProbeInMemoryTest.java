package com.github.auties00.smalt.probe;

import com.github.auties00.smalt.Media;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.container.PcmPackets;
import com.github.auties00.smalt.container.wav.WavMuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.track.Codec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers {@link Media#probe(byte[])} and {@link Media#probe(byte[], ProbeOptions)}: each call goes through a helper
 * whose {@code throws} clause names only {@link MediaException}, which proves at compile time that the in-memory
 * probe declares neither {@link java.io.IOException} nor {@link InterruptedException}; each description equals the
 * one of {@link Media#probe(MediaSource, ProbeOptions)}, an input cut short fails as through a source (an exact read
 * past the end being {@link MediaException.Malformed}), and the presentations of many files are refused.
 */
@DisplayName("Media.probe(byte[])")
class ProbeInMemoryTest {
    private static final Path SAMPLES = Path.of("src", "test", "resources", "samples");

    private static MediaInfo probeInMemory(byte[] data) throws MediaException, InterruptedException {
        return Media.probe(data);
    }

    private static MediaInfo probeInMemory(byte[] data, ProbeOptions options) throws MediaException, InterruptedException {
        return Media.probe(data, options);
    }

    private static byte[] wav() throws Exception {
        var pcm = PcmPackets.tone(Codec.PCM_S16LE, 48_000, ChannelLayout.STEREO, 4_800);
        return MuxSupport.toMemory(List.of(pcm.track()), pcm.packets(), WavMuxer::new);
    }

    private static void chunk(ByteArrayOutputStream out, String type, byte[] data) {
        var head = ByteBuffer.allocate(8).putInt(data.length).put(type.getBytes(StandardCharsets.US_ASCII)).array();
        out.writeBytes(head);
        out.writeBytes(data);
        var crc = new CRC32();
        crc.update(head, 4, 4);
        crc.update(data);
        out.writeBytes(ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
    }

    private static byte[] png(int width, int height) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'});
        chunk(out, "IHDR", ByteBuffer.allocate(13).putInt(width).putInt(height).put((byte) 8).put((byte) 6)
                .put((byte) 0).put((byte) 0).put((byte) 0).array());
        chunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static byte[] tiff(int width, int height) {
        var buffer = ByteBuffer.allocate(8 + 2 + 2 * 12 + 4).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8);
        buffer.putShort((short) 2);
        buffer.putShort((short) 256).putShort((short) 3).putInt(1).putShort((short) width).putShort((short) 0);
        buffer.putShort((short) 257).putShort((short) 3).putInt(1).putShort((short) height).putShort((short) 0);
        buffer.putInt(0);
        return buffer.array();
    }

    private static byte[] sample(String name) throws Exception {
        return Fixtures.read(SAMPLES.resolve(name));
    }

    /**
     * Asserts that a probe of memory fails as a probe of the same bytes through a source does, or succeeds alike.
     */
    private static void assertSameOutcome(byte[] data, String what) throws Exception {
        Class<? extends Exception> expected = null;
        String description = null;
        try {
            description = Media.probe((MediaSource) MediaSource.of(data)).toString();
        } catch (EOFException exception) {
            expected = MediaException.Malformed.class;
        } catch (MediaException exception) {
            expected = exception.getClass();
        }
        if (expected == null) {
            assertEquals(description, probeInMemory(data).toString(), what);
        } else {
            assertThrows(expected, () -> probeInMemory(data), what);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"mp4/phone-keyed.mov", "mp4/fragmented.mp4", "mp4/moov-last.mp4",
            "matroska/h264-opus.mkv", "mp3/cbr.mp3", "flac/flac.flac", "ts/h264-aac.ts", "wav"})
    @DisplayName("a container in memory is described as through a MediaSource, and is not modified")
    void container(String name) throws Exception {
        var data = name.equals("wav") ? wav() : sample(name);
        var copy = data.clone();
        assertEquals(Media.probe(MediaSource.of(data)).toString(), probeInMemory(data).toString());
        var options = ProbeOptions.headersOnly();
        assertEquals(Media.probe(MediaSource.of(data), options).toString(), probeInMemory(data, options).toString());
        assertArrayEquals(copy, data, "the input is not modified");
    }

    @ParameterizedTest
    @ValueSource(strings = {"mp4/phone-keyed.mov", "mp4/moov-last.mp4", "matroska/h264-opus.mkv", "mp3/cbr.mp3",
            "flac/flac.flac", "ts/h264-aac.ts"})
    @DisplayName("a container cut short fails in memory as through a MediaSource")
    void truncatedContainer(String name) throws Exception {
        var data = sample(name);
        for (var length : new int[]{12, 40, data.length / 3, data.length / 2}) {
            assertSameOutcome(Arrays.copyOf(data, length), name + " cut to " + length);
        }
    }

    @Test
    @DisplayName("an image in memory is described from its headers as through a MediaSource")
    void image() throws Exception {
        for (var data : new byte[][]{png(33, 21), tiff(33, 21)}) {
            var info = probeInMemory(data);
            assertEquals(Media.probe(MediaSource.of(data)).toString(), info.toString());
            var stream = (ImageStreamInfo) info.streams().getFirst();
            assertEquals(33, stream.width());
            assertEquals(21, stream.height());
        }
    }

    @Test
    @DisplayName("an image whose headers end early is Malformed")
    void truncatedImage() throws Exception {
        var png = png(33, 21);
        var tiff = tiff(33, 21);
        for (var data : new byte[][]{Arrays.copyOf(png, 20), Arrays.copyOf(tiff, 6), Arrays.copyOf(tiff, 14)}) {
            assertThrows(MediaException.Malformed.class, () -> probeInMemory(data));
            assertSameOutcome(data, data.length + " bytes");
        }
    }

    @Test
    @DisplayName("an HLS playlist or a DASH manifest, presentations of many files, is Unsupported in memory")
    void presentations() {
        var hls = """
                #EXTM3U
                #EXT-X-TARGETDURATION:10
                #EXTINF:10,
                segment.ts
                #EXT-X-ENDLIST
                """.getBytes(StandardCharsets.UTF_8);
        var dash = """
                <?xml version="1.0" encoding="UTF-8"?>
                <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT10S"></MPD>
                """.getBytes(StandardCharsets.UTF_8);
        for (var data : new byte[][]{hls, dash}) {
            var failure = assertThrows(MediaException.Unsupported.Feature.class, () -> probeInMemory(data));
            assertTrue(failure.getMessage().contains("many files"), failure.getMessage());
        }
    }

    @Test
    @DisplayName("bytes that are neither an image nor a container are Unsupported")
    void unknown() {
        assertThrows(MediaException.Unsupported.class, () -> probeInMemory(new byte[64]));
        assertThrows(MediaException.Unsupported.class, () -> probeInMemory(new byte[0]));
    }
}
