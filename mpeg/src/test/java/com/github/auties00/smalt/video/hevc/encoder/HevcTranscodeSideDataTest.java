package com.github.auties00.smalt.video.hevc.encoder;

import com.github.auties00.smalt.container.Timecode;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.internal.sei.MetadataSeiCases;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.DolbyVisionRpus;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import com.github.auties00.smalt.transcode.VideoTranscodeOptions;
import com.github.auties00.smalt.video.BarData;
import com.github.auties00.smalt.video.FrameSideData;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.VideoReader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks that a transcode that re-encodes video keeps the per-frame side data the decoder reports and the encoder
 * writes: HDR10+ metadata, the Dolby Vision RPU, the active format, bars and time codes.
 */
@DisplayName("HEVC re-encode side data")
class HevcTranscodeSideDataTest {
    private static final Rational RATE = new Rational(30, 1);

    private static List<FrameSideData> sides() {
        var sides = new ArrayList<FrameSideData>();
        for (var i = 0; i < 8; i++) {
            sides.add(FrameSideData.builder().hdr10Plus(MetadataSeiCases.hdr10Plus(400 + 100 * i, 1, false))
                    .activeFormat(8 + i % 3).barData(BarData.letterbox(4 + i, 28 - i))
                    .timecodes(List.of(new Timecode(1, 0, 0, i, 30, false)))
                    .dolbyVisionRpu(DolbyVisionRpus.of(DolbyVisionRpus.Kind.PROFILE_8).frame(i).rpu()).build());
        }
        return sides;
    }

    /** {@return an MP4 of HEVC frames that carry the side data} */
    private static byte[] source(List<FrameSideData> sides) throws Exception {
        var pictures = HevcEncoderHarness.sequence(48, 32, sides.size(), 17);
        var source = MediaSink.memory();
        try (var encoder = new HevcEncoder(48, 32, HevcEncoderOptions.builder().frameRate(RATE).build())) {
            var packets = new ArrayList<Packet>();
            var step = RATE.invert().rescale(1, encoder.timeBase());
            for (var i = 0; i < sides.size(); i++) {
                Codecs.encode(encoder, new VideoFrame(pictures.get(i), i * step, step, false, sides.get(i)),
                        packets::add);
            }
            Codecs.finish(encoder, packets::add);
            var track = VideoTrack.builder().id(1).codec(Codec.HEVC).timeBase(encoder.timeBase())
                    .codecConfig(encoder.codecConfig().orElseThrow()).width(48).height(32).frameRate(RATE).build();
            try (var muxer = new Mp4Muxer(source)) {
                muxer.addTrack(track);
                for (var packet : packets) {
                    muxer.writePacket(packet.withTrackId(1));
                }
                muxer.finish();
            }
        }
        return source.toByteArray();
    }

    @Test
    @DisplayName("passes each frame's HDR10+, Dolby Vision RPU, active format, bars and time codes to the encoder")
    void kept() throws Exception {
        var sides = sides();
        var output = MediaSink.memory();
        Transcoder.transcode(MediaSource.of(source(sides)), output, TranscodeOptions.builder()
                .container(OutputContainer.MP4).video(VideoTranscodeOptions.encode(Codec.HEVC)).build());
        var frames = 0;
        try (var reader = VideoReader.open(MediaSource.of(output.toByteArray()))) {
            for (var frame = reader.read(); frame != null; frame = reader.read()) {
                var expected = sides.get(frames);
                var actual = frame.sideData();
                assertArrayEquals(expected.hdr10Plus().orElseThrow(), actual.hdr10Plus().orElse(null),
                        "HDR10+ of " + frames);
                assertArrayEquals(expected.dolbyVisionRpu().orElseThrow(), actual.dolbyVisionRpu().orElse(null),
                        "RPU of " + frames);
                assertEquals(expected.activeFormat(), actual.activeFormat(), "active format of " + frames);
                assertEquals(expected.barData(), actual.barData(), "bars of " + frames);
                assertEquals(expected.timecodes(), actual.timecodes(), "time codes of " + frames + ": "
                        + actual.timecodes().stream().map(code -> code.framesPerSecond() + "/" + code.dropFrame())
                        .toList());
                frames++;
            }
        }
        assertEquals(sides.size(), frames);
        assertTrue(frames > 0);
    }

    @Test
    @DisplayName("drops the active format, bars and Dolby Vision RPU of a resized picture, and keeps the rest")
    void resized() throws Exception {
        var sides = sides();
        var output = MediaSink.memory();
        Transcoder.transcode(MediaSource.of(source(sides)), output, TranscodeOptions.builder()
                .container(OutputContainer.MP4).video(VideoTranscodeOptions.encode(Codec.HEVC).toBuilder()
                        .size(24, 16, com.github.auties00.smalt.transcode.ScaleMode.FIT).build()).build());
        var frames = 0;
        try (var reader = VideoReader.open(MediaSource.of(output.toByteArray()))) {
            for (var frame = reader.read(); frame != null; frame = reader.read()) {
                var expected = sides.get(frames);
                var actual = frame.sideData();
                assertEquals(24, frame.picture().width());
                assertArrayEquals(expected.hdr10Plus().orElseThrow(), actual.hdr10Plus().orElse(null),
                        "HDR10+ of " + frames);
                assertEquals(expected.timecodes(), actual.timecodes(), "time codes of " + frames);
                assertTrue(actual.dolbyVisionRpu().isEmpty(), "RPU of " + frames);
                assertTrue(actual.activeFormat().isEmpty(), "active format of " + frames);
                assertTrue(actual.barData().isEmpty(), "bars of " + frames);
                frames++;
            }
        }
        assertEquals(sides.size(), frames);
    }
}
