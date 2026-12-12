package com.github.auties00.smalt.video.av1;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.av1.internal.Obu;
import com.github.auties00.smalt.video.vp9.internal.Vp9TestVideo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the Annex B packet format of the encoder ({@link Av1EncoderOptions#annexB()}): in every usage the
 * packets hold the same OBUs as the low-overhead packets, without size fields, grouped into one frame unit per
 * frame (the hidden frames of the good-quality usage in their own units), and decode with the module's Annex B
 * decoding and with ffmpeg's Annex B demuxer and dav1d to the low-overhead stream's pictures.
 */
class Av1EncoderAnnexBTest {
    private static final int WIDTH = 96;

    private static final int HEIGHT = 64;

    private static final int FRAMES = 12;

    private static Av1EncoderOptions options(Av1EncoderUsage usage, boolean annexB) {
        var base = switch (usage) {
            case REALTIME -> Av1EncoderOptions.forRealtime().toBuilder().bitrate(200_000).dropFrames(false)
                    .temporalLayers(2);
            case GOOD_QUALITY -> Av1EncoderOptions.ofQuality(60).toBuilder().speed(Av1EncoderSpeed.FAST).lookahead(8);
            case ALL_INTRA -> Av1EncoderOptions.forIntraOnly(60).toBuilder();
        };
        return base.timeBase(new Rational(1, 90_000)).annexB(annexB).build();
    }

    private static List<Packet> encode(Av1EncoderUsage usage, boolean annexB) throws Exception {
        var sources = new ArrayList<Picture>(Vp9TestVideo.synthesize(WIDTH, HEIGHT, FRAMES));
        try (var encoder = new Av1Encoder(WIDTH, HEIGHT, options(usage, annexB))) {
            return Av1EncoderPictureFormatTest.encode(encoder, sources);
        }
    }

    private static List<Picture> decode(List<Packet> packets, boolean annexB) throws Exception {
        var track = VideoTrack.builder().id(0).codec(Codec.AV1).timeBase(new Rational(1, 90_000)).width(WIDTH)
                .height(HEIGHT).build();
        var out = new ArrayList<Picture>();
        try (var decoder = new Av1Decoder(track, Av1DecoderOptions.builder().annexB(annexB).threads(1).build())) {
            for (var packet : packets) {
                Codecs.decode(decoder, packet, frame -> out.add(Av1EncoderPictureFormatTest.copy(frame.picture())));
            }
            Codecs.finish(decoder, frame -> out.add(Av1EncoderPictureFormatTest.copy(frame.picture())));
        }
        return out;
    }

    /** One OBU of a temporal unit: its header byte, extension byte or -1, and payload. */
    private record Unit(int header, int extension, byte[] payload) {
        int type() {
            return (header >> 3) & 15;
        }
    }

    private static long[] leb128(byte[] data, int pos) {
        long value = 0;
        var n = 0;
        while (true) {
            var b = data[pos + n] & 0xFF;
            value |= (long) (b & 0x7F) << (7 * n);
            n++;
            if ((b & 0x80) == 0) {
                return new long[]{value, n};
            }
        }
    }

    /** Parses low-overhead OBUs with size fields. */
    private static List<Unit> lowOverhead(byte[] data) {
        var out = new ArrayList<Unit>();
        var pos = 0;
        while (pos < data.length) {
            var header = data[pos++] & 0xFF;
            assertTrue((header & 2) != 0, "size field");
            var extension = (header & 4) != 0 ? data[pos++] & 0xFF : -1;
            var size = leb128(data, pos);
            pos += (int) size[1];
            out.add(new Unit(header & ~2, extension, java.util.Arrays.copyOfRange(data, pos, pos + (int) size[0])));
            pos += (int) size[0];
        }
        return out;
    }

    /** Parses an Annex B temporal unit into its frame units, checking every length. */
    private static List<List<Unit>> annexB(byte[] data) {
        var total = leb128(data, 0);
        assertEquals(data.length - total[1], total[0], "temporal_unit_size");
        var frames = new ArrayList<List<Unit>>();
        var pos = (int) total[1];
        while (pos < data.length) {
            var frameSize = leb128(data, pos);
            pos += (int) frameSize[1];
            var end = pos + (int) frameSize[0];
            var units = new ArrayList<Unit>();
            while (pos < end) {
                var obuLength = leb128(data, pos);
                pos += (int) obuLength[1];
                var obuEnd = pos + (int) obuLength[0];
                var header = data[pos++] & 0xFF;
                assertEquals(0, header & 2, "Annex B OBUs carry no size field");
                var extension = (header & 4) != 0 ? data[pos++] & 0xFF : -1;
                units.add(new Unit(header, extension, java.util.Arrays.copyOfRange(data, pos, obuEnd)));
                pos = obuEnd;
            }
            assertEquals(end, pos, "frame_unit_size");
            frames.add(units);
        }
        return frames;
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Av1EncoderUsage.class)
    @DisplayName("Annex B packets hold the low-overhead OBUs in one frame unit per frame and decode the same")
    void packets(Av1EncoderUsage usage) throws Exception {
        var plain = encode(usage, false);
        var delimited = encode(usage, true);
        assertEquals(plain.size(), delimited.size(), "packets");
        var frameUnits = 0;
        for (var i = 0; i < plain.size(); i++) {
            var expected = lowOverhead(plain.get(i).data());
            var frames = annexB(delimited.get(i).data());
            var flattened = new ArrayList<Unit>();
            for (var frame : frames) {
                var frameObus = 0;
                for (var unit : frame) {
                    if (unit.type() == Obu.OBU_FRAME || unit.type() == Obu.OBU_FRAME_HDR) {
                        frameObus++;
                    }
                }
                assertEquals(1, frameObus, "each frame unit holds one frame");
                flattened.addAll(frame);
            }
            frameUnits += frames.size();
            assertEquals(Obu.OBU_TD, frames.getFirst().getFirst().type(), "the first frame unit starts with the "
                    + "temporal delimiter");
            assertEquals(expected.size(), flattened.size(), "packet " + i + " OBUs");
            for (var k = 0; k < expected.size(); k++) {
                assertEquals(expected.get(k).header(), flattened.get(k).header(), "packet " + i + " OBU " + k);
                assertEquals(expected.get(k).extension(), flattened.get(k).extension(), "packet " + i + " OBU " + k);
                assertArrayEquals(expected.get(k).payload(), flattened.get(k).payload(), "packet " + i + " OBU " + k);
            }
            assertEquals(plain.get(i).pts(), delimited.get(i).pts());
            assertEquals(plain.get(i).keyframe(), delimited.get(i).keyframe());
        }
        if (usage == Av1EncoderUsage.GOOD_QUALITY) {
            assertTrue(frameUnits > plain.size(), "hidden frames have their own frame units");
        }
        var reference = decode(plain, false);
        var decoded = decode(delimited, true);
        assertEquals(FRAMES, decoded.size());
        for (var i = 0; i < FRAMES; i++) {
            assertArrayEquals(Av1EncoderPictureFormatTest.raw(reference.get(i)),
                    Av1EncoderPictureFormatTest.raw(decoded.get(i)), "frame " + i);
        }
        Skip.unless(Oracle.find(Oracle.Tool.FFMPEG).isPresent(), "oracle:ffmpeg", "ffmpeg not available");
        var stream = new ByteArrayOutputStream();
        for (var packet : delimited) {
            stream.writeBytes(packet.data());
        }
        var file = Scratch.directory("av1-annexb-encoder").resolve(usage + ".obu");
        Files.write(file, stream.toByteArray());
        var ours = new ByteArrayOutputStream();
        for (var picture : decoded) {
            ours.writeBytes(Av1EncoderPictureFormatTest.raw(picture));
        }
        var oracle = Oracle.decodeVideo(file, List.of("-f", "av1", "-c:v", "libdav1d"),
                Av1EncoderPictureFormatTest.pixelFormat(ChromaFormat.YUV420, 8), 0);
        assertArrayEquals(oracle, ours.toByteArray(), "ffmpeg's Annex B demuxer and dav1d");
    }

    @Test
    @DisplayName("the configuration record stays low-overhead and a running encoder keeps the packet format")
    void configuration() throws MediaException.LimitExceeded {
        try (var plain = new Av1Encoder(WIDTH, HEIGHT, options(Av1EncoderUsage.REALTIME, false));
             var delimited = new Av1Encoder(WIDTH, HEIGHT, options(Av1EncoderUsage.REALTIME, true))) {
            assertArrayEquals(plain.codecConfig().orElseThrow(),
                    delimited.codecConfig().orElseThrow());
            var options = options(Av1EncoderUsage.REALTIME, true);
            assertThrows(IllegalArgumentException.class,
                    () -> delimited.reconfigure(options.toBuilder().annexB(false).build()));
        }
        assertEquals(false, Av1EncoderOptions.defaults().annexB());
        assertNotEquals(options(Av1EncoderUsage.REALTIME, true), options(Av1EncoderUsage.REALTIME, false));
        assertTrue(options(Av1EncoderUsage.REALTIME, true).toString().contains("annexB=true"));
        assertTrue(options(Av1EncoderUsage.REALTIME, true).toBuilder().build().annexB());
    }
}
