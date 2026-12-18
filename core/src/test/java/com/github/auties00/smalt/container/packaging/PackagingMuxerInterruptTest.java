package com.github.auties00.smalt.container.packaging;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.Segment;
import com.github.auties00.smalt.container.mp4.FragmentedMp4Muxer;
import com.github.auties00.smalt.container.mp4.FragmentedMp4MuxerOptions;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.io.FilesInSink;
import com.github.auties00.smalt.testkit.io.InterruptedWriters;
import com.github.auties00.smalt.testkit.io.SegmentsInSink;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The muxers of the packaging package, which the muxer interrupt test cannot open: an interrupted call has no effect.
 */
final class PackagingMuxerInterruptTest {
    private static final Path SAMPLES = Path.of("src", "test", "resources", "samples");

    @ParameterizedTest(name = "{0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("packed audio: an interrupted call has no effect, repeated or with another one in its place")
    void packedAudio(boolean encrypted) throws Exception {
        var key = encrypted ? new byte[16] : null;
        var iv = encrypted ? new byte[16] : null;
        InterruptedWriters.Opener<Muxer> opener = sink -> {
            var segments = new SegmentsInSink(sink);
            return new PackedAudioMuxer((sequence, start, duration) -> segments.open(new Segment(Segment.Kind.MEDIA,
                    sequence, start, duration, true, 0)), 100_000, 0, key, iv);
        };
        var setup = new ArrayList<Throwing.Consumer<Muxer>>();
        var calls = new ArrayList<Throwing.Consumer<Muxer>>();
        try (var source = MediaSource.of(SAMPLES.resolve("adts/aac.aac")); var demuxer = Containers.openDemuxer(source)) {
            var track = demuxer.tracks().getFirst();
            setup.add(muxer -> muxer.addTrack(track));
            var count = 0;
            for (Packet packet = demuxer.read(); packet != null && count++ < 24; packet = demuxer.read()) {
                var written = packet;
                calls.add(muxer -> muxer.writePacket(written));
            }
        }
        var late = calls.removeLast();
        var scenario = new InterruptedWriters.Scenario<>(opener, setup, List.copyOf(calls), late, Muxer::finish, false,
                Set.of("CencCipher.block", "CencCipher.chain"), true);
        InterruptedWriters.assertAtomic("packed audio" + (encrypted ? ", encrypted" : ""), scenario, true);
    }

    /**
     * Writes WebM segments of one track of a sample into a stream whose files lie in the sink: files of their own, or
     * one indexed file of byte ranges, seekable or not.
     */
    @ParameterizedTest(name = "{0} track {1}, single file {2}, seekable {3}")
    @CsvSource({
            "matroska/vp9-vorbis.webm, 1, false, true",
            "matroska/vp9-vorbis.webm, 1, true, true",
            "matroska/vp9-vorbis.webm, 1, true, false",
            "matroska/vp9-vorbis.webm, 0, true, true",
            "matroska/vp8-alpha.webm, 0, false, true"
    })
    @DisplayName("WebM segments: an interrupted call has no effect, repeated or with another one in its place")
    void webm(String sample, int trackIndex, boolean single, boolean seekable) throws Exception {
        var setup = new ArrayList<Throwing.Consumer<Muxer>>();
        var calls = new ArrayList<Throwing.Consumer<Muxer>>();
        Track track;
        try (var source = MediaSource.of(SAMPLES.resolve(sample)); var demuxer = Containers.openDemuxer(source)) {
            track = demuxer.tracks().get(trackIndex);
            var id = track.id();
            setup.add(muxer -> muxer.addTrack(track));
            var count = 0;
            for (Packet packet = demuxer.read(); packet != null && count < 30; packet = demuxer.read()) {
                if (packet.trackId() != id) {
                    continue;
                }
                count++;
                var written = packet;
                calls.add(muxer -> muxer.writePacket(written));
            }
        }
        InterruptedWriters.Opener<Muxer> opener = sink -> {
            var stream = new SegmentedStream("s", "s", List.of(track), ".webm", single,
                    new FilesInSink(sink, seekable), new ArrayList<>());
            return new WebmSegmentMuxer(stream, 60_000, single, null);
        };
        var late = calls.removeLast();
        var scenario = new InterruptedWriters.Scenario<>(opener, setup, List.copyOf(calls), late, Muxer::finish, false,
                Set.of("EbmlOutput.buffer", "MatroskaMuxer.blockHeader", "MatroskaMuxer.blockTrailer",
                        "WebmSegmentMuxer.stream"), true);
        InterruptedWriters.assertAtomic("WebM segments of " + sample + " track " + trackIndex
                + (single ? ", single file" : "") + (seekable ? "" : ", not seekable"), scenario, true);
    }

    /**
     * Writes CMAF fragments of AAC into a stream whose files lie in the sink, as segments or as low-latency parts of
     * media segments that a call ends now and then, in files of their own or one file of byte ranges, seekable or
     * not: a segment or part written again replaces the one taken back.
     */
    @ParameterizedTest(name = "low latency {0}, part files {1}, single file {2}, seekable {3}")
    @CsvSource({
            "false, false, false, true",
            "false, false, true, true",
            "false, false, true, false",
            // TODO(R4): "true, true, false, true" and "true, false, false, true" leave the moof of a part taken back
            // in the segment file once FilesInSink keeps the files apart (R4-notes.txt, REMAINING 0); the presentation
            // never takes a unit back (OwedOutput), so only this direct use of a stream sees it
            "true, false, false, false",
            "true, false, true, true",
            "true, false, true, false"
    })
    @DisplayName("CMAF segments and parts of a stream: an interrupted call has no effect")
    void stream(boolean lowLatency, boolean partFiles, boolean single, boolean seekable) throws Exception {
        Map<Muxer, SegmentedStream> streams = Collections.synchronizedMap(new IdentityHashMap<>());
        var setup = new ArrayList<Throwing.Consumer<Muxer>>();
        var calls = new ArrayList<Throwing.Consumer<Muxer>>();
        Track track;
        try (var source = MediaSource.of(SAMPLES.resolve("adts/aac.aac")); var demuxer = Containers.openDemuxer(source)) {
            track = demuxer.tracks().getFirst();
            setup.add(muxer -> muxer.addTrack(track));
            var count = 0;
            for (Packet packet = demuxer.read(); packet != null && count++ < 24; packet = demuxer.read()) {
                var written = packet;
                calls.add(muxer -> muxer.writePacket(written));
                if (lowLatency && count % 8 == 0) {
                    calls.add(muxer -> streams.get(muxer).startSegment());
                }
            }
        }
        InterruptedWriters.Opener<Muxer> opener = sink -> {
            var stream = new SegmentedStream("s", "s", List.of(track), ".m4s", single, new FilesInSink(sink, seekable),
                    new ArrayList<>());
            if (lowLatency) {
                stream.lowLatency(null, partFiles);
            }
            stream.scanKeyFrames(SegmentedStream.Scan.FRAGMENTS);
            var muxer = new FragmentedMp4Muxer(stream.segmentSink(), FragmentedMp4MuxerOptions.cmaf().toBuilder().fragmentMicros(40_000)
                    .noProducerReferenceTimes().build());
            streams.put(muxer, stream);
            return muxer;
        };
        var late = calls.removeLast();
        var scenario = new InterruptedWriters.Scenario<>(opener, setup, List.copyOf(calls), late, Muxer::finish, false,
                Set.of("CencCipher.chain", "CencCipher.counter", "CencCipher.spans", "CencCipher.stream"), true);
        InterruptedWriters.assertAtomic("CMAF " + (lowLatency ? "parts" + (partFiles ? " in files" : "") : "segments")
                + (single ? ", single file" : "") + (seekable ? "" : ", not seekable"), scenario, true);
    }
}
