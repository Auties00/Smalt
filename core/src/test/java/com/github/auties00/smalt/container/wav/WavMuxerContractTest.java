package com.github.auties00.smalt.container.wav;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.testkit.ValueContract;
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
 * The calling contract of the WAV muxer: one audio track with its rate and layout, declared and tagged before
 * the first packet; a caller's mistake is an {@link IllegalArgumentException} or {@link IllegalStateException}
 * and writes nothing.
 */
@DisplayName("WAV muxer contract")
final class WavMuxerContractTest {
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

    @Test
    @DisplayName("refuses a track it cannot carry, a track without a rate, an unknown codec without its format and a"
            + " second track")
    void tracks() throws Exception {
        try (var muxer = new WavMuxer(MediaSink.memory())) {
            var video = VideoTrack.builder().id(1).codec(Codec.H264).timeBase(Rational.timeBaseOf(25)).width(16)
                    .height(16).build();
            assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(video));
            assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(AudioTrack.builder().id(1)
                    .codec(Codec.PCM_S16LE).timeBase(Rational.timeBaseOf(8000)).layout(ChannelLayout.MONO).build()),
                    "no sample rate");
            assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(AudioTrack.builder().id(1)
                    .codec(Codec.PCM_S16LE).timeBase(Rational.timeBaseOf(8000)).sampleRate(8000).build()),
                    "no layout");
            assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(AudioTrack.builder().id(1)
                    .codec(Codec.UNKNOWN_AUDIO).timeBase(Rational.timeBaseOf(8000)).sampleRate(8000)
                    .layout(ChannelLayout.MONO).codecConfig(new byte[8]).build()), "a format shorter than 16 bytes");
            var pcm = AudioTrack.builder().id(1).codec(Codec.PCM_S16LE).timeBase(Rational.timeBaseOf(8000))
                    .sampleRate(8000).layout(ChannelLayout.MONO).build();
            muxer.addTrack(pcm);
            assertThrows(IllegalStateException.class, () -> muxer.addTrack(pcm), "a second track");
        }
    }

    @Test
    @DisplayName("takes tags, packets and the finish in their order only")
    void order() throws Exception {
        var pcm = Stream.of("wav/s16.wav");
        var memory = MediaSink.memory();
        try (var muxer = new WavMuxer(memory)) {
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
        }
    }

    @Test
    @DisplayName("options compare by their RF64 policy and encapsulation")
    void options() throws Exception {
        ValueContract.check(WavMuxerOptions::defaults, List.of(
                WavMuxerOptions.builder().rf64Policy(WavMuxerOptions.Rf64.ALWAYS).build(),
                WavMuxerOptions.builder().encapsulation(WavMuxerOptions.Encapsulation.IEC61937_PCM).build()));
    }
}
