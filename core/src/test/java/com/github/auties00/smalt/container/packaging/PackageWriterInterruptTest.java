package com.github.auties00.smalt.container.packaging;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.io.FilesInSink;
import com.github.auties00.smalt.testkit.io.InterruptedSink;
import com.github.auties00.smalt.testkit.io.InterruptedWriters;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Interrupts a {@link PackageWriter} at every call of the files it writes, laid end to end in one sink: a call that
 * ends with {@link InterruptedException} has no effect, the same call or another one may follow, and the files equal
 * those of a run that was never interrupted, or of one that never made the call.
 */
final class PackageWriterInterruptTest {
    private static final Path SAMPLES = Path.of("src", "test", "resources", "samples");

    /**
     * The clock time of the first sample, fixed so that the manifests of two runs agree.
     */
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    /**
     * The fields an interrupted finish may change: scratch buffers, the operations an earlier call owes, which it may
     * make, and the test double of the files, whose bytes the test compares.
     */
    private static final Set<String> CACHES = Set.of("CencCipher.block", "CencCipher.chain", "TsMuxer.packet",
            "OwedOutput.owed", "OwedOutput.output");

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "HLS transport stream, adts/aac.aac, 0",
            "HLS packed audio, adts/aac.aac, 0",
            "CMAF low-latency HLS, adts/aac.aac, 0",
            "CMAF low-latency HLS byte ranges, adts/aac.aac, 0",
            "DASH WebM on demand, matroska/vp9-vorbis.webm, 1",
            "DASH CMAF on demand, adts/aac.aac, 0",
            "HLS live window, adts/aac.aac, 0",
            "DASH live window, adts/aac.aac, 0",
            "HLS transport stream held key frames, generated, 0",
            "CMAF HLS held key frames, generated, 0"
    })
    @DisplayName("package writer: an interrupted call has no effect, repeated or with another one in its place")
    void atomic(String kind, String sample, int trackIndex) throws Exception {
        var made = calls(kind, sample, trackIndex);
        var opener = made.opener();
        var calls = new ArrayList<>(made.calls());
        var late = calls.removeLast();
        Throwing.Consumer<PackageWriter> finish = PackageWriter::finish;
        var scenario = new InterruptedWriters.Scenario<>(opener, List.of(), List.copyOf(calls), late, finish, false, CACHES, false, true);
        InterruptedWriters.assertAtomic(kind, scenario, true);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "HLS transport stream, adts/aac.aac, 0",
            "HLS packed audio, adts/aac.aac, 0",
            "CMAF low-latency HLS, adts/aac.aac, 0",
            "CMAF low-latency HLS byte ranges, adts/aac.aac, 0",
            "DASH WebM on demand, matroska/vp9-vorbis.webm, 1",
            "DASH CMAF on demand, adts/aac.aac, 0",
            "HLS live window, adts/aac.aac, 0",
            "DASH live window, adts/aac.aac, 0",
            "HLS transport stream held key frames, generated, 0",
            "CMAF HLS held key frames, generated, 0"
    })
    @DisplayName("package writer: a finish() interrupted before its first file operation is taken back whole")
    void finishTakenBack(String kind, String sample, int trackIndex) throws Exception {
        var scenario = calls(kind, sample, trackIndex);
        var calls = new ArrayList<>(scenario.calls());
        var late = calls.removeLast();
        var plain = MediaSink.memory();
        try (var writer = scenario.opener().open(new InterruptedSink(plain, true))) {
            for (var call : calls) {
                call.accept(writer);
            }
            late.accept(writer);
            writer.finish();
        }
        var memory = MediaSink.memory();
        var sink = new InterruptedSink(memory, true);
        try (var writer = scenario.opener().open(sink)) {
            for (var call : calls) {
                call.accept(writer);
            }
            var before = InterruptedWriters.state(writer, CACHES);
            var bytes = memory.toByteArray();
            sink.arm(sink.calls() + 1, 1, InterruptedSink.Moment.BEFORE);
            assertThrows(InterruptedException.class, writer::finish, kind);
            assertFalse(Thread.currentThread().isInterrupted(), kind + ": the status after the throw");
            var after = InterruptedWriters.state(writer, CACHES);
            var changed = new TreeMap<String, String>();
            before.forEach((path, value) -> changed.put(path, value + " -> " + after.get(path)));
            after.forEach((path, value) -> changed.putIfAbsent(path, "nothing -> " + value));
            changed.keySet().removeIf(path -> Objects.equals(before.get(path), after.get(path)));
            assertEquals(Map.of(), changed, kind + ": the state an interrupted finish() changed");
            assertArrayEquals(bytes, memory.toByteArray(), kind + ": the files after the finish");
            late.accept(writer);
            writer.finish();
        } finally {
            Thread.interrupted();
        }
        assertArrayEquals(plain.toByteArray(), memory.toByteArray(), kind + ": the files of the whole run");
    }

    /**
     * The calls of a scenario.
     *
     * @param opener opens the writer over the files of a sink, again when an opening is interrupted
     * @param calls the packet writes
     */
    private record Calls(InterruptedWriters.Opener<PackageWriter> opener,
                         List<Throwing.Consumer<PackageWriter>> calls) {
    }

    private static Calls calls(String kind, String sample, int trackIndex) throws Exception {
        var options = switch (kind) {
            case "HLS transport stream" -> PackagingOptions.hls().toBuilder().segmentMicros(200_000).build();
            case "HLS packed audio" -> PackagingOptions.hlsPackedAudio().toBuilder().segmentMicros(200_000).build();
            case "CMAF low-latency HLS" -> PackagingOptions.hlsCmaf().toBuilder().segmentMicros(300_000)
                    .presentation(PackagingOptions.Presentation.EVENT).lowLatency(100_000).build();
            case "CMAF low-latency HLS byte ranges" -> PackagingOptions.hlsCmaf().toBuilder().segmentMicros(300_000)
                    .presentation(PackagingOptions.Presentation.EVENT).lowLatency(100_000).byteRanges(true).build();
            case "DASH WebM on demand" -> PackagingOptions.dashOnDemand().toBuilder()
                    .segmentFormat(PackagingOptions.SegmentFormat.WEBM).segmentMicros(200_000).build();
            case "DASH CMAF on demand" -> PackagingOptions.dashOnDemand().toBuilder().segmentMicros(200_000).build();
            case "HLS live window" -> PackagingOptions.hls().toBuilder().segmentMicros(100_000)
                    .presentation(PackagingOptions.Presentation.LIVE).windowSegments(3).removeExpiredSegments(true)
                    .build();
            case "DASH live window" -> PackagingOptions.dash().toBuilder().segmentMicros(100_000)
                    .presentation(PackagingOptions.Presentation.LIVE).windowSegments(3).removeExpiredSegments(true)
                    .build();
            // the key frame at 0.5 s comes before the segment duration, so the packets after it wait for the finish
            case "HLS transport stream held key frames" -> PackagingOptions.hls().toBuilder().segmentMicros(200_000)
                    .presentation(PackagingOptions.Presentation.EVENT).build();
            case "CMAF HLS held key frames" -> PackagingOptions.hlsCmaf().toBuilder().segmentMicros(200_000)
                    .presentation(PackagingOptions.Presentation.EVENT).build();
            default -> throw new IllegalArgumentException(kind);
        };
        var calls = new ArrayList<Throwing.Consumer<PackageWriter>>();
        Track track;
        // key frames at 0, 0.1, 0.4 and 0.5 s of twenty frames, for the packets held after a key frame
        var input = sample.equals("generated") ? Fixtures.ffmpeg("mp4", List.of("-f", "lavfi", "-i",
                "testsrc2=size=160x120:rate=30:duration=1"), List.of("-c:v", "libx264", "-g", "300", "-keyint_min",
                "300", "-sc_threshold", "0", "-bf", "0", "-force_key_frames", "0,0.1,0.4,0.5"))
                : SAMPLES.resolve(sample);
        try (var source = MediaSource.of(input); var demuxer = Containers.openDemuxer(source)) {
            track = demuxer.tracks().get(trackIndex);
            var count = 0;
            for (Packet packet = demuxer.read(); packet != null && count < 20; packet = demuxer.read()) {
                if (packet.trackId() != track.id()) {
                    continue;
                }
                count++;
                var written = packet;
                calls.add(writer -> writer.writePacket("a", written));
            }
        }
        var rendition = Rendition.builder(List.of(track)).name("a").build();
        var fixed = options.toBuilder().programDateTime(START).build();
        InterruptedWriters.Opener<PackageWriter> opener = sink -> {
            var files = new FilesInSink(sink, true);
            while (true) {
                try {
                    return Packager.open(List.of(rendition), files, fixed);
                } catch (InterruptedException interrupted) {
                    // an interrupted creation may be made again over the same files
                }
            }
        };
        return new Calls(opener, calls);
    }
}
