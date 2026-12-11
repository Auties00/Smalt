package com.github.auties00.smalt.container.ts;

import com.github.auties00.smalt.container.ContainerProbe;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.ThirdPartyDemux;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackKind;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers {@link TsDemuxerOptions#allPrograms()}: the streams of every program of a multi-program transport stream
 * (ISO/IEC 13818-1 clause 2.4.4) exposed together, checked against ffprobe, which lists the streams of every program,
 * and against the demuxer reading each program alone.
 */
@DisplayName("MPEG-TS demuxing of every program")
class TsAllProgramsTest {
    /** The options that expose every program. */
    private static final TsDemuxerOptions ALL = TsDemuxerOptions.builder().allPrograms().build();

    /** Opens a demuxer of every program. */
    private static final Throwing.Function<MediaSource, Demuxer> ALL_PROGRAMS = source -> new TsDemuxer(source, ALL);

    /**
     * An H.264 video and two MPEG audio tones that ffmpeg writes as two programs sharing the video: program 1 the
     * video and the 440 Hz tone, program 2 the video and the 880 Hz tone.
     */
    static Path sharedVideo() throws IOException {
        return Fixtures.ffmpeg("ts", List.of(
                "-f", "lavfi", "-i", "testsrc2=size=160x120:rate=30:duration=3",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=3",
                "-f", "lavfi", "-i", "sine=frequency=880:sample_rate=48000:duration=3"),
                List.of("-map", "0", "-map", "1", "-map", "2", "-c:v", "libx264", "-preset", "ultrafast", "-g", "30",
                        "-c:a", "mp2", "-program", "program_num=1:title=One:st=0:st=1",
                        "-program", "program_num=2:title=Two:st=0:st=2", "-f", "mpegts"));
    }

    @Test
    @DisplayName("options: all programs is a selection of its own, which a program number or the first replaces")
    void options() {
        assertTrue(ALL.allPrograms());
        assertTrue(ALL.program().isEmpty());
        assertFalse(TsDemuxerOptions.defaults().allPrograms());
        assertEquals(ALL, TsDemuxerOptions.builder().allPrograms().build());
        assertEquals(ALL, ALL.toBuilder().build());
        assertFalse(ALL.equals(TsDemuxerOptions.defaults()));
        assertTrue(ALL.toString().contains("program=all"), ALL.toString());
        var numbered = ALL.toBuilder().program(7).build();
        assertFalse(numbered.allPrograms());
        assertEquals(7, numbered.program().getAsInt());
        assertEquals(TsDemuxerOptions.defaults(), ALL.toBuilder().firstProgram().build());
    }

    @Test
    @DisplayName("exposes both programs of an ISDB broadcast capture as ffprobe lists them, each as read alone")
    void broadcastCapture() throws Exception {
        // TSDuck's ISDB-T capture: 204-byte packets, programs 23608 (one-seg) and 23584 (H.264, LATM, ARIB captions)
        var file = Conformance.vector("tsduck-test-170.ts");
        var ours = ThirdPartyDemux.assertTransportStream(file, ALL_PROGRAMS);
        var probed = TsProgramsTest.ffprobePrograms(file);
        assertEquals(2, probed.size());
        try (var demuxer = new TsDemuxer(MediaSource.of(file), ALL)) {
            assertEquals(Set.copyOf(probed.keySet()), numbers(demuxer.exposedPrograms()));
            assertEquals(demuxer.exposedPrograms().getFirst(), demuxer.program());
            assertProgramsMatch(demuxer, probed);
            assertEachProgramAlone(file, ours, demuxer);
            // both programs carry H.264 and LATM AAC
            for (var program : demuxer.exposedPrograms()) {
                var kinds = demuxer.tracks().stream()
                        .filter(track -> demuxer.programOf(track.id()).orElseThrow().equals(program))
                        .map(Track::kind).collect(java.util.stream.Collectors.toSet());
                assertTrue(kinds.containsAll(Set.of(TrackKind.VIDEO, TrackKind.AUDIO)), program + ": " + kinds);
            }
        }
    }

    @Test
    @DisplayName("exposes a stream two programs list once, as a track of the first, and the other streams of both")
    void sharedStream() throws Exception {
        var file = sharedVideo();
        var probed = TsProgramsTest.ffprobePrograms(file);
        assertEquals("256,257", probed.get(1).get("streams"));
        assertEquals("256,258", probed.get(2).get("streams"));
        var ours = ThirdPartyDemux.assertTransportStream(file, ALL_PROGRAMS);
        assertEquals(List.of(256, 257, 258), ours.tracks().stream().map(Track::id).toList());
        try (var demuxer = new TsDemuxer(MediaSource.of(file), ALL)) {
            assertEquals(List.of(1, 2), demuxer.exposedPrograms().stream().map(TsProgram::number).toList());
            assertEquals(1, demuxer.programOf(256).orElseThrow().number(), "the first program that lists it");
            assertEquals(1, demuxer.programOf(257).orElseThrow().number());
            assertEquals(2, demuxer.programOf(258).orElseThrow().number());
            assertTrue(demuxer.programOf(259).isEmpty());
            assertProgramsMatch(demuxer, probed);
            assertEachProgramAlone(file, ours, demuxer);
        }
    }

    @Test
    @DisplayName("reads every program from a source read once, with the same packets")
    void readOnce() throws Exception {
        var file = sharedVideo();
        var data = java.nio.file.Files.readAllBytes(file);
        var sized = ContainerProbe.demux(file, ALL_PROGRAMS);
        try (var demuxer = new TsDemuxer(MediaSource.of(new ByteArrayInputStream(data), -1), ALL)) {
            var once = ContainerProbe.demuxAll(demuxer);
            assertEquals(sized.tracks(), once.tracks());
            for (var track : sized.tracks()) {
                assertSamePackets("track " + track.id(), sized.packetsOf(track), once.packetsOf(track), 0);
            }
        }
    }

    @Test
    @DisplayName("seeks every program together: each track resumes at its key frame at or before the target")
    void seek() throws Exception {
        var file = sharedVideo();
        var whole = ContainerProbe.demux(file, ALL_PROGRAMS);
        try (var demuxer = new TsDemuxer(MediaSource.of(file), ALL)) {
            var target = 1_500_000L;
            demuxer.seek(target);
            var first = new java.util.HashMap<Integer, Packet>();
            Packet packet;
            while ((packet = demuxer.read()) != null) {
                first.putIfAbsent(packet.trackId(), packet);
            }
            assertEquals(Set.of(256, 257, 258), first.keySet(), "every track continues after the seek");
            for (var track : demuxer.tracks()) {
                var resumed = first.get(track.id());
                assertTrue(resumed.keyframe(), "track " + track.id() + " resumes at a key frame");
                // the packet the read resumes at is the last key frame at or before the target of the whole read
                var expected = whole.packetsOf(track).stream()
                        .filter(candidate -> candidate.keyframe()
                                && track.timeBase().toMicros(candidate.pts()) <= target)
                        .reduce((a, b) -> b).orElseThrow();
                assertTrue(Arrays.equals(expected.data(), resumed.data()), "track " + track.id() + " resumes at "
                        + track.timeBase().toMicros(resumed.pts()) + ", expected "
                        + track.timeBase().toMicros(expected.pts()));
                assertEquals(expected.pts(), resumed.pts(), "track " + track.id());
            }
        }
    }

    /** Asserts that each exposed track belongs to a program whose ffprobe streams list its PID. */
    private static void assertProgramsMatch(TsDemuxer demuxer, Map<Integer, Map<String, String>> probed) {
        for (var track : demuxer.tracks()) {
            var program = demuxer.programOf(track.id()).orElseThrow();
            var streams = Arrays.asList(probed.get(program.number()).get("streams").split(","));
            assertTrue(streams.contains(Integer.toString(track.id())), "PID " + track.id() + " in program "
                    + program.number() + ": " + streams);
            assertTrue(program.elementaryPids().contains(track.id()));
        }
    }

    /**
     * Asserts that each program read alone exposes a subset of the tracks of the read of every program, with the
     * same packets: the same payloads at the same distances from the first.
     */
    private static void assertEachProgramAlone(Path file, ContainerProbe.Demuxed all, TsDemuxer demuxer)
            throws Exception {
        var covered = new HashSet<Integer>();
        for (var program : demuxer.exposedPrograms()) {
            var options = TsDemuxerOptions.builder().program(program.number()).build();
            var alone = ContainerProbe.demux(file, source -> new TsDemuxer(source, options));
            assertFalse(alone.tracks().isEmpty());
            for (var track : alone.tracks()) {
                var same = all.tracks().stream().filter(candidate -> candidate.id() == track.id()).findFirst()
                        .orElseThrow(() -> new AssertionError("program " + program.number() + " track " + track.id()
                                + " is not exposed with every program"));
                assertEquals(track.codec(), same.codec());
                assertEquals(track.kind() == TrackKind.DATA, same.kind() == TrackKind.DATA);
                assertSamePackets("program " + program.number() + " track " + track.id(), alone.packetsOf(track),
                        all.packetsOf(same), 1);
                covered.add(track.id());
            }
        }
        assertEquals(all.tracks().stream().map(Track::id).collect(java.util.stream.Collectors.toSet()), covered,
                "every track of every program is the track of a program read alone");
    }

    /**
     * Asserts two reads of a track hold the same packets, their presentation times the same distances from the
     * first one's.
     *
     * @param tolerance the packets one read may have more at either end, the last PES of a stream that one reading
     * completes at the end of the file
     */
    private static void assertSamePackets(String label, List<Packet> expected, List<Packet> actual, int tolerance) {
        assertFalse(expected.isEmpty(), label + " has packets");
        assertTrue(Math.abs(expected.size() - actual.size()) <= tolerance, label + ": " + expected.size() + " and "
                + actual.size() + " packets");
        var count = Math.min(expected.size(), actual.size());
        var expectedOrigin = expected.getFirst().pts();
        var actualOrigin = actual.getFirst().pts();
        for (var index = 0; index < count; index++) {
            var want = expected.get(index);
            var got = actual.get(index);
            assertTrue(Arrays.equals(want.data(), got.data()), label + " packet " + index + " data");
            assertEquals(want.keyframe(), got.keyframe(), label + " packet " + index + " key frame");
            if (want.pts() != Packet.NO_TIMESTAMP && expectedOrigin != Packet.NO_TIMESTAMP) {
                assertEquals(want.pts() - expectedOrigin, got.pts() - actualOrigin, label + " packet " + index + " pts");
            }
        }
    }

    private static Set<Integer> numbers(List<TsProgram> programs) {
        var numbers = new HashSet<Integer>();
        for (var program : programs) {
            numbers.add(program.number());
        }
        return numbers;
    }
}
