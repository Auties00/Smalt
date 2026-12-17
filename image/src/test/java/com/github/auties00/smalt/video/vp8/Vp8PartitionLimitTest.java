package com.github.auties00.smalt.video.vp8;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoFrame;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A frame of noise at almost no quantization, whose first token partition exceeds the 16 MiB its size field holds.
 */
@DisplayName("a frame beyond a vp8 partition")
class Vp8PartitionLimitTest {
    private static final int SIZE = 4992;

    private static YuvPicture flat(int luma) {
        var picture = YuvPicture.allocate(SIZE, SIZE, ChromaFormat.YUV420, false, ColorInfo.BT601_LIMITED);
        Arrays.fill(picture.y(), (byte) luma);
        Arrays.fill(picture.u(), (byte) 128);
        Arrays.fill(picture.v(), (byte) 128);
        return picture;
    }

    // noise in the macroblock rows of the first of two token partitions only
    private static YuvPicture noise() {
        var picture = flat(0);
        var random = new SplittableRandom(7);
        for (var row = 0; row < SIZE / 16; row += 2) {
            noise(random, picture.y(), row * 16 * picture.yStride(), 16 * picture.yStride());
            noise(random, picture.u(), row * 8 * picture.uvStride(), 8 * picture.uvStride());
            noise(random, picture.v(), row * 8 * picture.uvStride(), 8 * picture.uvStride());
        }
        return picture;
    }

    private static void noise(SplittableRandom random, byte[] plane, int offset, int length) {
        var bytes = new byte[length];
        random.nextBytes(bytes);
        System.arraycopy(bytes, 0, plane, offset, length);
    }

    private static Vp8EncoderOptions.Builder options(Vp8EncoderUsage usage) {
        var options = usage == Vp8EncoderUsage.REALTIME ? Vp8EncoderOptions.builder()
                : Vp8EncoderOptions.ofBitrate(400_000_000).toBuilder();
        return options.usage(usage).frameRate(new Rational(25, 1)).timeBase(new Rational(1, 25))
                .bitrate(400_000_000).quantizers(0, 0).tokenPartitions(2).threads(4);
    }

    @Test
    @DisplayName("fails its call in real time, which has no effect")
    void realtime() throws Exception {
        assertEquals(realtime(false), realtime(true));
    }

    private static List<String> realtime(boolean failing) throws Exception {
        var packets = new ArrayList<String>();
        try (var encoder = new Vp8Encoder(SIZE, SIZE,
                options(Vp8EncoderUsage.REALTIME).speed(Vp8EncoderSpeed.SPEED_8).build())) {
            for (var pts = 0; pts < 3; pts++) {
                if (failing && pts == 1) {
                    var noise = new VideoFrame(noise(), pts, 1, false);
                    assertThrows(MediaException.CapacityExceeded.class, () -> encoder.encodeFrame(noise));
                }
                var packet = encoder.encodeFrame(new VideoFrame(flat(100 + pts), pts, 1, false)).orElseThrow();
                packets.add(packet.pts() + " " + packet.flags() + " " + Arrays.hashCode(packet.data()));
            }
            packets.add(encoder.stats().toString());
        }
        return packets;
    }

    @Test
    @DisplayName("leaves the lookahead in good quality, and the frames after it continue the stream")
    void goodQuality() throws Exception {
        var options = options(Vp8EncoderUsage.GOOD_QUALITY).speed(Vp8EncoderSpeed.SPEED_4).lookahead(2).build();
        var packets = new ArrayList<Packet>();
        var failures = new ArrayList<Integer>();
        try (var encoder = new Vp8Encoder(SIZE, SIZE, options)) {
            for (var pts = 0; pts < 6; pts++) {
                if (pts == 2) {
                    encoder.requestKeyframe();
                }
                var frame = new VideoFrame(pts == 2 ? noise() : flat(100 + pts), pts, 1, false);
                try {
                    encoder.encode(frame);
                } catch (MediaException.CapacityExceeded exception) {
                    failures.add(pts);
                    encoder.encode(frame);
                }
                drain(encoder, packets);
            }
            encoder.finish();
            drain(encoder, packets);
        }
        assertEquals(List.of(4), failures, "the call that takes the noise out of the lookahead");
        var shown = packets.stream().filter(packet -> !packet.flags().contains(
                com.github.auties00.smalt.track.PacketFlag.DISCARD)).toList();
        assertEquals(List.of(0L, 1L, 3L, 4L, 5L), shown.stream().map(Packet::pts).toList());
        assertTrue(shown.get(2).keyframe(), "the key frame asked for the dropped picture is owed");
        var decoded = new ArrayList<Long>();
        try (var decoder = new Vp8Decoder(VideoTrack.builder().id(0).codec(Codec.VP8)
                .timeBase(new Rational(1, 25)).width(SIZE).height(SIZE).build())) {
            for (var packet : packets) {
                decoder.decode(packet);
                for (var frame = decoder.poll(); frame != null; frame = decoder.poll()) {
                    assertFalse(frame.damaged());
                    decoded.add(frame.pts());
                    var luma = ((YuvPicture) frame.picture()).y()[SIZE / 2] & 0xFF;
                    assertTrue(Math.abs(luma - 100 - frame.pts()) <= 2, frame.pts() + ": " + luma);
                }
            }
        }
        assertEquals(List.of(0L, 1L, 3L, 4L, 5L), decoded);
    }

    private static void drain(Vp8Encoder encoder, List<Packet> packets) throws Exception {
        for (var packet = encoder.poll(); packet != null; packet = encoder.poll()) {
            packets.add(packet);
        }
    }
}
