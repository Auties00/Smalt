package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Covers samples whose chunk offset lies past the end of the file, as the ISO/IEC 14496-26 {@code er_hv} streams
 * store their empty samples: {@link Mp4Demuxer} reads an empty one as empty and fails on one that holds bytes.
 */
@DisplayName("MP4 samples past the end of the file")
class Mp4SamplesPastEndTest {
    @Test
    @DisplayName("an empty sample whose offset lies past the end of the file reads as empty; a non-empty one fails")
    void samplesPastTheEnd() throws Exception {
        // AAC LC, 8 kHz, mono
        var track = AudioTrack.builder().id(1).codec(Codec.AAC).timeBase(Rational.timeBaseOf(8000)).sampleRate(8000)
                .layout(ChannelLayout.MONO).codecConfig(new byte[]{0x15, (byte) 0x88}).build();
        for (var size : new int[]{0, 10}) {
            var packets = new ArrayList<Packet>();
            for (var frame = 0; frame < 4; frame++) {
                packets.add(new Packet(1, new byte[size], 1024L * frame, 1024L * frame, 1024, true));
            }
            var output = MuxSupport.toMemory(List.<Track>of(track), packets, Mp4Muxer::new);
            var moved = MovieBoxes.replace(output, "moov",
                    MovieBoxes.shiftChunkOffsets(MovieBoxes.movie(output), 0, 1 << 20));
            try (var demuxer = new Mp4Demuxer(MediaSource.of(moved))) {
                if (size == 0) {
                    for (var i = 0; i < packets.size(); i++) {
                        var packet = demuxer.read();
                        assertEquals(0, packet.data().length, "packet " + i);
                        assertEquals(1024L * i, packet.pts(), "pts " + i);
                    }
                    assertNull(demuxer.read());
                } else {
                    assertThrows(MediaException.Malformed.class, demuxer::read);
                }
            }
        }
    }
}
