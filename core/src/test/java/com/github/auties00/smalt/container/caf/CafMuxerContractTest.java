package com.github.auties00.smalt.container.caf;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The calling contract of the CAF muxer: one audio track with its rate and layout, declared and tagged before
 * the first packet; a caller's mistake is an {@link IllegalArgumentException} or {@link IllegalStateException}
 * and writes nothing.
 */
@DisplayName("CAF muxer contract")
final class CafMuxerContractTest {
    private static final Path SAMPLES = Path.of("src", "test", "resources", "samples");

    private record Stream(Track track, List<Packet> packets) {
        private static Stream of(String sample) throws Exception {
            try (var source = MediaSource.of(SAMPLES.resolve(sample)); var demuxer = Containers.openDemuxer(source)) {
                var packets = new ArrayList<Packet>();
                for (var packet = demuxer.read(); packet != null && packets.size() < 4; packet = demuxer.read()) {
                    packets.add(packet);
                }
                return new Stream(demuxer.tracks().getFirst(), packets);
            }
        }
    }

    private static AudioTrack amr(Codec codec, int rate, ChannelLayout layout) {
        return AudioTrack.builder().id(1).codec(codec).timeBase(Rational.timeBaseOf(rate)).sampleRate(rate)
                .layout(layout).build();
    }

    @Test
    @DisplayName("refuses a track it cannot carry, AMR in another format than its own, and a track without a rate")
    void tracks() throws Exception {
        try (var muxer = new CafMuxer(MediaSink.memory())) {
            var video = VideoTrack.builder().id(1).codec(Codec.H264).timeBase(Rational.timeBaseOf(25)).width(16)
                    .height(16).build();
            assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(video));
            assertThrows(IllegalArgumentException.class,
                    () -> muxer.addTrack(amr(Codec.AMR_NB, 16_000, ChannelLayout.MONO)), "AMR-NB at 16 kHz");
            assertThrows(IllegalArgumentException.class,
                    () -> muxer.addTrack(amr(Codec.AMR_WB, 16_000, ChannelLayout.STEREO)), "AMR-WB in stereo");
            assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(AudioTrack.builder().id(1)
                    .codec(Codec.PCM_S16LE).timeBase(Rational.timeBaseOf(8000)).layout(ChannelLayout.MONO).build()),
                    "no sample rate");
            muxer.addTrack(amr(Codec.AMR_WB, 16_000, ChannelLayout.MONO));
            assertThrows(IllegalStateException.class, () -> muxer.addTrack(amr(Codec.AMR_WB, 16_000,
                    ChannelLayout.MONO)), "a second track");
        }
    }

    @Test
    @DisplayName("takes tags, packets and the finish in their order only")
    void order() throws Exception {
        var pcm = Stream.of("aiff/s24.aiff");
        var memory = MediaSink.memory();
        try (var muxer = new CafMuxer(memory)) {
            var first = pcm.packets().getFirst();
            assertThrows(IllegalStateException.class, () -> muxer.writePacket(first), "a packet before the track");
            assertThrows(IllegalStateException.class, muxer::finish, "a finish without a track");
            muxer.addTrack(pcm.track());
            muxer.setTags(MediaTags.builder().set(StandardTag.TITLE, "title").build());
            assertThrows(IllegalArgumentException.class, () -> muxer.writePacket(new Packet(pcm.track().id() + 1,
                    first.data(), first.pts(), first.dts(), first.duration(), true)), "a packet of another track");
            assertEquals(0, memory.size(), "a refused packet writes nothing");
            for (var packet : pcm.packets()) {
                muxer.writePacket(packet);
            }
            assertThrows(IllegalStateException.class, () -> muxer.addTrack(pcm.track()), "a track after a packet");
            assertThrows(IllegalStateException.class, () -> muxer.setTags(MediaTags.builder().build()),
                    "tags after a packet");
            muxer.finish();
            assertThrows(IllegalStateException.class, () -> muxer.writePacket(first), "a packet after the finish");
            assertThrows(IllegalStateException.class, muxer::finish, "a second finish");
        }
    }
}
