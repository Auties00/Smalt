package com.github.auties00.smalt.container.caf;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.ContainerProbe;
import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.internal.codec.AudioConfigs;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the CAF formats of FLAC, AMR-NB and AMR-WB: FFmpeg's CAF output against ffprobe's packets, the files {@link CafMuxer} writes against
 * FFmpeg's decode of their source and against Core Audio's chunk layout, and the round trip through
 * {@link CafDemuxer}.
 */
@DisplayName("CAF FLAC and AMR")
class CafSpeechLosslessTest {
    static ContainerProbe.Demuxed read(byte[] file) throws IOException, MediaException, InterruptedException {
        try (var demuxer = new CafDemuxer(MediaSource.of(file))) {
            return ContainerProbe.demuxAll(demuxer);
        }
    }

    static byte[] concatenate(List<byte[]> packets) {
        var out = new ByteArrayOutputStream();
        for (var element : packets) {
            out.writeBytes(element);
        }
        return out.toByteArray();
    }

    static byte[] concatenatePackets(List<Packet> packets) {
        return concatenate(packets.stream().map(Packet::data).toList());
    }

    /** Returns the body of the first chunk of a type. */
    static byte[] chunk(byte[] file, String type) {
        var offset = CafTest.indexOf(file, type);
        var size = ByteBuffer.wrap(file, offset + 4, 8).getLong();
        return Arrays.copyOfRange(file, offset + 12, offset + 12 + (int) size);
    }

    /** Asserts that ffmpeg decodes a file written by the muxer exactly as it decodes the file's source. */
    static void assertSameDecode(Path source, String name, byte[] written) throws IOException {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var file = MuxSupport.save(name, written);
        Oracle.assertFfmpegDecodes(file);
        assertArrayEquals(Oracle.decodeAudio(source), Oracle.decodeAudio(file), name + " decodes as its source");
    }

