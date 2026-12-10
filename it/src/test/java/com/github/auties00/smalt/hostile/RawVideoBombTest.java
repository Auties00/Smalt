package com.github.auties00.smalt.hostile;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.RawPixelFormat;
import com.github.auties00.smalt.video.RawVideoFormat;
import com.github.auties00.smalt.video.VideoDecoderOptions;
import com.github.auties00.smalt.video.VideoDecoders;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static com.github.auties00.smalt.hostile.Hostile.LIMITS;
import static com.github.auties00.smalt.hostile.Hostile.assertRejected;

/**
 * Raw video tracks whose size is over the limits must be rejected with {@link MediaException.LimitExceeded} when their
 * decoder is created, before a frame buffer is allocated.
 */
@DisplayName("Raw video declaring pictures over the limits")
class RawVideoBombTest {
    @Test
    @DisplayName("a raw video track over the limits is rejected when its decoder is created")
    void rawVideo() {
        var track = VideoTrack.builder().id(1).codec(Codec.RAW_VIDEO).timeBase(new Rational(1, 25)).width(5008)
                .height(16).codecConfig(RawVideoFormat.of(RawPixelFormat.YUV444P, 16).toCodecConfig()).build();
        assertRejected("raw video 5008x16", MediaException.LimitExceeded.class, () -> {
            try (var decoder = VideoDecoders.create(track, VideoDecoderOptions.builder().limits(LIMITS).build())) {
                Codecs.decode(decoder, new Packet(1, new byte[16], 0, 0, 1, true), frame -> {
                });
            }
        });
    }
}
