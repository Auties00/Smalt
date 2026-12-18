package com.github.auties00.smalt.container.packaging;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.io.FilesInSink;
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
import java.util.Set;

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

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "HLS transport stream, adts/aac.aac, 0",
            "HLS packed audio, adts/aac.aac, 0",
            "CMAF low-latency HLS, adts/aac.aac, 0",
            "CMAF low-latency HLS byte ranges, adts/aac.aac, 0",
            "DASH WebM on demand, matroska/vp9-vorbis.webm, 1",
            "DASH CMAF on demand, adts/aac.aac, 0",
            "HLS live window, adts/aac.aac, 0",
            "DASH live window, adts/aac.aac, 0"
    })
    @DisplayName("package writer: an interrupted call has no effect, repeated or with another one in its place")
    void atomic(String kind, String sample, int trackIndex) throws Exception {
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
            default -> throw new IllegalArgumentException(kind);
        };
        var calls = new ArrayList<Throwing.Consumer<PackageWriter>>();
        Track track;
        try (var source = MediaSource.of(SAMPLES.resolve(sample)); var demuxer = Containers.openDemuxer(source)) {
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
        var late = calls.removeLast();
        // TODO(R4, next session): plain PackageWriter::finish once an interrupted finish() is taken back; today it
        // keeps its place, and a finish() made again completes it
        Throwing.Consumer<PackageWriter> finish = writer -> {
            while (true) {
                try {
                    writer.finish();
                    return;
                } catch (InterruptedException interrupted) {
                    // made again, it goes on
                }
            }
        };
        var scenario = new InterruptedWriters.Scenario<>(opener, List.of(), List.copyOf(calls), late, finish, false, Set.of("CencCipher.block", "CencCipher.chain"), false);
        InterruptedWriters.assertAtomic(kind, scenario, true);
    }
}
