package com.github.auties00.smalt.container.wav;

import com.github.auties00.smalt.container.ContainerProbe;
import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Covers the formats {@link WavDemuxer} passes through instead of decoding: unknown format tags and sub-format GUIDs,
 * the IEC 61937 sub-formats of CEA-861 types without a burst reader (ATRAC, one-bit audio, DST, WMA Professional)
 * and Windows Media Audio, read as whole blocks configured with the format structure and written back unchanged by
 * {@link WavMuxer}.
 */
@DisplayName("WAV pass-through of formats that are not decoded")
class WavPassthroughTest {
    /** Returns the payload of the first chunk of an identifier. */
    private static byte[] chunk(byte[] file, String id) {
        var position = 12;
        while (position + 8 <= file.length) {
            var size = ByteBuffer.wrap(file, position + 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            if (new String(file, position, 4, StandardCharsets.US_ASCII).equals(id)) {
                return Arrays.copyOfRange(file, position + 8, Math.min(file.length, position + 8 + size));
            }
            position += 8 + size + (size & 1);
        }
        throw new AssertionError("no " + id + " chunk");
    }

    private static List<Packet> packets(byte[] file) throws IOException, MediaException, InterruptedException {
        try (var demuxer = new WavDemuxer(MediaSource.of(file))) {
            var packets = new ArrayList<Packet>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                packets.add(packet);
            }
            return packets;
        }
    }

    private static byte[] concatenate(List<Packet> packets) {
        var out = new ByteArrayOutputStream();
        packets.forEach(packet -> out.writeBytes(packet.data()));
        return out.toByteArray();
    }

    private static byte[] remux(byte[] file) throws IOException, MediaException, MediaException.Malformed,
            InterruptedException {
        try (var demuxer = new WavDemuxer(MediaSource.of(file))) {
            var sink = MediaSink.memory();
            try (var muxer = new WavMuxer(sink)) {
                muxer.addTrack(demuxer.tracks().getFirst());
                for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    muxer.writePacket(packet);
                }
                muxer.finish();
            }
            return sink.toByteArray();
        }
    }

    /** A 16-bit stereo PCM file from ffmpeg whose format tag is replaced. */
    private static byte[] retagged(int tag) throws IOException {
        var file = Fixtures.read(Fixtures.tone("wav", 440, 48000, 2, 0.5, List.of("-c:a", "pcm_s16le")));
        var copy = file.clone();
        var format = new String(copy, StandardCharsets.ISO_8859_1).indexOf("fmt ") + 8;
        ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putShort(format, (short) tag);
        return copy;
    }

    @Test
    @DisplayName("keeps a partial last block and refuses a format it cannot time")
    void edges() throws IOException, MediaException, InterruptedException {
        var file = retagged(0x1234);
        var data = chunk(file, "data");
        var cut = Arrays.copyOf(file, file.length - 3);
        assertArrayEquals(Arrays.copyOf(data, data.length - 3), concatenate(packets(cut)));
        var untimed = file.clone();
        var format = new String(untimed, StandardCharsets.ISO_8859_1).indexOf("fmt ") + 8;
        ByteBuffer.wrap(untimed).order(ByteOrder.LITTLE_ENDIAN).putInt(format + 8, 0);
        assertEquals("wav format 0x1234", assertThrows(MediaException.Unsupported.Feature.class,
                () -> new WavDemuxer(MediaSource.of(untimed))).feature());
    }

    @ParameterizedTest(name = "CEA-861 type {0}")
    @ValueSource(ints = {8, 9, 13, 14})
    @DisplayName("passes the IEC 61937 data of ATRAC, one-bit audio, DST and WMA Professional through")
    void iec61937(int cea) throws IOException, MediaException, InterruptedException {
        var data = new byte[4000];
        for (var index = 0; index < data.length; index++) {
            data[index] = (byte) (index * 31 + cea);
        }
        var wav = new WavCodedPayloadTest.Wav();
        var file = wav.chunk("fmt ", wav.extensible(WavCodedPayloadTest.iecGuid(cea), 2, 48000, 4, 16, new byte[0]))
                .chunk("data", data).build();
        try (var demuxer = new WavDemuxer(MediaSource.of(file))) {
            var track = demuxer.tracks().getFirst();
            assertEquals(Codec.UNKNOWN_AUDIO, track.codec());
            assertEquals(40, track.codecConfig().orElseThrow().length, "the whole WAVEFORMATEXTENSIBLE");
        }
        assertArrayEquals(data, concatenate(packets(file)));
        var written = remux(file);
        assertArrayEquals(chunk(file, "fmt "), chunk(written, "fmt "));
        assertArrayEquals(data, chunk(written, "data"));
    }

    @Test
    @DisplayName("passes an unknown sub-format GUID through")
    void unknownGuid() throws IOException, MediaException, InterruptedException {
        var wav = new WavCodedPayloadTest.Wav();
        var data = new byte[1600];
        Arrays.fill(data, (byte) 0x5A);
        var file = wav.chunk("fmt ", wav.extensible(WavCodedPayloadTest.guid(1, "2107d3118644c8c1ca000001"), 4, 48000,
                        8, 16, new byte[0]))
                .chunk("data", data).build();
        try (var demuxer = new WavDemuxer(MediaSource.of(file))) {
            assertEquals(Codec.UNKNOWN_AUDIO, demuxer.tracks().getFirst().codec());
        }
        assertArrayEquals(data, concatenate(packets(file)));
        assertArrayEquals(chunk(file, "fmt "), chunk(remux(file), "fmt "));
    }

    @Test
    @DisplayName("reads Windows Media Audio as ffmpeg does, one block per packet, and writes it back")
    void windowsMediaAudio() throws IOException, MediaException, InterruptedException {
        var path = Fixtures.ffmpeg("wav", List.of("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=1"),
                List.of("-c:a", "wmav2", "-b:a", "64k"));
        var file = Fixtures.read(path);
        var reference = new ByteArrayOutputStream();
        for (var element : ContainerProbe.packetData(path)) {
            reference.writeBytes(element);
        }
        var packets = packets(file);
        int blockAlign;
        Rational timeBase;
        try (var demuxer = new WavDemuxer(MediaSource.of(file))) {
            var track = demuxer.tracks().getFirst();
            assertEquals(Codec.WMA_V2, track.codec());
            assertArrayEquals(chunk(file, "fmt "), track.codecConfig().orElseThrow());
            blockAlign = ByteBuffer.wrap(chunk(file, "fmt ")).order(ByteOrder.LITTLE_ENDIAN).getShort(12);
            timeBase = track.timeBase();
        }
        // ffmpeg returns two blocks per packet, Smalt one: the stream is the same
        assertArrayEquals(reference.toByteArray(), concatenate(packets));
        for (var index = 0; index < packets.size(); index++) {
            assertEquals(blockAlign, packets.get(index).size(), "packet " + index);
            assertEquals(index, packets.get(index).pts());
        }
        assertEquals(new Rational(blockAlign, 8000).reduce(), timeBase, "a block at the 64 kbit/s byte rate");
        var written = remux(file);
        assertArrayEquals(chunk(file, "data"), chunk(written, "data"));
        var again = MuxSupport.save("passthrough-wmav2.wav", written);
        assertArrayEquals(Oracle.decodeAudio(path), Oracle.decodeAudio(again));
        assertEquals("wmav2", ContainerProbe.probe(again).streams().getFirst().codecName());
        Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-v", "error", "-xerror", "-i", again.toString(),
                "-f", "null", "-"));
    }
}
