package com.github.auties00.smalt.video.av1;

import com.github.auties00.smalt.image.Chromaticity;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ContentLightLevel;
import com.github.auties00.smalt.image.MasteringDisplay;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.subtitle.ClosedCaptions;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.FrameSideData;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.av1.internal.Obu;
import com.github.auties00.smalt.video.av1.internal.encoder.Av1EncTesting;
import com.github.auties00.smalt.video.vp9.internal.Vp9TestVideo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the metadata OBUs of the AV1 encoder (AV1 specification 5.8): the high-dynamic-range static
 * metadata of the options' color on key frames ({@code METADATA_TYPE_HDR_CLL},
 * {@code METADATA_TYPE_HDR_MDCV}) and the closed captions of the frames' side data as ITU-T T.35
 * metadata. The OBUs must sit between the sequence header and the first frame, decode with the
 * module's decoder and caption reader to the values given, and be reported by ffprobe through dav1d
 * with the same values.
 */
class Av1EncoderMetadataTest {
    private static final Rational TIME_BASE = new Rational(1, 90_000);

    private static final int WIDTH = 128;

    private static final int HEIGHT = 96;

    /** BT.2020 primaries, a D65 white point and a 1000 / 0.005 cd/m2 mastering display. */
    private static final MasteringDisplay DISPLAY = new MasteringDisplay(new Chromaticity(0.708, 0.292),
            new Chromaticity(0.170, 0.797), new Chromaticity(0.131, 0.046), new Chromaticity(0.3127, 0.3290),
            1000, 0.005);

    private static final ContentLightLevel LEVEL = new ContentLightLevel(1000, 400);

    private static final ColorInfo COLOR = ColorInfo.BT601_LIMITED.withMasteringDisplay(DISPLAY)
            .withContentLightLevel(LEVEL);

