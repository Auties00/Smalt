package com.github.auties00.smalt.metadata;

import com.github.auties00.smalt.container.ts.TsDemuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.tags.Id3v2Tag;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers {@link TimedId3}, the decoding of ID3 timed metadata samples (Apple's "Timed Metadata for HTTP Live
 * Streaming"): the packets of a transport stream's ID3 track and ID3v2 tags ffmpeg writes, checked against ffprobe's
 * reading of the same tags and packet times, and the HLS transport stream timestamp of RFC 8216 clause 3.4.
 */
@DisplayName("ID3 timed metadata")
class TimedId3Test {
    /** Returns the format tags ffprobe reads from a file, by key. */
    private static Map<String, String> ffprobeTags(Path file) throws IOException {
        var output = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-show_entries", "format_tags", "-of", "default=noprint_wrappers=1", file.toString())),
                StandardCharsets.UTF_8);
        var tags = new LinkedHashMap<String, String>();
        for (var line : output.split("\r?\n")) {
            if (line.startsWith("TAG:")) {
                var equals = line.indexOf('=');
                tags.put(line.substring(4, equals), line.substring(equals + 1));
            }
        }
        return tags;
    }

    /** Returns the ID3v2 tag at the start of a file. */
    private static byte[] leadingTag(byte[] file) {
        var size = Id3v2Tag.size(file, 0);
        assertTrue(size > 0, "the file starts with an ID3v2 tag");
        return Arrays.copyOf(file, (int) size);
    }

    /** Writes private data as ffmpeg's ID3v2 reader reports it: printable ASCII as is, other bytes as \xNN. */
    private static String ffmpegEscaped(byte[] data) {
        var text = new StringBuilder();
        for (var b : data) {
            var value = b & 0xFF;
            if (value >= 0x20 && value < 0x7F && value != '\\') {
                text.append((char) value);
            } else {
                text.append(String.format("\\x%02X", value));
            }
        }
        return text.toString();
    }

    @Test
    @DisplayName("decodes the ID3 track of a transport stream at the packet times ffprobe reads")
    void transportStream() throws IOException, MediaException, InterruptedException {
        var file = Conformance.vector("fate-mpegts-id3.ts");
        var probed = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-show_entries", "packet=pts", "-of", "csv=p=0", file.toString())), StandardCharsets.UTF_8)
                .strip().split("\r?\n");
        try (var demuxer = new TsDemuxer(MediaSource.of(file))) {
            var track = (DataTrack) demuxer.tracks().getFirst();
            assertEquals("id3", track.handler().orElseThrow());
            var samples = new ArrayList<TimedId3>();
            Packet packet;
            while ((packet = demuxer.read()) != null) {
                samples.add(TimedId3.of(packet, track));
            }
            assertEquals(probed.length, samples.size());
            var first = samples.getFirst().presentationMicros().orElseThrow();
            for (var index = 0; index < samples.size(); index++) {
                var sample = samples.get(index);
                // TIT2 "test", as ffprobe's packet data shows: 49 44 33 04 ... 54 49 54 32 ... 03 74 65 73 74
                assertEquals("test", sample.tags().get(StandardTag.TITLE).orElseThrow());
                assertTrue(sample.privateFrames().isEmpty());
                // a line is the time, then the packet's (empty) side data fields
                var ticks = Long.parseLong(probed[index].split(",")[0]) - Long.parseLong(probed[0].split(",")[0]);
                assertEquals(ticks * 100 / 9, sample.presentationMicros().orElseThrow() - first,
                        "sample " + index + " time");
            }
        }
    }

    @Test
    @DisplayName("decodes private frames by owner as ffprobe reads them")
    void privateFrames() throws IOException, MediaException {
        var file = Conformance.vector("fate-id3v2-id3v2_priv.mp3");
        var expected = ffprobeTags(file);
        var sample = TimedId3.parse(leadingTag(Fixtures.read(file)));
        assertEquals(expected.get("title"), sample.tags().get(StandardTag.TITLE).orElseThrow());
        var owners = new ArrayList<String>();
        for (var frame : sample.privateFrames()) {
            owners.add(frame.owner());
            assertEquals(expected.get("id3v2_priv." + frame.owner()), ffmpegEscaped(frame.data()), frame.owner());
        }
        assertEquals(List.of("testowner2", "testowner"), owners);
        assertArrayEquals(new byte[]{0, 1, 2}, sample.privateData("testowner2").orElseThrow());
        assertArrayEquals("testdata".getBytes(StandardCharsets.US_ASCII), sample.privateData("testowner").orElseThrow());
        assertTrue(sample.privateData("other").isEmpty());
        assertTrue(sample.transportStreamTimestamp().isEmpty());
        assertTrue(sample.presentationMicros().isEmpty());
    }

    @Test
    @DisplayName("decodes the text and user-defined text frames ffmpeg writes in ID3v2.3 and ID3v2.4")
    void textFrames() throws IOException, MediaException {
        for (var version : List.of("3", "4")) {
            var file = Fixtures.tone("mp3", 440, 44_100, 1, 0.2, List.of("-c:a", "libmp3lame", "-id3v2_version",
                    version, "-metadata", "title=Live Ünïcode", "-metadata", "artist=Smalt",
                    "-metadata", "song_id=42", "-f", "mp3"));
            var expected = ffprobeTags(file);
            var sample = TimedId3.parse(leadingTag(Fixtures.read(file)));
            assertEquals(expected.get("title"), sample.tags().get(StandardTag.TITLE).orElseThrow(), version);
            assertEquals(expected.get("artist"), sample.tags().get(StandardTag.ARTIST).orElseThrow(), version);
            // a TXXX frame described song_id
            assertEquals(expected.get("song_id"), sample.tags().get("song_id").orElseThrow(), version);
        }
    }

    @Test
    @DisplayName("reads the HLS transport stream timestamp: the low 33 bits of the eight-byte private data")
    void transportStreamTimestamp() throws MediaException {
        var tag = tag(privFrame(TimedId3.TRANSPORT_STREAM_TIMESTAMP_OWNER,
                new byte[]{0, 0, 0, 1, 0x23, 0x45, 0x67, (byte) 0x89}));
        assertEquals(0x1_2345_6789L, TimedId3.parse(tag).transportStreamTimestamp().orElseThrow());
        // bits above the 33 of the timestamp are not part of it
        var high = tag(privFrame(TimedId3.TRANSPORT_STREAM_TIMESTAMP_OWNER,
                new byte[]{(byte) 0xFF, 0, 0, 0, 0, 0, 0, 0x5A}));
        assertEquals(0x5AL, TimedId3.parse(high).transportStreamTimestamp().orElseThrow());
        var shortData = tag(privFrame(TimedId3.TRANSPORT_STREAM_TIMESTAMP_OWNER, new byte[]{1, 2, 3}));
        assertTrue(TimedId3.parse(shortData).transportStreamTimestamp().isEmpty());
    }

    @Test
    @DisplayName("decodes several tags of one sample back to back, ignoring the padding after them")
    void severalTags() throws MediaException {
        var first = tag(textFrame("TIT2", "First"));
        var second = tag(privFrame("com.example.owner", new byte[]{9, 8}));
        var sample = new ByteArrayOutputStream();
        sample.writeBytes(first);
        sample.writeBytes(second);
        sample.writeBytes(new byte[16]);
        var decoded = TimedId3.parse(sample.toByteArray());
        assertEquals("First", decoded.tags().get(StandardTag.TITLE).orElseThrow());
        assertEquals(List.of(new TimedId3.PrivateFrame("com.example.owner", new byte[]{9, 8})),
                decoded.privateFrames());
    }

    @Test
    @DisplayName("rejects a sample that does not start with an ID3v2 tag, and survives truncated ones")
    void robustness() throws MediaException {
        assertThrows(MediaException.Malformed.class, () -> TimedId3.parse(new byte[0]));
        assertThrows(MediaException.Malformed.class, () -> TimedId3.parse("not an ID3 tag".getBytes(
                StandardCharsets.US_ASCII)));
        var whole = tag(textFrame("TIT2", "Truncated title"));
        for (var length = 10; length < whole.length; length++) {
            var decoded = TimedId3.parse(Arrays.copyOf(whole, length));
            assertFalse(decoded.toString().isEmpty());
        }
        var packet = new Packet(1, whole, 90_000, 90_000, Packet.UNKNOWN_DURATION, true);
        var track = DataTrack.builder().id(2).handler("id3").timeBase(new com.github.auties00.smalt.track.Rational(1,
                90_000)).build();
        assertThrows(IllegalArgumentException.class, () -> TimedId3.of(packet, track));
        var own = DataTrack.builder().id(1).handler("id3").timeBase(new com.github.auties00.smalt.track.Rational(1,
                90_000)).build();
        assertEquals(1_000_000L, TimedId3.of(packet, own).presentationMicros().orElseThrow());
    }

    /** Returns an ID3v2.4 tag holding frames. */
    private static byte[] tag(byte[]... frames) {
        var body = new ByteArrayOutputStream();
        for (var frame : frames) {
            body.writeBytes(frame);
        }
        var out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{'I', 'D', '3', 4, 0, 0});
        out.writeBytes(syncsafe(body.size()));
        out.writeBytes(body.toByteArray());
        return out.toByteArray();
    }

    /** Returns an ID3v2.4 frame. */
    private static byte[] frame(String id, byte[] data) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(id.getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(syncsafe(data.length));
        out.writeBytes(new byte[2]);
        out.writeBytes(data);
        return out.toByteArray();
    }

    /** Returns a UTF-8 text frame. */
    private static byte[] textFrame(String id, String text) {
        var bytes = text.getBytes(StandardCharsets.UTF_8);
        var data = new byte[bytes.length + 1];
        data[0] = 3;
        System.arraycopy(bytes, 0, data, 1, bytes.length);
        return frame(id, data);
    }

    /** Returns a private frame. */
    private static byte[] privFrame(String owner, byte[] content) {
        var data = new ByteArrayOutputStream();
        data.writeBytes(owner.getBytes(StandardCharsets.ISO_8859_1));
        data.write(0);
        data.writeBytes(content);
        return frame("PRIV", data.toByteArray());
    }

    private static byte[] syncsafe(int value) {
        return new byte[]{(byte) (value >>> 21 & 0x7F), (byte) (value >>> 14 & 0x7F), (byte) (value >>> 7 & 0x7F),
                (byte) (value & 0x7F)};
    }
}
