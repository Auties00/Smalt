package com.github.auties00.smalt.audio;

import com.github.auties00.smalt.container.matroska.MatroskaDemuxer;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Packets;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What counts as a pause between two packets: a difference that rounded timestamps explain never does, from the first
 * packet on and however often it comes, and a larger one always does.
 */
@DisplayName("gaps between packets")
class PacketTimelineTest {
    private static final int RATE = 44_100;

    /** Two milliseconds and one sample. */
    private static final long TOLERANCE = 90;

    private static long fills(long[] starts, int samples) {
        var timeline = new PacketTimeline(TOLERANCE, TOLERANCE, false);
        var total = 0L;
        for (var start : starts) {
            total += timeline.place(start, 0);
            timeline.presented(samples);
        }
        return total;
    }

    @Test
    @DisplayName("times rounded to milliseconds make none, over an hour of packets")
    void rounded() {
        var starts = new long[155_000];
        for (var index = 0; index < starts.length; index++) {
            starts[index] = Math.round(Math.round(index * 1024 * 1000.0 / RATE) * (RATE / 1000.0));
        }
        assertEquals(0, fills(starts, 1024));
    }

    @Test
    @DisplayName("a pause is filled before the second packet and before any later one")
    void paused() {
        for (var at = 1; at < 5; at++) {
            var starts = new long[6];
            for (var index = 0; index < starts.length; index++) {
                starts[index] = index * 1024L + (index >= at ? 441 : 0);
            }
            assertEquals(441, fills(starts, 1024), "before packet " + at);
        }
    }

    @Test
    @DisplayName("times of milliseconds in a container that counts samples make none")
    void copiedRounding() {
        // E-AC-3 that Smalt copied from Matroska into fragmented MP4: frames of 1,536 samples, 35, 35 and 34 ms apart
        var timeline = new PacketTimeline(0, TOLERANCE, false);
        for (var start : new long[]{0, 1544, 3087, 4586, 6130, 7673, 9217}) {
            assertEquals(0, timeline.place(start, 0), "at " + start);
            timeline.presented(1536);
        }
    }

    @Test
    @DisplayName("a single sample is a pause once exact times were seen")
    void exactPause() {
        var timeline = new PacketTimeline(0, TOLERANCE, false);
        for (var start : new long[]{0, 1024, 2049, 3073}) {
            assertEquals(start == 2049 ? 1 : 0, timeline.place(start, 0), "at " + start);
            timeline.presented(1024);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0} samples more")
    @org.junit.jupiter.params.provider.ValueSource(ints = {1, 20, 76, 89})
    @DisplayName("a small difference before every packet adds up and is filled")
    void slowClock(int more) {
        var timeline = new PacketTimeline(TOLERANCE, TOLERANCE, false);
        var filled = 0L;
        for (var index = 0; index < 1_000; index++) {
            filled += timeline.place(index * (1024L + more), 0);
            timeline.presented(1024);
            var behind = index * (long) more - filled;
            assertTrue(behind >= 0 && behind <= TOLERANCE, "sound " + behind + " samples early at packet " + index);
        }
    }

    @Test
    @DisplayName("a wrong timestamp that overlaps the packet before it opens none")
    void overlap() {
        assertEquals(0, fills(new long[]{0, 1024, 1500, 3072}, 1024));
    }

    @TempDir
    Path directory;

    @Test
    @DisplayName("laced Vorbis packets are timed by their block sizes, as ffprobe times them")
    void lacedVorbis() throws Exception {
        Oracle.assume(Oracle.Tool.FFMPEG);
        Oracle.assume(Oracle.Tool.MKVMERGE);
        var plain = directory.resolve("plain.mkv");
        Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-v", "error", "-f", "lavfi", "-i",
                "anoisesrc=d=2:r=44100:a=0.3:s=7", "-c:a", "libvorbis", "-bsf:a", "setts=ts=TS+gte(N\\,3)*1000",
                plain.toString()));
        var merged = directory.resolve("merged.mkv");
        Oracle.run(Oracle.Tool.MKVMERGE, Duration.ofMinutes(1), List.of("-q", "-o", merged.toString(),
                plain.toString()));
        var expected = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-show_entries", "packet=pts_time", "-of", "csv=p=0", merged.toString())), StandardCharsets.UTF_8)
                .lines().map(line -> line.replace(",", "").strip()).filter(line -> !line.isEmpty())
                .map(Double::parseDouble).toList();
        try (var demuxer = new MatroskaDemuxer(MediaSource.of(merged))) {
            var track = (AudioTrack) demuxer.tracks().getFirst();
            assertEquals(new Rational(1, 1000), track.timestampPrecision());
            var actual = Packets.readAll(demuxer);
            assertEquals(expected.size(), actual.size());
            for (var index = 0; index < actual.size(); index++) {
                assertTrue(actual.get(index).pts() != Packet.NO_TIMESTAMP, "packet " + index + " has no time");
                assertEquals(expected.get(index), actual.get(index).pts() / (double) RATE, 0.0011, "packet " + index);
            }
        }
    }

    @Test
    @DisplayName("blocks stamped with the end of their sound are given its start, and a real pause stays")
    void vorbisStampedAtTheEnd() throws Exception {
        // its writer of 2011 stamps ends, which differ from the samples by 448 wherever short and long blocks change
        try (var demuxer = new MatroskaDemuxer(MediaSource.of(com.github.auties00.smalt.testkit.Conformance.vector(
                "chromium-bear-320x240.webm")))) {
            var track = (AudioTrack) demuxer.tracks().stream().filter(AudioTrack.class::isInstance).findFirst()
                    .orElseThrow();
            var blocks = com.github.auties00.smalt.internal.codec.VorbisBlocks.of(track.codecConfig().orElseThrow());
            var previous = 0;
            var samples = 0L;
            for (var packet : Packets.readAll(demuxer, track.id())) {
                var block = blocks.block(packet.data());
                assertEquals(samples, com.github.auties00.smalt.internal.codec.PacketTimes.start(packet), 64,
                        "the packet at " + samples);
                samples += previous == 0 ? 0 : previous / 4 + block / 4;
                previous = block;
            }
            // ffmpeg plays as many
            assertEquals(121_024, samples);
        }
    }
}