    @ParameterizedTest(name = "{0}")
    @EnumSource(Av1EncoderUsage.class)
    @DisplayName("key packets carry the HDR metadata and packets the captions of their frame, as ffprobe reads them")
    void metadata(Av1EncoderUsage usage) throws IOException {
        var frames = 6;
        var pictures = Vp9TestVideo.synthesize(WIDTH, HEIGHT, frames);
        var captions = Map.of(1, constructs(2, 0), 2, constructs(40, 7), 4, constructs(1, 90));
        var base = switch (usage) {
            case REALTIME -> Av1EncoderOptions.forRealtime().toBuilder().dropFrames(false).bitrate(400_000);
            case GOOD_QUALITY -> Av1EncoderOptions.ofQuality(60).toBuilder().lookahead(4);
            case ALL_INTRA -> Av1EncoderOptions.forIntraOnly(70).toBuilder();
        };
        var options = base.color(COLOR).keyframeInterval(3).timeBase(TIME_BASE).build();
        var packets = new ArrayList<Packet>();
        byte[] config;
        try (var encoder = new Av1Encoder(WIDTH, HEIGHT, options)) {
            for (var i = 0; i < frames; i++) {
                var side = captions.containsKey(i)
                        ? FrameSideData.builder().closedCaptions(captions.get(i)).build() : FrameSideData.NONE;
                Codecs.encode(encoder, new VideoFrame(pictures.get(i), i * 3000L, 3000, false, side), packets::add);
            }
            Codecs.finish(encoder, packets::add);
            config = encoder.codecConfig().orElseThrow();
        }
        assertEquals(frames, packets.size());
        var track = VideoTrack.builder().id(1).codec(Codec.AV1).timeBase(TIME_BASE).width(WIDTH).height(HEIGHT)
                .codecConfig(config).build();
        var headers = new Av1StreamHeaders();
        for (var i = 0; i < frames; i++) {
            var packet = packets.get(i);
            var units = headers.parse(packet.data());
            var metadataTypes = new ArrayList<Integer>();
            var sawFrame = false;
            for (var unit : units) {
                if (unit.type() == Obu.OBU_METADATA) {
                    assertTrue(!sawFrame, "metadata before the frames of packet " + i);
                    assertTrue(!unit.extension(), "metadata applies to every layer");
                    metadataTypes.add((int) unit.payload()[0]);
                } else if (unit.frame() != null) {
                    sawFrame = true;
                }
            }
            var key = packet.keyframe();
            assertEquals(usage == Av1EncoderUsage.ALL_INTRA || i % 3 == 0, key, "key packet " + i);
            var expected = new ArrayList<Integer>();
            if (key) {
                expected.add(1);
                expected.add(2);
            }
            var cc = captions.get(i);
            for (var k = 0; cc != null && k < (cc.length / 3 + 30) / 31; k++) {
                expected.add(4);
            }
            assertEquals(expected, metadataTypes, "metadata types of packet " + i);
            assertArrayEquals(cc != null ? cc : new byte[0], ClosedCaptions.ccData(track, packet),
                    "captions of packet " + i);
        }
        var decoded = new ArrayList<ColorInfo>();
        try (var decoder = new Av1Decoder(track)) {
            for (var p : packets) {
                Codecs.decode(decoder, p, frame -> decoded.add(((YuvPicture) frame.picture()).color()));
            }
        }
        assertEquals(frames, decoded.size());
        for (var color : decoded) {
            assertEquals(LEVEL, color.contentLightLevel().orElseThrow());
            var display = color.masteringDisplay().orElseThrow();
            assertEquals(DISPLAY.red().x(), display.red().x(), 1.0 / 65536);
            assertEquals(DISPLAY.green().y(), display.green().y(), 1.0 / 65536);
            assertEquals(DISPLAY.blue().x(), display.blue().x(), 1.0 / 65536);
            assertEquals(DISPLAY.whitePoint().y(), display.whitePoint().y(), 1.0 / 65536);
            assertEquals(DISPLAY.maxLuminance(), display.maxLuminance(), 1.0 / 256);
            assertEquals(DISPLAY.minLuminance(), display.minLuminance(), 1.0 / 16384);
        }
        if (Oracle.find(Oracle.Tool.FFPROBE).isEmpty()) {
            return;
        }
        var file = Scratch.directory("av1-metadata").resolve(usage + ".ivf");
        Files.write(file, Av1EncTesting.ivf(WIDTH, HEIGHT, packets.stream().map(Packet::data).toList()));
        // ffprobe decodes with dav1d, which keeps the last metadata of each type for the later frames
        var probe = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-show_frames", "-show_entries", "frame=side_data_list", "-of", "flat", file.toString())),
                StandardCharsets.UTF_8);
        // the fixed-point fields: 0.16 primaries, 24.8 largest and 18.14 smallest luminance
        for (var field : List.of("max_content=1000", "max_average=400", "red_x=\"46399/65536\"",
                "red_y=\"19137/65536\"", "green_x=\"11141/65536\"", "green_y=\"52232/65536\"",
                "blue_x=\"8585/65536\"", "blue_y=\"3015/65536\"", "white_point_x=\"20493/65536\"",
                "white_point_y=\"21561/65536\"", "min_luminance=\"82/16384\"", "max_luminance=\"256000/256\"")) {
            assertTrue(probe.contains("frames.frame.0.side_data_list.side_data.0." + field)
                    || probe.contains("frames.frame.0.side_data_list.side_data.1." + field), field + " in " + probe);
        }
        var captionFrames = probe.lines().filter(line -> line.contains("side_data_type=\"ATSC A53 Part 4 Closed "
                + "Captions\"")).count();
        assertEquals(captions.size(), captionFrames, probe);
    }

    /**
     * Returns caption {@code cc_data} constructs: valid CEA-608 field 1 byte pairs.
     *
     * @param count the number of constructs
     * @param seed the first byte value
     * @return the constructs
     */
    private static byte[] constructs(int count, int seed) {
        var out = new byte[count * 3];
        for (var i = 0; i < count; i++) {
            out[3 * i] = (byte) 0xFC;
            out[3 * i + 1] = (byte) (0x20 + (seed + i) % 0x5F);
            out[3 * i + 2] = (byte) (0x20 + (seed + 2 * i) % 0x5F);
        }
        return out;
    }
}