    static Stream<Arguments> ffmpegFiles() throws IOException {
        var amr = Conformance.vector("mpegff-male_amr122.3gp").toString();
        return Stream.of(
                Arguments.of(Codec.AMR_NB, "samr", 0, 160, List.of("-i", amr, "-vn")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("ffmpegFiles")
    @DisplayName("reads FFmpeg's CAF file as ffprobe does and writes it back with the same desc chunk, so that FFmpeg"
            + " decodes it unchanged")
    void ffmpegFiles(Codec codec, String format, int bytesPerPacket, int framesPerPacket, List<String> input)
            throws Exception {
        var source = Fixtures.ffmpeg("caf", input, List.of("-c:a", "copy"));
        var ours = ContainerProbe.demux(source, CafDemuxer::new);
        var track = (AudioTrack) ours.tracks().getFirst();
        assertEquals(codec, track.codec());
        assertTrue(track.codecConfig().isEmpty());
        var expected = ContainerProbe.packetData(source);
        assertArrayEquals(concatenate(expected), concatenatePackets(ours.order()), "the bytes of the packets");
        var frames = 0L;
        for (var packet : ours.order()) {
            assertEquals(frames, packet.pts());
            frames += packet.duration();
        }
        assertEquals((long) expected.size() * framesPerPacket, frames, "every packet of " + framesPerPacket
                + " frames");
        if (bytesPerPacket == 0) {
            assertEquals(expected.size(), ours.order().size(), "one packet per CAF packet");
        }
        var written = MuxSupport.toMemory(List.of(track), ours.order(), CafMuxer::new);
        var desc = ByteBuffer.wrap(chunk(written, "desc"));
        var original = ByteBuffer.wrap(chunk(Fixtures.read(source), "desc"));
        assertEquals(original.getDouble(), desc.getDouble(), "sample rate");
        var formatId = new byte[4];
        desc.get(formatId);
        assertEquals(format, new String(formatId, StandardCharsets.ISO_8859_1));
        original.getInt();
        desc.getInt();
        original.getInt();
        assertEquals(bytesPerPacket, desc.getInt());
        assertEquals(framesPerPacket, desc.getInt());
        var again = read(written);
        assertArrayEquals(concatenatePackets(ours.order()), concatenatePackets(again.order()));
        assertEquals(track.duration(), ((AudioTrack) again.tracks().getFirst()).duration());
        assertSameDecode(source, "caf-" + codec.name().toLowerCase() + ".caf", written);
    }

    @Test
    @DisplayName("writes FLAC with a dfLa magic cookie that FFmpeg decodes exactly as the source FLAC file")
    void flac() throws Exception {
        var source = Fixtures.tone("flac", 440, 44_100, 2, 1.5, List.of("-sample_fmt", "s16"));
        ContainerProbe.Demuxed input;
        try (var demuxer = Containers.openDemuxer(MediaSource.of(source))) {
            input = ContainerProbe.demuxAll(demuxer);
        }
        var track = (AudioTrack) input.tracks().getFirst();
        var written = MuxSupport.toMemory(List.of(track), input.order(), CafMuxer::new);
        var desc = ByteBuffer.wrap(chunk(written, "desc"));
        desc.getDouble();
        assertEquals(0x666C6163, desc.getInt(), "flac");
        assertEquals(1, desc.getInt(), "16-bit source data");
        assertEquals(0, desc.getInt(), "packets of variable size");
        assertEquals(4608, desc.getInt(), "the block size of every frame but the last");
        var cookie = chunk(written, "kuki");
        assertEquals(cookie.length, ByteBuffer.wrap(cookie).getInt(), "the size of the dfLa box");
        assertEquals("dfLa", new String(cookie, 4, 4, StandardCharsets.US_ASCII));
        assertEquals(0, ByteBuffer.wrap(cookie, 8, 4).getInt(), "version and flags");
        var config = AudioConfigs.flacContainerConfig(track.codecConfig().orElseThrow());
        assertArrayEquals(Arrays.copyOfRange(config, 4, config.length), Arrays.copyOfRange(cookie, 12, cookie.length));
        var again = read(written);
        var read = (AudioTrack) again.tracks().getFirst();
        assertEquals(Codec.FLAC, read.codec());
        assertArrayEquals(config, read.codecConfig().orElseThrow());
        assertEquals(16, read.bitsPerSample());
        assertArrayEquals(concatenatePackets(input.order()), concatenatePackets(again.order()));
        assertEquals(track.duration(), read.duration());
        assertSameDecode(source, "caf-flac.caf", written);
    }

    @Test
    @DisplayName("reads the forms of a FLAC magic cookie and rejects a cookie without STREAMINFO")
    void flacCookies() throws IOException, MediaException, MediaException.Malformed, InterruptedException {
        var source = Fixtures.tone("flac", 440, 48_000, 1, 0.2, List.of());
        byte[] config;
        try (var demuxer = Containers.openDemuxer(MediaSource.of(source))) {
            config = AudioConfigs.flacContainerConfig(demuxer.tracks().getFirst().codecConfig().orElseThrow());
        }
        var blocks = Arrays.copyOfRange(config, 4, config.length);
        var box = CafCookies.flacCookie(config);
        assertArrayEquals(config, CafCookies.flacConfig(box));
        assertArrayEquals(config, CafCookies.flacConfig(Arrays.copyOfRange(box, 8, box.length)));
        assertArrayEquals(config, CafCookies.flacConfig(config));
        assertArrayEquals(config, CafCookies.flacConfig(blocks));
        assertThrows(MediaException.Malformed.class, () -> CafCookies.flacConfig(new byte[]{1, 2, 3}));
    }

    @Test
    @DisplayName("writes AMR-WB as sawb at 16 kHz and reads it back packet for packet")
    void amrWideband() throws Exception {
        Oracle.assumeEncoder("libvo_amrwbenc");
        var source = Fixtures.tone("amr", 300, 16_000, 1, 1.0, List.of("-c:a", "libvo_amrwbenc", "-b:a", "12.65k"));
        ContainerProbe.Demuxed input;
        try (var demuxer = Containers.openDemuxer(MediaSource.of(source))) {
            input = ContainerProbe.demuxAll(demuxer);
        }
        var track = (AudioTrack) input.tracks().getFirst();
        assertEquals(Codec.AMR_WB, track.codec());
        var written = MuxSupport.toMemory(List.of(track), input.order(), CafMuxer::new);
        var desc = ByteBuffer.wrap(chunk(written, "desc"));
        assertEquals(16_000.0, desc.getDouble());
        assertEquals(0x73617762, desc.getInt(), "sawb");
        desc.getInt();
        assertEquals(0, desc.getInt());
        assertEquals(320, desc.getInt());
        var again = read(written);
        assertEquals(Codec.AMR_WB, again.tracks().getFirst().codec());
        assertEquals(input.order().size(), again.order().size());
        for (var index = 0; index < input.order().size(); index++) {
            assertArrayEquals(input.order().get(index).data(), again.order().get(index).data());
            assertEquals(320L * index, again.order().get(index).pts());
        }
    }
}
