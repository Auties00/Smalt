package com.github.auties00.smalt.video;

import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Covers how the reader passes on the frames of a decoder, over raw video in Matroska without frame durations, whose
 * decoder recycles a single picture: any frame the reader returned after polling past it would show the next one.
 */
@DisplayName("VideoReader over a decoder that recycles its picture")
class VideoReaderTest {
    private static final int FRAMES = 6;
    private static final int INTERVAL_MILLIS = 100;

    private static byte[] file() throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        var format = RawVideoFormat.of(RawPixelFormat.GRAY);
        var sink = MediaSink.memory();
        try (var encoder = new RawVideoEncoder(format, 16, 16, new Rational(1000, 1), null);
             var muxer = new MatroskaMuxer(sink)) {
            muxer.addTrack(VideoTrack.builder().id(1).codec(Codec.RAW_VIDEO).timeBase(new Rational(1, 1000))
                    .codecConfig(format.toCodecConfig()).width(16).height(16).build());
            for (var index = 0; index < FRAMES; index++) {
                var picture = YuvPicture.allocate(16, 16, ChromaFormat.MONOCHROME, false, ColorInfo.JPEG);
                picture.y()[0] = (byte) index;
                encoder.encode(new VideoFrame(picture, (long) index * INTERVAL_MILLIS, Packet.UNKNOWN_DURATION, true));
                muxer.writePacket(encoder.poll().withTrackId(1));
            }
            muxer.finish();
        }
        return sink.toByteArray();
    }

    private static int index(VideoFrame frame) {
        return ((YuvPicture) frame.picture()).y()[0];
    }

    private static long millis(VideoReader reader, VideoFrame frame) {
        return reader.track().timeBase().toMicros(frame.pts()) / 1000;
    }

    @Test
    @DisplayName("returns the decoder's own picture, without a copy")
    void sharesPictures() throws Exception {
        try (var reader = VideoReader.open(MediaSource.of(file()))) {
            var first = reader.read();
            assertEquals(0, index(first));
            var second = reader.read();
            assertSame(first.picture(), second.picture());
            assertEquals(1, index(second));
            for (var index = 2; index < FRAMES; index++) {
                assertEquals(index, index(reader.read()));
            }
            assertNull(reader.read());
            assertNull(reader.read());
        }
    }

    @Test
    @DisplayName("keeps the frame displayed at a seek target while it looks at the one after it")
    void seeksBetweenFrames() throws Exception {
        try (var reader = VideoReader.open(MediaSource.of(file()))) {
            // two frames show the interval the last frame is taken to last
            reader.read();
            reader.read();
            for (var target = FRAMES - 1; target >= 0; target--) {
                reader.seek((target * INTERVAL_MILLIS + INTERVAL_MILLIS / 2) * 1000L);
                var shown = reader.read();
                assertEquals(target, index(shown));
                assertEquals((long) target * INTERVAL_MILLIS, millis(reader, shown));
                for (var index = target + 1; index < FRAMES; index++) {
                    var next = reader.read();
                    assertEquals(index, index(next));
                    assertEquals((long) index * INTERVAL_MILLIS, millis(reader, next));
                    assertNotSame(shown.picture(), next.picture());
                }
                assertNull(reader.read());
            }
        }
    }

    @Test
    @DisplayName("forgets the frame it looked ahead at when it seeks again")
    void seeksTwice() throws Exception {
        try (var reader = VideoReader.open(MediaSource.of(file()))) {
            reader.seek(350_000);
            assertEquals(3, index(reader.read()));
            reader.seek(150_000);
            assertEquals(1, index(reader.read()));
            assertEquals(2, index(reader.read()));
            assertEquals(3, index(reader.read()));
        }
    }
}
