package com.github.auties00.smalt.video.h264;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.internal.sei.MetadataSeiCases;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.BarData;
import com.github.auties00.smalt.video.FieldOrder;
import com.github.auties00.smalt.video.FrameSideData;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.h264.encoder.H264Encoder;
import com.github.auties00.smalt.video.h264.encoder.H264EncoderOptions;
import com.github.auties00.smalt.video.h264.encoder.H264FieldCoding;
import com.github.auties00.smalt.video.h264.encoder.H264PacketFormat;
import com.github.auties00.smalt.video.h264.encoder.H264Profile;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks the distribution metadata the H.264 decoder reports as frame side data (HDR10+, active format, bar data,
 * pan-scan rectangles and the time codes of picture timing messages) on x264 streams with the messages inserted (see
 * {@link MetadataSeiCases}), and that the H.264 encoder writes the HDR10+, active format and bar data of its frames
 * back as messages Smalt's decoder and ffprobe read.
 */
@DisplayName("H.264 distribution metadata")
class H264MetadataSeiTest {
    private static List<VideoFrame> decode(byte[] stream) throws Exception {
        return H264SeiTest.decode(stream, H264DecoderOptions.defaults(), new ArrayList<>());
    }

    private static byte[] stream(int frames, String parameters) throws IOException {
        return Fixtures.read(H264SeiTest.x264("64x64", frames, List.of("-x264-params", parameters)));
    }

    @Test
    @DisplayName("HDR10+, active format and bar data apply to their picture, pan-scan follows its persistence")
    void perPicture() throws Exception {
        MetadataSeiCases.perPicture(false, stream(6, "bframes=0:keyint=6:min-keyint=6:scenecut=0"),
                H264MetadataSeiTest::decode);
    }

    @Test
    @DisplayName("the active format and HDR10+ of each picture follow it into output order as ffprobe reports them")
    void outputOrder() throws Exception {
        MetadataSeiCases.outputOrderMatchesFfprobe(false, stream(12, "bframes=3:b-adapt=0:keyint=12:scenecut=0"),
                bytes -> H264SeiTest.write("metadata-order.h264", bytes), H264MetadataSeiTest::decode);
    }

    @Test
    @DisplayName("the clock timestamps of picture timing messages match ffprobe and the specification")
    void timecodes() throws Exception {
        // pic_struct_present_flag set, no HRD parameters: time_offset_length is 24
        var clean = Fixtures.read(Fixtures.ffmpeg("h264", List.of("-f", "lavfi", "-i",
                "testsrc2=size=64x64:rate=30000/1001"), List.of("-frames:v", "6", "-c:v", "libx264", "-x264-params",
                "bframes=0:pic-struct=1", "-f", "h264")));
        MetadataSeiCases.timecodesMatchFfprobe(false, clean, bytes -> H264SeiTest.write("metadata-time.h264", bytes),
                H264MetadataSeiTest::decode);
    }

    @Test
    @DisplayName("random payloads never break decoding")
    void randomPayloads() throws Exception {
        MetadataSeiCases.randomPayloads(false, stream(4, "bframes=1"), H264MetadataSeiTest::decode);
    }

    /** The side data of the frames the encoder tests code. */
    private static List<FrameSideData> sides() {
        return List.of(
                FrameSideData.builder().hdr10Plus(MetadataSeiCases.hdr10Plus(400, 1, false)).activeFormat(9)
                        .barData(BarData.letterbox(59, 420)).build(),
                FrameSideData.NONE,
                FrameSideData.builder().hdr10Plus(MetadataSeiCases.hdr10Plus(1000, 3, true)).activeFormat(10)
                        .barData(BarData.pillarbox(100, 540)).closedCaptions(new byte[]{(byte) 0xFC, 0x14, 0x20})
                        .build(),
                FrameSideData.builder().activeFormat(8).build(),
                FrameSideData.builder().barData(new BarData(OptionalInt.of(16383), OptionalInt.empty(),
                        OptionalInt.empty(), OptionalInt.empty())).build(),
                FrameSideData.builder().hdr10Plus(MetadataSeiCases.hdr10Plus(123, 1, true)).activeFormat(15).build());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"8-bit", "10-bit", "field pictures"})
    @DisplayName("the encoder writes HDR10+, active format and bar data back for Smalt's decoder and ffprobe")
    void encoder(String format) throws Exception {
        var sides = sides();
        var builder = H264EncoderOptions.builder().packetFormat(H264PacketFormat.ANNEX_B)
                .frameRate(new Rational(25, 1)).bFrames(2);
        var options = switch (format) {
            case "8-bit" -> builder;
            case "10-bit" -> builder.profile(H264Profile.HIGH_10).bitDepth(10);
            default -> builder.profile(H264Profile.HIGH).fieldOrder(FieldOrder.TOP_FIRST)
                    .fieldCoding(H264FieldCoding.FIELD_PICTURES);
        };
        var stream = new ByteArrayOutputStream();
        try (var encoder = new H264Encoder(64, 48, options.build())) {
            var packets = new ArrayList<Packet>();
            for (var index = 0; index < sides.size(); index++) {
                var picture = YuvPicture.allocate(64, 48, ChromaFormat.YUV420, false, ColorInfo.BT601_LIMITED);
                Codecs.encode(encoder, new VideoFrame(picture, index, 1, false, sides.get(index)), packets::add);
            }
            Codecs.finish(encoder, packets::add);
            packets.forEach(packet -> stream.writeBytes(packet.data()));
        }
        var bytes = stream.toByteArray();
        var frames = decode(bytes);
        assertEquals(sides.size(), frames.size());
        var probed = MetadataSeiCases.probe(H264SeiTest.write("metadata-encoder-" + format.replace(' ', '-')
                + ".h264", bytes));
        assertEquals(sides.size(), probed.size());
        for (var i = 0; i < sides.size(); i++) {
            var expected = sides.get(i);
            var actual = frames.get(i).sideData();
            assertArrayEquals(expected.hdr10Plus().orElse(null), actual.hdr10Plus().orElse(null), "HDR10+ of " + i);
            assertEquals(expected.activeFormat(), actual.activeFormat(), "active format of " + i);
            assertEquals(expected.barData(), actual.barData(), "bar data of " + i);
            assertArrayEquals(expected.closedCaptions().orElse(null), actual.closedCaptions().orElse(null),
                    "captions of " + i);
            var reported = probed.get(i).get("Active format description.active_format");
            assertEquals(expected.activeFormat().isPresent() ? Integer.toString(expected.activeFormat().getAsInt())
                    : null, reported, "ffprobe active format of " + i);
        }
    }
}
