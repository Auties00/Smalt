package com.github.auties00.smalt.video.hevc.encoder;

import com.github.auties00.smalt.container.Timecode;
import com.github.auties00.smalt.internal.nal.DolbyVisionRpu;
import com.github.auties00.smalt.internal.sei.MetadataSeiCases;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.DolbyVisionRpus;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.BarData;
import com.github.auties00.smalt.video.FieldOrder;
import com.github.auties00.smalt.video.FrameSideData;
import com.github.auties00.smalt.video.VideoFrame;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks that the HEVC encoder writes the distribution metadata of its frames (HDR10+, active format, bar data, time
 * codes and the Dolby Vision reference processing unit) so that Smalt's decoder, ffprobe and HM's TAppDecoder read
 * it back, with B pictures reordering the frames.
 */
@DisplayName("HEVC encoder distribution metadata")
class HevcEncoderMetadataTest {
    /** One frame period at 30000/1001 frames per second in the 90 kHz time base. */
    private static final long FRAME = 3003;

    private static final Rational RATE = new Rational(30_000, 1001);

    private static byte[] rpu(int frame) {
        return DolbyVisionRpus.of(DolbyVisionRpus.Kind.PROFILE_8).frame(frame).rpu();
    }

    /** The side data of the frames, among them a drop-frame time code at the first frame number of a minute. */
    private static List<FrameSideData> sides() {
        return List.of(
                FrameSideData.builder().hdr10Plus(MetadataSeiCases.hdr10Plus(400, 1, false)).activeFormat(9)
                        .barData(BarData.letterbox(59, 420)).timecodes(List.of(new Timecode(1, 0, 0, 0, 30, false)))
                        .dolbyVisionRpu(rpu(0)).build(),
                FrameSideData.builder().dolbyVisionRpu(rpu(1)).build(),
                FrameSideData.builder().hdr10Plus(MetadataSeiCases.hdr10Plus(1000, 3, true)).activeFormat(10)
                        .barData(BarData.pillarbox(100, 540)).timecodes(List.of(new Timecode(1, 0, 0, 2, 30, false),
                                new Timecode(1, 0, 0, 3, 30, false))).dolbyVisionRpu(rpu(2)).build(),
                FrameSideData.builder().activeFormat(8).timecodes(List.of(new Timecode(0, 1, 0, 2, 30, true)))
                        .dolbyVisionRpu(rpu(3)).build(),
                FrameSideData.builder().barData(new BarData(OptionalInt.of(16383), OptionalInt.empty(),
                        OptionalInt.empty(), OptionalInt.empty())).timecodes(List.of(new Timecode(0, 1, 5, 3, 30, true)))
                        .build(),
                FrameSideData.builder().hdr10Plus(MetadataSeiCases.hdr10Plus(123, 1, true)).activeFormat(15)
                        .dolbyVisionRpu(rpu(5)).build());
    }

