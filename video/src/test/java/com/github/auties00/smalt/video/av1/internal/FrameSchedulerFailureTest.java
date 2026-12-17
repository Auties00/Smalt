package com.github.auties00.smalt.video.av1.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.av1.Av1Decoder;
import com.github.auties00.smalt.video.av1.Av1DecoderOptions;
import com.github.auties00.smalt.video.av1.Av1Encoder;
import com.github.auties00.smalt.video.av1.Av1EncoderOptions;
import com.github.auties00.smalt.video.vp9.internal.Vp9TestVideo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Makes one task of a frame of the AV1 decoder fail with an unchecked exception, as a defect of the decoder would,
 * and checks that the exception reaches the caller unchanged, that no wait hangs on the failed frame and that the
 * decoder still decodes and closes.
 */
@DisplayName("AV1 frame scheduler after a failing task")
class FrameSchedulerFailureTest {
    private static final Rational TIME_BASE = new Rational(1, 90_000);

    private static final Duration LIMIT = Duration.ofMinutes(2);

    private static final int WIDTH = 352;

    private static final int HEIGHT = 288;

    private static final int FRAMES = 12;

    /**
     * The unchecked exception the poisoned frame throws.
     */
    private static final class Injected extends RuntimeException {
        Injected() {
            super("injected task failure");
        }
    }

    @ParameterizedTest(name = "frame delay {0}")
    @ValueSource(ints = {1, 4})
    @DisplayName("propagates the exception of a task unchanged, then decodes and closes without hanging")
    void failingTask(int frameDelay) throws Exception {
        var packets = new ArrayList<Packet>();
        byte[] config;
        try (var encoder = new Av1Encoder(WIDTH, HEIGHT, Av1EncoderOptions.forRealtime())) {
            var pictures = Vp9TestVideo.synthesize(WIDTH, HEIGHT, FRAMES);
            for (var i = 0; i < pictures.size(); i++) {
                Codecs.encode(encoder, new VideoFrame(pictures.get(i), i * 3000L, 3000, false), packets::add);
            }
            Codecs.finish(encoder, packets::add);
            config = encoder.codecConfig().orElseThrow();
        }
        var track = VideoTrack.builder().id(1).codec(Codec.AV1).timeBase(TIME_BASE).codecConfig(config)
                .width(WIDTH).height(HEIGHT).build();
        var options = Av1DecoderOptions.builder().maxFrameDelay(frameDelay).build();
        var injected = new Injected();
        var failures = new ArrayList<RuntimeException>();
        assertTimeoutPreemptively(LIMIT, () -> {
            var decoder = new Av1Decoder(track, options);
            try {
                for (var i = 0; i < packets.size(); i++) {
                    if (i == FRAMES / 2) {
                        poisonNextFrame(decoder, injected);
                    }
                    try {
                        Codecs.decode(decoder, packets.get(i), frame -> {
                        });
                    } catch (Injected exception) {
                        failures.add(exception);
                        drain(decoder);
                    } catch (MediaException expected) {
                        // the frames that predict from the failed frame are corrupt
                        drain(decoder);
                    }
                }
                try {
                    Codecs.finish(decoder, frame -> {
                    });
                } catch (Injected exception) {
                    failures.add(exception);
                } catch (MediaException expected) {
                    // the frames that predict from the failed frame are corrupt
                }
            } finally {
                decoder.close();
            }
        });
        assertEquals(1, failures.size(), "failures");
        assertSame(injected, failures.getFirst());
    }

    /**
     * Polls until the output is drained, accepting the failures of corrupt frames.
     */
    private static void drain(Av1Decoder decoder) throws InterruptedException {
        while (true) {
            try {
                if (decoder.poll() == null) {
                    return;
                }
            } catch (MediaException expected) {
                // ends the output
                return;
            }
        }
    }

    /**
     * Makes the next frame the decoder submits throw an exception from the first coefficient its parsing reads,
     * once.
     */
    @SuppressWarnings("unchecked")
    private static void poisonNextFrame(Av1Decoder decoder, Injected injected) throws ReflectiveOperationException {
        var contextField = Av1Decoder.class.getDeclaredField("context");
        contextField.setAccessible(true);
        var context = (Av1Context) contextField.get(decoder);
        var idleField = Av1Context.class.getDeclaredField("idle");
        idleField.setAccessible(true);
        var idle = (ArrayDeque<FrameJob>) idleField.get(context);
        var job = new FrameJob();
        var t = job.t;
        t.coefSource = (task, a, aOff, l, lOff, tx, bs, b, intra, plane, cf) -> {
            task.coefSource = null;
            throw injected;
        };
        idle.addFirst(job);
    }
}
