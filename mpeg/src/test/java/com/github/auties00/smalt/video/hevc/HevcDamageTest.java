package com.github.auties00.smalt.video.hevc;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoder;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoderOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Truncates the slice segment data of one picture of a stream and checks that the decoder returns that picture's
 * frame with {@link VideoFrame#damaged()} set before the poll that reports the failure, and no other frame damaged.
 */
@DisplayName("HEVC decoder damage signaling")
class HevcDamageTest {
    private static final int WIDTH = 176;

    private static final int HEIGHT = 144;

    private static final int FRAMES = 8;

    private static final int CORRUPT = 4;

    private static final Rational FRAME = new Rational(1, 25);

    private record Decoded(boolean damaged) {
    }

    @ParameterizedTest(name = "{0} threads")
    @ValueSource(ints = {1, 4})
    @DisplayName("marks the frame of a picture whose slice data is corrupt as damaged")
    void corruptSlice(int threads) throws Exception {
        var packets = new ArrayList<Packet>();
        byte[] config;
        var options = HevcEncoderOptions.builder().frameRate(new Rational(25, 1)).timeBase(FRAME).build();
        try (var encoder = new HevcEncoder(WIDTH, HEIGHT, options)) {
            for (var i = 0; i < FRAMES; i++) {
                Codecs.encode(encoder, new VideoFrame(picture(i), i, 1, false), packets::add);
            }
            Codecs.finish(encoder, packets::add);
            config = encoder.codecConfig().orElseThrow();
        }
        var track = VideoTrack.builder().id(1).codec(Codec.HEVC).timeBase(FRAME).width(WIDTH).height(HEIGHT)
                .codecConfig(config).build();
        var decoderOptions = HevcDecoderOptions.builder().threads(threads).build();
        var clean = new ArrayList<Decoded>();
        var cleanFailures = decode(track, decoderOptions, packets, clean);
        assertEquals(0, cleanFailures, "failures of the clean stream");
        assertEquals(FRAMES, clean.size());
        assertTrue(clean.stream().noneMatch(Decoded::damaged), "a frame of the clean stream is damaged");

        var corrupt = new ArrayList<>(packets);
        corrupt.set(CORRUPT, truncateLastSlice(packets.get(CORRUPT)));
        var decoded = new ArrayList<Decoded>();
        var failures = decode(track, decoderOptions, corrupt, decoded);
        assertTrue(failures > 0, "the corrupt slice raised no failure");
        assertEquals(FRAMES, decoded.size(), "the corrupt picture's frame is not returned");
        // only the picture whose decoding failed is marked, not the pictures that predict from it
        assertEquals(1, decoded.stream().filter(Decoded::damaged).count(), "damaged frames");
    }

    /**
     * Decodes a stream, polling after each packet, and returns the number of polls that threw
     * {@link MediaException.Malformed}.
     */
    private static int decode(VideoTrack track, HevcDecoderOptions options, List<Packet> packets, List<Decoded> output)
            throws Exception {
        var failures = 0;
        try (var decoder = new HevcDecoder(track, options)) {
            for (var packet : packets) {
                decoder.decode(packet);
                failures += drain(decoder, output);
            }
            decoder.finish();
            failures += drain(decoder, output);
        }
        return failures;
    }

    private static int drain(HevcDecoder decoder, List<Decoded> output) throws MediaException, InterruptedException {
        while (true) {
            VideoFrame frame;
            try {
                frame = decoder.poll();
            } catch (MediaException.Malformed expected) {
                return 1;
            }
            if (frame == null) {
                return 0;
            }
            output.add(new Decoded(frame.damaged()));
        }
    }

    /**
     * Returns a packet of 4-byte length-prefixed NAL units whose last slice segment keeps only the first third of its
     * bytes, enough for its header but not for its data.
     */
    private static Packet truncateLastSlice(Packet packet) {
        var data = packet.data();
        var units = new ArrayList<byte[]>();
        for (var position = 0; position < data.length; ) {
            var length = (data[position] & 0xFF) << 24 | (data[position + 1] & 0xFF) << 16
                    | (data[position + 2] & 0xFF) << 8 | data[position + 3] & 0xFF;
            units.add(Arrays.copyOfRange(data, position + 4, position + 4 + length));
            position += 4 + length;
        }
        var last = -1;
        for (var i = 0; i < units.size(); i++) {
            if (((units.get(i)[0] >> 1) & 0x3F) < 32) {
                last = i;
            }
        }
        assertTrue(last >= 0, "no slice segment in the packet");
        var slice = units.get(last);
        units.set(last, Arrays.copyOf(slice, Math.max(8, slice.length / 3)));
        var out = new ByteArrayOutputStream();
        for (var unit : units) {
            out.write(unit.length >>> 24);
            out.write(unit.length >>> 16);
            out.write(unit.length >>> 8);
            out.write(unit.length);
            out.writeBytes(unit);
        }
        return packet.withData(out.toByteArray());
    }

    private static YuvPicture picture(int index) {
        var picture = YuvPicture.allocate(WIDTH, HEIGHT, ChromaFormat.YUV420, false, ColorInfo.BT601_LIMITED);
        for (var y = 0; y < HEIGHT; y++) {
            for (var x = 0; x < WIDTH; x++) {
                picture.y()[y * picture.yStride() + x] = (byte) ((x * 3 + y * 2 + index * 5) ^ (x * y >> 4));
            }
        }
        for (var y = 0; y < HEIGHT / 2; y++) {
            for (var x = 0; x < WIDTH / 2; x++) {
                picture.u()[y * picture.uvStride() + x] = (byte) (128 + x - index);
                picture.v()[y * picture.uvStride() + x] = (byte) (128 - y + index);
            }
        }
        return picture;
    }
}
