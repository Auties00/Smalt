package com.github.auties00.smalt.container;

import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.container.mp4.FragmentedMp4Muxer;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.container.mp4.Mp4MuxerOptions;
import com.github.auties00.smalt.container.mp4.Mp4Remuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketSideData;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A track whose sample descriptions name different codecs (ISO/IEC 14496-12 clause 8.5.2): the MP4 muxer writes a
 * description per codec when a packet's {@link PacketSideData#newTrack()} switches it, the demuxer gives the first
 * packet of each run of another description the track as that description establishes it, and a muxer or decoder
 * that cannot follow the switch refuses it.
 *
 * <p>The streams are an H.264 clip and an HEVC clip that FFmpeg encoded; the packets read back are compared byte for
 * byte with the packets of those files, and each description's configuration with the one FFmpeg wrote.
 */
@DisplayName("MP4 tracks that switch codec")
class Mp4CodecSwitchTest {
    /** The H.264 clip, its packets and track. */
    private static final ContainerProbe.Demuxed H264 = demux("smalt-switch-h264.mp4");

    /** The HEVC clip, its packets and track. */
    private static final ContainerProbe.Demuxed HEVC = demux("smalt-switch-hevc.mp4");

    /**
     * Demuxes a conformance clip while the class initializes.
     *
     * @param name the clip
     * @return the clip's packets and track
     */
    private static ContainerProbe.Demuxed demux(String name) {
        try {
            return ContainerProbe.demux(Conformance.vector(name), Containers::openDemuxer);
        } catch (Exception exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    @ParameterizedTest(name = "fast start {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("writes a description per codec and reads each run of samples with its codec")
    void roundTrip(boolean fastStart) throws IOException, MediaException.Malformed, MediaException,
            InterruptedException {
        var output = switched(Mp4MuxerOptions.builder().fastStart(fastStart).build());
        MuxSupport.save("codec-switch-" + (fastStart ? "fast-start" : "plain") + ".mp4", output);
        assertEquals(2, descriptions(output));
        assertMatches(MuxSupport.demux(output));
    }

    @Test
    @DisplayName("remuxes a switching track with its descriptions")
    void remux() throws IOException, MediaException, InterruptedException {
        var input = switched(Mp4MuxerOptions.mp4());
        var sink = MediaSink.memory();
        Mp4Remuxer.remux(MediaSource.of(input), sink);
        var output = MuxSupport.validated("codec-switch-remux", sink.toByteArray());
        assertEquals(2, descriptions(output));
        assertMatches(MuxSupport.demux(output));
    }

    @Test
    @DisplayName("passes the switch on to the first packet after a seek")
    void seek() throws IOException, MediaException, InterruptedException {
        var output = switched(Mp4MuxerOptions.mp4());
        try (var demuxer = Containers.openDemuxer(MediaSource.of(output))) {
            demuxer.seek(500_000);
            var first = demuxer.read();
            var track = first.sideData().newTrack().orElseThrow();
            assertEquals(Codec.HEVC, track.codec());
            assertArrayEquals(HEVC.tracks().getFirst().codecConfig().orElseThrow(),
                    first.sideData().newCodecConfig().orElseThrow());
        }
    }

    @Test
    @DisplayName("refuses a switch in a muxer that stores one codec per track")
    void refused() throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.CapacityExceeded, InterruptedException {
        var h264 = (VideoTrack) H264.tracks().getFirst();
        for (var muxer : List.of(new MatroskaMuxer(MediaSink.memory()), new FragmentedMp4Muxer(MediaSink.memory()))) {
            try (muxer) {
                muxer.addTrack(h264);
                muxer.writePacket(H264.order().getFirst());
                var packet = switchPacket(HEVC.order().getFirst(), HEVC.tracks().getFirst());
                assertThrows(MediaException.Unsupported.class, () -> muxer.writePacket(packet));
            }
        }
    }

    @Test
    @DisplayName("refuses a switch to a codec the brand cannot store")
    void refusedByBrand() throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.CapacityExceeded, InterruptedException {
        var h264 = (VideoTrack) H264.tracks().getFirst();
        var vp8 = h264.toBuilder().codec(Codec.VP8).codecConfig(new byte[]{1, 0, 0, 0, 0, 0, 0, 0}).build();
        try (var muxer = new Mp4Muxer(MediaSink.memory(), Mp4MuxerOptions.threeGpp())) {
            muxer.addTrack(h264);
            muxer.writePacket(H264.order().getFirst());
            var packet = switchPacket(HEVC.order().getFirst(), vp8);
            assertThrows(MediaException.Unsupported.class, () -> muxer.writePacket(packet));
        }
    }

    /** Writes the H.264 clip, then the HEVC clip after it, then the H.264 clip again, in one track. */
    private static byte[] switched(Mp4MuxerOptions options) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        var h264 = (VideoTrack) H264.tracks().getFirst();
        var sink = MediaSink.memory();
        try (var muxer = new Mp4Muxer(sink, options)) {
            muxer.addTrack(h264);
            for (var packet : expected()) {
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        return MuxSupport.validated("codec-switch", sink.toByteArray());
    }

    /** The packets of the switching track: the H.264 clip, the HEVC clip, the H.264 clip, back to back. */
    private static List<Packet> expected() {
        var packets = new ArrayList<Packet>();
        var h264 = H264.tracks().getFirst();
        var hevc = HEVC.tracks().getFirst();
        var offset = 0L;
        for (var part : List.of(H264, HEVC, H264)) {
            var source = part.order();
            var scale = part.tracks().getFirst().timeBase();
            var end = 0L;
            for (var index = 0; index < source.size(); index++) {
                var packet = source.get(index);
                var pts = scale.rescale(packet.pts(), h264.timeBase()) + offset;
                var dts = scale.rescale(packet.dts(), h264.timeBase()) + offset;
                var duration = scale.rescale(packet.duration(), h264.timeBase());
                end = Math.max(end, pts + duration);
                var moved = new Packet(h264.id(), packet.data(), pts, dts, duration, packet.flags(),
                        PacketSideData.NONE);
                if (index == 0 && !packets.isEmpty()) {
                    moved = switchPacket(moved, part == HEVC ? hevc : h264);
                }
                packets.add(moved);
            }
            offset = end;
        }
        return packets;
    }

    /** Gives a packet the side data that switches its track to another description. */
    private static Packet switchPacket(Packet packet, Track track) {
        var described = ((VideoTrack) track).toBuilder().id(packet.trackId())
                .timeBase(H264.tracks().getFirst().timeBase()).build();
        return packet.withSideData(PacketSideData.builder().newTrack(described)
                .newCodecConfig(described.codecConfig().orElse(null)).build());
    }

    /** Asserts that a demuxed switching track holds the expected packets and signals each switch. */
    private static void assertMatches(ContainerProbe.Demuxed demuxed) {
        var expected = expected();
        assertEquals(1, demuxed.tracks().size());
        assertEquals(Codec.H264, demuxed.tracks().getFirst().codec());
        var packets = demuxed.order();
        assertEquals(expected.size(), packets.size());
        var switches = 0;
        for (var index = 0; index < packets.size(); index++) {
            var packet = packets.get(index);
            assertArrayEquals(expected.get(index).data(), packet.data(), "packet " + index);
            var want = expected.get(index).sideData().newTrack().orElse(null);
            var got = packet.sideData().newTrack().orElse(null);
            if (want == null) {
                assertNull(got, "packet " + index);
                continue;
            }
            switches++;
            assertEquals(want.codec(), got.codec(), "packet " + index);
            assertArrayEquals(want.codecConfig().orElseThrow(), got.codecConfig().orElseThrow());
            assertArrayEquals(want.codecConfig().orElseThrow(), packet.sideData().newCodecConfig().orElseThrow());
            var video = (VideoTrack) got;
            assertEquals(176, video.width());
            assertEquals(144, video.height());
        }
        assertEquals(2, switches);
    }

    /** Returns the entry count of the first stsd box of a file. */
    private static int descriptions(byte[] file) {
        for (var index = 0; index + 12 < file.length; index++) {
            if (file[index] == 's' && file[index + 1] == 't' && file[index + 2] == 's' && file[index + 3] == 'd') {
                return (file[index + 8] & 0xFF) << 24 | (file[index + 9] & 0xFF) << 16 | (file[index + 10] & 0xFF) << 8
                        | file[index + 11] & 0xFF;
            }
        }
        throw new AssertionError("no stsd");
    }
}
