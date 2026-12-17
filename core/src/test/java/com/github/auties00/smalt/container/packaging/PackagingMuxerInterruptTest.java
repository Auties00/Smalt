package com.github.auties00.smalt.container.packaging;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.Segment;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.io.InterruptedWriters;
import com.github.auties00.smalt.testkit.io.SegmentsInSink;
import com.github.auties00.smalt.track.Packet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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
}
