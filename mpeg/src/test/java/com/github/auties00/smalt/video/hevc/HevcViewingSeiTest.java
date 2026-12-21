package com.github.auties00.smalt.video.hevc;

import com.github.auties00.smalt.internal.sei.ViewingSeiCases;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.video.VideoFrame;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Checks the Rec. ITU-T H.274 viewing SEI messages HEVC carries (H.265 Annex D: ambient viewing environment,
 * content colour volume, omnidirectional video and sample aspect ratio information) as frame side data, on x265
 * streams with the messages inserted; see {@link ViewingSeiCases}.
 */
@DisplayName("HEVC viewing SEI messages")
class HevcViewingSeiTest {
    private static List<VideoFrame> decode(byte[] stream) throws Exception {
        return HevcSeiTest.decode(stream, HevcDecoderOptions.defaults(), new ArrayList<>());
    }

    private static byte[] stream(int frames, String parameters) throws IOException {
        return Fixtures.read(HevcSeiTest.x265("64x64", frames, "yuv420p", parameters));
    }

    @Test
    @DisplayName("follow the persistence, cancellation and ignore rules of their kind")
    void persistence() throws Exception {
        ViewingSeiCases.persistence(true, stream(8, "bframes=0:keyint=4:min-keyint=4:scenecut=0:open-gop=0"),
                HevcViewingSeiTest::decode);
    }

    @Test
    @DisplayName("report the cubemap projection with its persistence and cancellation")
    void cubemapProjection() throws Exception {
        ViewingSeiCases.cubemapProjection(true, stream(8, "bframes=0:keyint=4:min-keyint=4:scenecut=0:open-gop=0"),
                HevcViewingSeiTest::decode);
    }

    @Test
    @DisplayName("a message for one picture follows it into output order")
    void outputOrder() throws Exception {
        ViewingSeiCases.outputOrder(true, stream(12, "bframes=3:b-adapt=0:keyint=12:scenecut=0"),
                bytes -> HevcSeiTest.write("viewing-order.hevc", bytes), HevcViewingSeiTest::decode);
    }

    @Test
    @DisplayName("the ambient viewing environment matches ffprobe")
    void ambientMatchesFfprobe() throws Exception {
        ViewingSeiCases.ambientMatchesFfprobe(true, stream(9, "bframes=0:keyint=3:min-keyint=3:scenecut=0:open-gop=0"),
                bytes -> HevcSeiTest.write("viewing-ambient.hevc", bytes), HevcViewingSeiTest::decode);
    }

    @Test
    @DisplayName("random payloads never break decoding")
    void randomPayloads() throws Exception {
        ViewingSeiCases.randomPayloads(true, stream(4, "bframes=1"), HevcViewingSeiTest::decode);
    }
}