    private static HevcEncoderHarness.Encoded encode(HevcEncoderOptions options, List<FrameSideData> sides)
            throws Exception {
        var pictures = HevcEncoderHarness.sequence(48, 32, sides.size(), 11);
        var packets = new ArrayList<Packet>();
        try (var encoder = new HevcEncoder(48, 32, options)) {
            for (var i = 0; i < sides.size(); i++) {
                Codecs.encode(encoder, new VideoFrame(pictures.get(i), i * FRAME, FRAME, false, sides.get(i)),
                        packets::add);
            }
            Codecs.finish(encoder, packets::add);
            return new HevcEncoderHarness.Encoded(packets, encoder.codecConfig().orElse(null), options);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(HevcPacketFormat.class)
    @DisplayName("every entry comes back from Smalt's decoder and those ffprobe reads from ffprobe")
    void roundTrip(HevcPacketFormat format) throws Exception {
        var sides = sides();
        var options = HevcEncoderOptions.builder().packetFormat(format).frameRate(RATE).bFrames(2)
                .pictureHash(HevcPictureHash.MD5).build();
        var encoded = encode(options, sides);
        var decoded = HevcEncoderHarness.decode(encoded);
        assertEquals(sides.size(), decoded.size());
        for (var i = 0; i < sides.size(); i++) {
            var expected = sides.get(i);
            var actual = decoded.get(i).sideData();
            assertArrayEquals(expected.hdr10Plus().orElse(null), actual.hdr10Plus().orElse(null), "HDR10+ of " + i);
            assertArrayEquals(expected.dolbyVisionRpu().orElse(null), actual.dolbyVisionRpu().orElse(null),
                    "RPU of " + i);
            assertEquals(expected.activeFormat(), actual.activeFormat(), "active format of " + i);
            assertEquals(expected.barData(), actual.barData(), "bar data of " + i);
            assertEquals(expected.timecodes(), actual.timecodes(), "time codes of " + i);
        }
        var file = HevcEncoderHarness.write("metadata-" + format + ".hevc", encoded.annexB());
        var probed = MetadataSeiCases.probe(file);
        var timecodes = MetadataSeiCases.probeTimecodes(file);
        assertEquals(sides.size(), probed.size());
        for (var i = 0; i < sides.size(); i++) {
            var expected = sides.get(i);
            var reported = probed.get(i);
            assertEquals(expected.activeFormat().isPresent() ? Integer.toString(expected.activeFormat().getAsInt())
                    : null, reported.get("Active format description.active_format"), "ffprobe active format of " + i);
            if (expected.hdr10Plus().isPresent()) {
                assertEquals(MetadataSeiCases.targetedLuminance(expected.hdr10Plus().get()) + "/1", reported.get(
                        "HDR Dynamic Metadata SMPTE2094-40 (HDR10+).targeted_system_display_maximum_luminance"),
                        "ffprobe HDR10+ of " + i);
            }
            assertEquals(expected.dolbyVisionRpu().isPresent(), reported.containsKey("Dolby Vision RPU Data"),
                    "ffprobe RPU of " + i);
            if (expected.dolbyVisionRpu().isPresent()) {
                var rpu = DolbyVisionRpu.parse(expected.dolbyVisionRpu().get(), 0, expected.dolbyVisionRpu().get().length);
                assertEquals(Integer.toString(rpu.vdrRpuProfile()), reported.get("Dolby Vision Metadata.vdr_rpu_profile"));
                assertEquals(Integer.toString(rpu.vdrBitDepth()), reported.get("Dolby Vision Metadata.vdr_bit_depth"));
            }
            // ffmpeg 8.0 reads cnt_dropped_flag as the drop-frame flag: frame 4, a drop-frame time code that follows
            // no skipped frame number, is checked against the specification only (see MetadataSeiCases)
            if (i != 4) {
                assertEquals(expected.timecodes().stream().map(Timecode::toString).toList(), timecodes.get(i),
                        "ffprobe time codes of " + i);
            }
        }
    }

    @Test
    @DisplayName("HM's TAppDecoder verifies every picture and parses the time codes as written")
    void hm() throws Exception {
        Oracle.assume(Oracle.Tool.HMDEC);
        var sides = sides();
        var options = HevcEncoderOptions.builder().frameRate(RATE).bFrames(2).pictureHash(HevcPictureHash.MD5)
                .build();
        var encoded = encode(options, sides);
        var file = HevcEncoderHarness.write("metadata-hm.hevc", encoded.annexB());
        var dump = file.resolveSibling("metadata-hm-sei.txt");
        var result = Oracle.execute(Oracle.find(Oracle.Tool.HMDEC).orElseThrow(), Duration.ofMinutes(2), null,
                List.of("-b", file.toString(), "--OutputDecodedSEIMessagesFilename=" + dump));
        var log = new String(result.stdout(), StandardCharsets.UTF_8);
        assertEquals(0, result.exitCode(), "TAppDecoder failed: " + log);
        assertFalse(log.contains("ERROR"), log);
        assertEquals(sides.size(), log.lines().filter(line -> line.startsWith("POC") && line.contains(",(OK)]"))
                .count(), log);
        var text = Files.readString(dump);
        // the time codes of frames 0, 2, 3 and 4 in decoding order (I, P, B, B with two B pictures): drop-frame
        // counting is counting_type 4, and only frame 3 follows skipped frame numbers
        var blocks = text.split("Time code SEI message");
        assertEquals(5, blocks.length, text);
        assertTrue(blocks[1].contains("counting_type: 0"), blocks[1]);
        assertTrue(text.contains("cnt_dropped_flag: 1"), text);
        assertEquals(1, text.split("cnt_dropped_flag: 1", -1).length - 1, text);
        assertEquals(2, text.split("counting_type: 4", -1).length - 1, text);
        // three HDR10+, four active format and three bar data messages
        assertEquals(10, text.split("User data registered SEI message", -1).length - 1, text);
    }

    @Test
    @DisplayName("an interlaced frame's metadata goes with its first field and comes back on the woven frame")
    void interlaced() throws Exception {
        var sides = sides();
        var options = HevcEncoderOptions.builder().frameRate(RATE).bFrames(0).fieldOrder(FieldOrder.TOP_FIRST)
                .build();
        var encoded = encode(options, sides);
        assertEquals(2 * sides.size(), encoded.packets().size());
        var decoded = HevcEncoderHarness.decode(encoded);
        assertEquals(sides.size(), decoded.size());
        for (var i = 0; i < sides.size(); i++) {
            var expected = sides.get(i);
            var actual = decoded.get(i).sideData();
            assertArrayEquals(expected.hdr10Plus().orElse(null), actual.hdr10Plus().orElse(null), "HDR10+ of " + i);
            assertArrayEquals(expected.dolbyVisionRpu().orElse(null), actual.dolbyVisionRpu().orElse(null),
                    "RPU of " + i);
            assertEquals(expected.activeFormat(), actual.activeFormat(), "active format of " + i);
            assertEquals(expected.barData(), actual.barData(), "bar data of " + i);
            assertEquals(expected.timecodes(), actual.timecodes(), "time codes of " + i);
        }
    }
}
