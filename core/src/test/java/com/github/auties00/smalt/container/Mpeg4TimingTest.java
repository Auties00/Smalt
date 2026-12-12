package com.github.auties00.smalt.container;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the timestamps and seeking of {@link Mpeg4VideoDemuxer}: VOP times of MPEG-4 Part 2 streams with B-VOPs,
 * group of VOP headers and irregular frame times, checked against the times ffmpeg's encoder stored in an MP4 file
 * holding the same pictures; temporal references of H.263 streams, wrapping and with a custom picture clock; seeks
 * that resume with the timestamps of a linear read; and damaged streams.
 */
@DisplayName("MPEG-4 Part 2 and H.263 elementary stream timing")
class Mpeg4TimingTest {
    private static Path encode(String extension, String filter, List<String> codec) throws IOException {
        var output = new ArrayList<>(List.of("-vf", filter, "-fps_mode", "passthrough", "-an"));
        output.addAll(codec);
        return Fixtures.ffmpeg(extension, List.of("-f", "lavfi", "-i", "testsrc2=size=176x144:rate=30:duration=4"),
                output);
    }

    /** Copies the pictures of a file into an elementary stream, MPEG-4 with its headers before every key picture. */
    private static byte[] copyToElementary(Path file, String format) throws IOException {
        var arguments = new ArrayList<>(List.of("-v", "error", "-i", file.toString(), "-c", "copy"));
        if (format.equals("m4v")) {
            arguments.addAll(List.of("-bsf:v", "dump_extra"));
        }
        arguments.addAll(List.of("-f", format, "-"));
        return Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), arguments);
    }

    private static List<Packet> readAll(Demuxer demuxer) throws IOException, MediaException, InterruptedException {
        var packets = new ArrayList<Packet>();
        for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
            packets.add(packet);
        }
        return packets;
    }

    private static void assertDecodingTimes(List<Packet> packets) {
        for (var i = 0; i < packets.size(); i++) {
            var packet = packets.get(i);
            assertTrue(packet.dts() <= packet.pts(), "dts after pts at " + i);
            if (i > 0) {
                assertTrue(packet.dts() >= packets.get(i - 1).dts(), "decreasing dts at " + i);
            }
        }
    }

    /** Asserts that two timestamps relative to their first values are the same time, exactly. */
    private static void assertSameTimes(List<Packet> expected, Rational expectedBase, List<Packet> actual,
                                        Rational actualBase) {
        assertEquals(expected.size(), actual.size(), "pictures");
        var expectedFirst = expected.getFirst().pts();
        var actualFirst = actual.getFirst().pts();
        for (var i = 0; i < expected.size(); i++) {
            var want = (expected.get(i).pts() - expectedFirst) * expectedBase.numerator() * actualBase.denominator();
            var got = (actual.get(i).pts() - actualFirst) * actualBase.numerator() * expectedBase.denominator();
            assertEquals(want, got, "time of picture " + i);
        }
    }

    private static void assertSeeks(byte[] stream, Rational timeBase) throws IOException, MediaException,
            InterruptedException {
        List<Packet> linear;
        try (var demuxer = Containers.openDemuxer(MediaSource.of(stream))) {
            assertTrue(demuxer.isSeekable());
            assertEquals(-1, demuxer.durationMicros());
            linear = readAll(demuxer);
        }
        try (var demuxer = Containers.openDemuxer(MediaSource.of(stream))) {
            for (var seconds : new double[]{2.5, 0.0, 1.1, 3.9, 9.0, -1.0, 0.7}) {
                demuxer.seek((long) (seconds * 1_000_000));
                var after = readAll(demuxer);
                var target = Math.floorDiv((long) (seconds * 1_000_000) * timeBase.denominator(),
                        1_000_000L * timeBase.numerator());
                if (seconds >= 4) {
                    assertTrue(after.isEmpty(), "nothing after the end");
                    continue;
                }
                var start = -1;
                for (var i = 0; i < linear.size(); i++) {
                    var packet = linear.get(i);
                    if (packet.keyframe() && packet.pts() <= Math.max(0, target)
                            && (start < 0 || packet.pts() > linear.get(start).pts())) {
                        start = i;
                    }
                }
                var expected = linear.subList(start, linear.size());
                assertEquals(expected.size(), after.size(), "packets after a seek to " + seconds);
                for (var i = 0; i < after.size(); i++) {
                    assertArrayEquals(expected.get(i).data(), after.get(i).data(), "packet " + i);
                    assertEquals(expected.get(i).pts(), after.get(i).pts(), "pts of packet " + i);
                    assertEquals(expected.get(i).dts(), after.get(i).dts(), "dts of packet " + i);
                }
            }
            var duration = demuxer.durationMicros();
            assertTrue(Math.abs(duration - 4_000_000) < 70_000, "duration " + duration);
        }
    }
}
