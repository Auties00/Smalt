package com.github.auties00.smalt.container.ts;

import com.github.auties00.smalt.container.ContainerProbe;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the transport stream demuxer's SCTE 27 track (message bodies, segments joined, in-cue times across the wrap
 * of the 32-bit clock, immediate messages, the display durations) on the vector that
 * tools/testdata/scte27/make-scte27.py writes from ANSI/SCTE 27; the structure of the stream is checked against
 * ffprobe. The subtitles are carried, not decoded.
 */
@DisplayName("SCTE 27 subtitles in MPEG-TS")
class TsScte27Test {
    private static final String VECTOR = "smalt-scte27-subtitles.ts";

    /**
     * The first PES timestamp of the program, the origin of the timeline.
     */
    private static final long START = (1L << 32) - 3 * 90_000L;

    private static Track subtitles(ContainerProbe.Demuxed demuxed) {
        return demuxed.tracks().stream().filter(track -> track.codec() == Codec.SCTE27_SUBTITLE).findFirst()
                .orElseThrow(() -> new AssertionError("no SCTE 27 track"));
    }

    @Test
    @DisplayName("demuxes the subtitle messages of stream type 0x82 with their in-cue times and durations")
    void demuxes() throws Exception {
        var file = Conformance.vector(VECTOR);
        var probe = ContainerProbe.probe(file);
        var stream = probe.streams().stream().filter(candidate -> "0x101".equals(candidate.get("id"))).findFirst()
                .orElseThrow(() -> new AssertionError("ffprobe has no PID 0x101"));
        assertEquals("0x0082", stream.get("codec_tag"), "ffprobe's stream type");
        var demuxed = ContainerProbe.demux(file, Containers::openDemuxer);
        var track = subtitles(demuxed);
        assertEquals(0x101, track.id());
        assertEquals("eng", track.language().orElseThrow());
        var packets = demuxed.packetsOf(track);
        // the five messages, the one of a reserved display standard; the one whose CRC fails is dropped
        var times = new long[]{90_000, 180_000, 315_000, 405_000, 540_000, 810_000};
        var durations = new long[]{60 * 3003, 90 * 3003, 48 * 3003, Packet.UNKNOWN_DURATION, 50 * 3600,
                (120 * 3003) / 2};
        assertEquals(times.length, packets.size(), "packets");
        for (var index = 0; index < packets.size(); index++) {
            var packet = packets.get(index);
            assertEquals(times[index], packet.pts(), "packet " + index + " time");
            assertEquals(durations[index], packet.duration(), "packet " + index + " duration");
            assertEquals('e', packet.data()[0], "a message body starts with its language");
        }
        var segmented = packets.get(2).data();
        var bitmapLength = (segmented[10] & 0xFF) << 8 | (segmented[11] & 0xFF);
        assertTrue(segmented.length >= 12 + bitmapLength && bitmapLength > 1024, "the joined segments");
        var wrapped = (segmented[4] & 0xFFL) << 24 | (segmented[5] & 0xFFL) << 16 | (segmented[6] & 0xFFL) << 8
                | (segmented[7] & 0xFFL);
        assertEquals((START + 315_000) & 0xFFFFFFFFL, wrapped, "an in-cue time after the 32-bit wrap");
        assertTrue((packets.get(4).data()[3] & 0x40) != 0, "the immediate message");
    }
}
