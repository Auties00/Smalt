package com.github.auties00.smalt.transcode;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.TrackKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks that a transcode copies the timed metadata tracks of its input into a container that writes them, moved to
 * the kept range.
 */
@DisplayName("Transcoding timed metadata")
class DataTrackTranscodeTest {
    private static byte[] id3(int index) {
        return new byte[]{'I', 'D', '3', 4, 0, 0, 0, 0, 0, 0, (byte) index};
    }

    /** An MP4 of three seconds of 8 kHz PCM and an ID3 timed metadata track with a tag every half second. */
    private static byte[] input() throws Exception {
        var audio = AudioTrack.builder().id(1).codec(Codec.PCM_S16LE).timeBase(Rational.timeBaseOf(8000))
                .sampleRate(8000).layout(ChannelLayout.MONO).bitsPerSample(16).build();
        var tags = DataTrack.builder().id(2).timeBase(Rational.timeBaseOf(1000)).handler("id3").build();
        var sink = MediaSink.memory();
        try (var muxer = new Mp4Muxer(sink)) {
            muxer.addTrack(audio);
            muxer.addTrack(tags);
            for (var index = 0; index < 6; index++) {
                muxer.writePacket(new Packet(1, new byte[4000 * 2], index * 4000L, index * 4000L, 4000, true));
                muxer.writePacket(new Packet(2, id3(index), index * 500L, index * 500L, 500, true));
            }
            muxer.finish();
        }
        return sink.toByteArray();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = OutputContainer.class, names = {"MP4", "MOV"})
    @DisplayName("copies an ID3 timed metadata track, the tags of the kept range on the output timeline")
    void copied(OutputContainer container) throws Exception {
        var output = MediaSink.memory();
        Transcoder.transcode(MediaSource.of(input()), output, TranscodeOptions.builder().container(container)
                .audio(AudioTranscodeOptions.copy()).range(1_000_000, 2_500_000).build());
        try (var demuxer = Containers.openDemuxer(MediaSource.of(output.toByteArray()))) {
            var data = demuxer.tracks().stream().filter(track -> track.kind() == TrackKind.DATA).toList();
            assertEquals(1, data.size(), demuxer.tracks().toString());
            var track = data.getFirst();
            var tags = new ArrayList<Packet>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                if (packet.trackId() == track.id()) {
                    tags.add(packet);
                }
            }
            assertEquals(3, tags.size(), "the tags at 1, 1.5 and 2 seconds");
            for (var index = 0; index < 3; index++) {
                assertArrayEquals(id3(index + 2), tags.get(index).data());
                assertEquals(index * 500_000L, track.timeBase().toMicros(tags.get(index).pts()),
                        "tag " + index + " on the output timeline");
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = OutputContainer.class, names = {"WAV"})
    @DisplayName("leaves it out of a container that does not write it")
    void dropped(OutputContainer container) throws Exception {
        var output = MediaSink.memory();
        Transcoder.transcode(MediaSource.of(input()), output, TranscodeOptions.builder().container(container)
                .audio(AudioTranscodeOptions.copy()).build());
        try (var demuxer = Containers.openDemuxer(MediaSource.of(output.toByteArray()))) {
            assertEquals(List.of(TrackKind.AUDIO), demuxer.tracks().stream().map(track -> track.kind()).toList());
        }
    }
}
