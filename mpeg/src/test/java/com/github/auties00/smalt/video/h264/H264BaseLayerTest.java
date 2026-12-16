package com.github.auties00.smalt.video.h264;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.h264.encoder.H264Encoder;
import com.github.auties00.smalt.video.h264.encoder.H264EncoderOptions;
import com.github.auties00.smalt.video.h264.encoder.H264PacketFormat;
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
 * Checks that the NAL units of the layers and views above the base layer or base view of scalable, multiview and
 * 3D-AVC streams (prefix NAL units, subset sequence parameter sets, depth parameter sets and coded slice
 * extensions, ITU-T H.264 7.4.1) are skipped, so that such a stream decodes to its base layer or base view: a stream
 * with those units inserted before every slice decodes to the frames of the stream without them, frame for frame.
 */
@DisplayName("H.264 base layer and base view of layered streams")
class H264BaseLayerTest {
    private static final Rational FRAME = new Rational(1, 25);

    private static final int WIDTH = 96;

    private static final int HEIGHT = 64;

    /**
     * The NAL units inserted before every slice: a prefix NAL unit with an MVC header extension, a subset sequence
     * parameter set, a depth parameter set, a coded slice extension of a scalable layer and of a non-base view, and a
     * coded slice extension of a 3D-AVC depth view; their payloads hold no start code.
     */
    private static final byte[][] EXTENSIONS = {
            unit(0x6E, 0x40, 0x04, 0x07), unit(0x6F, 0x76, 0x00, 0x28), unit(0x70, 0x5A, 0x3C),
            unit(0x74, 0x80, 0x10, 0x07), unit(0x74, 0x40, 0x04, 0x47), unit(0x75, 0x80, 0x45)
    };

    private static byte[] unit(int... header) {
        var unit = new byte[header.length + 24];
        for (var i = 0; i < header.length; i++) {
            unit[i] = (byte) header[i];
        }
        for (var i = header.length; i < unit.length; i++) {
            unit[i] = (byte) (0x5A + i * 7);
        }
        return unit;
    }

    @ParameterizedTest(name = "{0} threads")
    @ValueSource(ints = {1, 4})
    @DisplayName("decodes the base layer of a stream carrying the NAL units of other layers and views")
    void skipsExtensions(int threads) throws Exception {
        var packets = encode();
        var plain = decode(packets, threads);
        var layered = new ArrayList<Packet>();
        for (var packet : packets) {
            var out = new ByteArrayOutputStream();
            for (var nal : H264TestStreams.nalUnits(packet.data())) {
                var type = nal[0] & 0x1F;
                if (type == 1 || type == 5) {
                    for (var extension : EXTENSIONS) {
                        out.writeBytes(new byte[]{0, 0, 0, 1});
                        out.writeBytes(extension);
                    }
                }
                out.writeBytes(new byte[]{0, 0, 0, 1});
                out.writeBytes(nal);
            }
            layered.add(new Packet(1, out.toByteArray(), packet.pts(), packet.dts(), packet.duration(),
                    packet.keyframe()));
        }
        assertTrue(plain.size() >= 12, "frames");
        assertEquals(plain, decode(layered, threads));
    }

    private static List<Packet> encode() throws Exception {
        var packets = new ArrayList<Packet>();
        var options = H264EncoderOptions.builder().frameRate(new Rational(25, 1)).timeBase(FRAME)
                .packetFormat(H264PacketFormat.ANNEX_B).temporalLayers(2).build();
        try (var encoder = new H264Encoder(WIDTH, HEIGHT, options)) {
            for (var i = 0; i < 12; i++) {
                Codecs.encode(encoder, new VideoFrame(picture(i), i, 1, false), packets::add);
            }
            Codecs.finish(encoder, packets::add);
        }
        return packets;
    }

    private static List<String> decode(List<Packet> packets, int threads) throws Exception {
        var track = VideoTrack.builder().id(1).codec(Codec.H264).timeBase(FRAME).width(WIDTH).height(HEIGHT).build();
        var frames = new ArrayList<String>();
        try (var decoder = new H264Decoder(track, H264DecoderOptions.builder().threads(threads).build())) {
            Throwing.Consumer<VideoFrame> sink = frame -> frames.add(frame.pts() + " " + frame.sideData().layer().isPresent() + " "
                    + Arrays.hashCode(H264TestStreams.serialize((YuvPicture) frame.picture())));
            for (var packet : packets) {
                Codecs.decode(decoder, packet, sink);
            }
            Codecs.finish(decoder, sink);
        }
        return frames;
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
