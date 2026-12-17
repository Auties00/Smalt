package com.github.auties00.smalt.property;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Channel8Picture;
import com.github.auties00.smalt.image.PixelLayout;
import com.github.auties00.smalt.testkit.io.InterruptedVideoEncoder;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.video.VideoEncoder;
import com.github.auties00.smalt.video.VideoEncoderOptions;
import com.github.auties00.smalt.video.VideoEncoders;
import com.github.auties00.smalt.video.VideoFrame;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Every registered video encoder reports a picture it cannot convert as {@link MediaException.Unsupported} and goes on
 * as if the call had not been made: the caller may convert the picture or leave it out.
 */
@DisplayName("a picture no video encoder can code")
class EncoderFailureContractTest {
    private static final int WIDTH = 96;

    private static final int HEIGHT = 80;

    static Stream<Arguments> encoders() {
        return Arrays.stream(Codec.values()).filter(VideoEncoders::isSupported)
                .flatMap(codec -> Stream.of(Arguments.of(codec, true), Arguments.of(codec, false)));
    }

    private static VideoEncoder create(Codec codec, boolean realtime) throws Exception {
        return VideoEncoders.create(codec, VideoEncoderOptions.builder().size(WIDTH, HEIGHT)
                .frameRate(Streams.FRAME_RATE).keyframeInterval(5).bitrate(200_000).realtime(realtime).threads(1).build());
    }

    private static List<String> encode(Codec codec, boolean realtime, List<VideoFrame> frames, boolean failing)
            throws Exception {
        var inks = Channel8Picture.allocate(WIDTH, HEIGHT, PixelLayout.ofInks(List.of("Orange", "Green", "Violet")));
        var packets = new ArrayList<String>();
        try (var encoder = create(codec, realtime)) {
            for (var index = 0; index < frames.size(); index++) {
                var frame = frames.get(index);
                if (failing && index % 3 != 1) {
                    var uncodable = new VideoFrame(inks, frame.pts(), frame.duration(), false);
                    assertThrows(MediaException.Unsupported.class, () -> encoder.encode(uncodable), codec + " " + index);
                }
                encoder.encode(frame);
                drain(encoder, packets);
            }
            encoder.finish();
            drain(encoder, packets);
        }
        return packets;
    }

    @ParameterizedTest(name = "{0}, real time {1}")
    @MethodSource("encoders")
    @DisplayName("is Unsupported, and the stream goes on without it")
    void unsupported(Codec codec, boolean realtime) throws Exception {
        long duration;
        try (var encoder = create(codec, realtime)) {
            duration = encoder.timeBase().denominator() / (encoder.timeBase().numerator() * 25L);
        }
        var frames = InterruptedVideoEncoder.frames(WIDTH, HEIGHT, 8, 5).stream()
                .map(frame -> new VideoFrame(frame.picture(), frame.pts() * duration, duration, false)).toList();
        assertEquals(encode(codec, realtime, frames, false), encode(codec, realtime, frames, true));
    }

    private static void drain(VideoEncoder encoder, List<String> packets) throws Exception {
        for (var packet = encoder.poll(); packet != null; packet = encoder.poll()) {
            packets.add(describe(packet));
        }
    }

    private static String describe(Packet packet) {
        return packet.pts() + "/" + packet.dts() + " " + packet.flags() + " " + Arrays.hashCode(packet.data());
    }
}
