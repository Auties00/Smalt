package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The end of a track whose pictures are decoded in another order than they are shown, which the steps between decoding
 * times do not tell.
 */
@DisplayName("the end of reordered pictures")
class ReorderedEndTest {
    /** I, P, then two B pictures between them, at 24 Hz, with a pause of 21 frames before the last group. */
    private static List<Packet> packets(boolean decodingTimes) {
        var times = new int[]{0, 3, 1, 2, 6, 4, 5, 30, 28, 29};
        var decode = new int[]{-1, 0, 1, 2, 3, 4, 5, 6, 28, 29};
        var packets = new ArrayList<Packet>();
        for (var index = 0; index < times.length; index++) {
            packets.add(new Packet(1, new byte[]{1, 2, 3}, times[index], decodingTimes ? decode[index]
                    : Packet.NO_TIMESTAMP, 1, index == 0));
        }
        return packets;
    }

    private static VideoTrack track() {
        return VideoTrack.builder().id(1).codec(Codec.H264).timeBase(new Rational(1, 24)).width(64).height(48)
                .codecConfig(new byte[]{1, 66, 0, 10, (byte) 0xFF, (byte) 0xE1, 0, 4, 0x67, 66, 0, 10, 1, 0, 4, 0x68, (byte) 0xCE,
                        0x38, (byte) 0x80}).build();
    }

    @ParameterizedTest(name = "decoding times {0}, fragmented {1}")
    @CsvSource({"true, false", "false, false", "true, true", "false, true"})
    @DisplayName("is that of the picture shown last, whatever pause lies before it")
    void pause(boolean decodingTimes, boolean fragmented) throws Exception {
        var file = MuxSupport.toMemory(List.of(track()), packets(decodingTimes), sink -> fragmented
                ? new FragmentedMp4Muxer(sink, FragmentedMp4MuxerOptions.defaults()) : new Mp4Muxer(sink));
        try (Demuxer demuxer = new Mp4Demuxer(MediaSource.of(file))) {
            assertEquals(31_000_000 / 24.0, demuxer.durationMicros(), 1000);
        }
    }

    @Test
    @DisplayName("of an open group is not that of the key frame after it")
    void openGroup() throws Exception {
        var packets = new ArrayList<Packet>();
        for (var group = 0; group < 4; group++) {
            // an open group: the key frame is decoded before the two pictures shown before it
            var base = group * 3;
            packets.add(new Packet(1, new byte[]{1, 2, 3}, base + 2, Packet.NO_TIMESTAMP, 1, true));
            packets.add(new Packet(1, new byte[]{4, 5, 6}, base, Packet.NO_TIMESTAMP, 1, false));
            packets.add(new Packet(1, new byte[]{7, 8, 9}, base + 1, Packet.NO_TIMESTAMP, 1, false));
        }
        var file = MuxSupport.toMemory(List.of(track()), packets, sink -> new FragmentedMp4Muxer(sink,
                FragmentedMp4MuxerOptions.builder().fragmentMicros(1).build()));
        for (var packet : Mp4EdgeCaseTest.demux(file).order()) {
            assertEquals(1, packet.duration());
        }
    }
}
