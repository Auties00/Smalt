package com.github.auties00.smalt.video.h264;

import com.github.auties00.smalt.internal.sei.ViewingSeiCases;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.video.VideoFrame;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

/**
 * Checks the Rec. ITU-T H.274 viewing SEI messages H.264 carries (H.264 Annex D: ambient viewing environment,
 * content colour volume, omnidirectional video and sample aspect ratio information) as frame side data, on x264
 * streams with the messages inserted; see {@link ViewingSeiCases}.
 */
@DisplayName("H.264 viewing SEI messages")
class H264ViewingSeiTest {
    private static List<VideoFrame> decode(byte[] stream) throws Exception {
        return H264SeiTest.decode(stream, H264DecoderOptions.defaults(), new ArrayList<>());
    }

    private static byte[] stream(int frames, String parameters) throws IOException {
        return Fixtures.read(H264SeiTest.x264("64x64", frames, List.of("-x264-params", parameters)));
    }

    @Test
    @DisplayName("follow the persistence, cancellation and ignore rules of their kind")
    void persistence() throws Exception {
        ViewingSeiCases.persistence(false, stream(8, "bframes=0:keyint=4:min-keyint=4:scenecut=0"),
                H264ViewingSeiTest::decode);
    }

    @Test
    @DisplayName("report the cubemap projection with its persistence and cancellation")
    void cubemapProjection() throws Exception {
        ViewingSeiCases.cubemapProjection(false, stream(8, "bframes=0:keyint=4:min-keyint=4:scenecut=0"),
                H264ViewingSeiTest::decode);
    }

    @Test
    @DisplayName("an RPU-like NAL unit of an unspecified type, as Dolby Vision profile 9 might carry, is ignored")
    void unspecifiedNalUnits() throws Exception {
        var clean = stream(4, "bframes=0");
        // nal_unit_type 25, one of the types H.264 leaves unspecified, with the start of a Dolby Vision RPU
        var unit = new byte[]{0x19, 0x08, 0x09, 0x7C, 0x01, 0x10, (byte) 0x80};
        var marked = ViewingSeiCases.insertEach(clean, false, unit);
        var expected = decode(clean);
        var frames = decode(marked);
        assertEquals(expected.size(), frames.size());
        for (var i = 0; i < frames.size(); i++) {
            assertTrue(frames.get(i).sideData().dolbyVisionRpu().isEmpty(), "frame " + i);
        }
    }

    @Test
    @DisplayName("a message for one picture follows it into output order")
    void outputOrder() throws Exception {
        ViewingSeiCases.outputOrder(false, stream(12, "bframes=3:b-adapt=0:keyint=12:scenecut=0"),
                bytes -> H264SeiTest.write("viewing-order.h264", bytes), H264ViewingSeiTest::decode);
    }

    @Test
    @DisplayName("the ambient viewing environment matches ffprobe")
    void ambientMatchesFfprobe() throws Exception {
        ViewingSeiCases.ambientMatchesFfprobe(false, stream(9, "bframes=0:keyint=3:min-keyint=3:scenecut=0"),
                bytes -> H264SeiTest.write("viewing-ambient.h264", bytes), H264ViewingSeiTest::decode);
    }

    @Test
    @DisplayName("random payloads never break decoding")
    void randomPayloads() throws Exception {
        ViewingSeiCases.randomPayloads(false, stream(4, "bframes=1"), H264ViewingSeiTest::decode);
    }
}
