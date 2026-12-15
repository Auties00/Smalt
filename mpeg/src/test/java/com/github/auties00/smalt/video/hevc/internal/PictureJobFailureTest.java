package com.github.auties00.smalt.video.hevc.internal;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.hevc.HevcDecoder;
import com.github.auties00.smalt.video.hevc.HevcDecoderOptions;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoder;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoderOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Makes the picture job of an HEVC picture fail with an unchecked exception, as a defect of the decoder would, and
 * checks that the exception reaches the caller unchanged, that the output of the call stays drained, and that the
 * decoder closes without hanging or rethrowing it.
 */
@DisplayName("HEVC decoder after a failing picture job")
class PictureJobFailureTest {
    private static final int WIDTH = 176;

    private static final int HEIGHT = 144;

    private static final int FRAMES = 24;

    private static final Duration LIMIT = Duration.ofMinutes(2);

    private static final Rational FRAME = new Rational(1, 25);

    @Test
    @DisplayName("propagates the exception of a picture job unchanged, once, and closes")
    void failingJob() throws Exception {
        Skip.unless(ParallelBands.enabled(), "env:threads", "picture jobs need helper threads");
        var packets = new ArrayList<Packet>();
        byte[] config;
        var options = HevcEncoderOptions.builder().frameRate(new Rational(25, 1)).timeBase(FRAME).build();
        try (var encoder = new HevcEncoder(WIDTH, HEIGHT, options)) {
            for (var i = 0; i < FRAMES; i++) {
                Codecs.encode(encoder, new VideoFrame(picture(i), i, 1, false), packets::add);
            }
            Codecs.finish(encoder, packets::add);
            config = encoder.codecConfig().orElse(null);
        }
        var track = VideoTrack.builder().id(1).codec(Codec.HEVC).timeBase(FRAME).width(WIDTH).height(HEIGHT)
                .codecConfig(config).build();
        var failures = new NullPointerException[2];
        assertTimeoutPreemptively(LIMIT, () -> {
            var decoder = new HevcDecoder(track, HevcDecoderOptions.builder().threads(4).build());
            var idle = idleDecoders(decoder);
            var poison = new PictureDecoder();
            // the first picture this decoder decodes dereferences its row counts
            var rows = PictureDecoder.class.getDeclaredField("rowCount");
            rows.setAccessible(true);
            rows.set(poison, null);
            try {
                for (var i = 0; i < packets.size() && failures[0] == null; i++) {
                    if (i == FRAMES / 2) {
                        idle.add(poison);
                    }
                    try {
                        decoder.decode(packets.get(i));
                        drain(decoder);
                    } catch (NullPointerException failure) {
                        failures[0] = failure;
                    }
                }
                if (failures[0] == null) {
                    try {
                        decoder.finish();
                        drain(decoder);
                    } catch (NullPointerException failure) {
                        failures[0] = failure;
                    }
                }
                if (failures[0] != null) {
                    assertNull(decoder.poll(), "the output of the failed call is not drained");
                }
            } finally {
                idle.remove(poison);
                try {
                    decoder.close();
                } catch (NullPointerException failure) {
                    // another job took the poisoned decoder before it was withdrawn
                    failures[1] = failure;
                }
            }
        });
        assertNotNull(failures[0], "the failure of the picture job did not propagate");
        assertTrue(thrownByPictureDecoder(failures[0]), () -> "not thrown by the picture decoder: " + trace(failures[0]));
        if (failures[1] != null) {
            assertNotSame(failures[0], failures[1], "close rethrew the failure that already propagated");
            assertTrue(thrownByPictureDecoder(failures[1]), () -> "not thrown by the picture decoder: " + trace(failures[1]));
        }
    }

    private static void drain(HevcDecoder decoder) throws Exception {
        while (decoder.poll() != null) {
            // the frames of the packet
        }
    }

    private static boolean thrownByPictureDecoder(Throwable failure) {
        return Arrays.stream(failure.getStackTrace())
                .anyMatch(frame -> frame.getClassName().equals(PictureDecoder.class.getName()));
    }

    private static String trace(Throwable failure) {
        var out = new StringWriter();
        failure.printStackTrace(new PrintWriter(out));
        return out.toString();
    }

    @SuppressWarnings("unchecked")
    private static Queue<PictureDecoder> idleDecoders(HevcDecoder decoder) throws ReflectiveOperationException {
        var engineField = HevcDecoder.class.getDeclaredField("engine");
        engineField.setAccessible(true);
        var engine = engineField.get(decoder);
        var idleField = HevcDecoderEngine.class.getDeclaredField("idleDecoders");
        idleField.setAccessible(true);
        return (Queue<PictureDecoder>) idleField.get(engine);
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
