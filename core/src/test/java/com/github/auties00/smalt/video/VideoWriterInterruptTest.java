package com.github.auties00.smalt.video;

import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.io.InterruptedSink;
import com.github.auties00.smalt.testkit.io.InterruptedWriters;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Interrupts {@link VideoWriter} at every call of its sink and at its encoder: a call that ends with
 * {@link InterruptedException} has no effect, the same or another call goes on, and the file equals that of a run
 * without the interrupt. Raw video keeps the encoder out of the way; the encoders of the other modules have tests of
 * their own there.
 */
final class VideoWriterInterruptTest {
    /**
     * The fields that may differ after a call that was taken back: what earlier calls owed, which the call handed
     * over before its interrupt.
     */
    private static final Set<String> CACHES = Set.of("VideoWriter.owed", "VideoWriter.polling",
            "VideoWriter.trackOwed", "VideoWriter.tagsOwed", "CallOutput.owed");

    private static final VideoWriterOptions OPTIONS = VideoWriterOptions.of(16, 8, new Rational(25, 1)).toBuilder()
            .codec(Codec.RAW_VIDEO).build();

    private static Picture picture(int index) {
        var picture = YuvPicture.allocate(16, 8, ChromaFormat.YUV420, false, ColorInfo.BT709_LIMITED);
        var y = picture.y();
        for (var at = 0; at < y.length; at++) {
            y[at] = (byte) (at * 7 + index * 13);
        }
        return picture;
    }

    /**
     * {@return a muxer of the caller's, which offers no checkpoint, that writes through another one}
     *
     * @param inner the muxer that writes
     */
    private static Muxer foreign(Muxer inner) {
        return (Muxer) Proxy.newProxyInstance(Muxer.class.getClassLoader(), new Class<?>[]{Muxer.class},
                (proxy, method, arguments) -> {
                    try {
                        return method.invoke(inner, arguments);
                    } catch (InvocationTargetException exception) {
                        throw exception.getCause();
                    }
                });
    }

    private static InterruptedWriters.Scenario<VideoWriter> scenario(InterruptedWriters.Opener<VideoWriter> opener) {
        List<Throwing.Consumer<VideoWriter>> calls = new ArrayList<>();
        for (var index = 0; index < 4; index++) {
            var picture = picture(index);
            calls.add(writer -> writer.write(picture));
        }
        var late = picture(9);
        return new InterruptedWriters.Scenario<>(opener, List.of(), List.copyOf(calls), writer -> writer.write(late),
                VideoWriter::finish, true, CACHES, false, true);
    }

    @Test
    @DisplayName("each write and the finish of a video writer over a Matroska muxer is atomic")
    void atomic() throws Exception {
        var scenario = scenario(sink -> VideoWriter.open(new MatroskaMuxer(sink), OPTIONS));
        InterruptedWriters.assertAtomic("VideoWriter to Matroska", scenario, true);
        InterruptedWriters.assertAtomic("VideoWriter to Matroska", scenario, false);
    }

    @Test
    @DisplayName("the first picture, which creates the encoder, is taken back whole when it is interrupted")
    void firstPicture() throws Exception {
        var options = VideoWriterOptions.defaults().toBuilder().codec(Codec.RAW_VIDEO).build();
        var expected = MediaSink.memory();
        try (var writer = VideoWriter.open(new MatroskaMuxer(expected), options)) {
            writer.write(picture(1));
            writer.finish();
        }
        var memory = MediaSink.memory();
        try (var writer = VideoWriter.open(new MatroskaMuxer(memory), options)) {
            Thread.currentThread().interrupt();
            assertThrows(InterruptedException.class, () -> writer.write(picture(0)));
            assertFalse(Thread.currentThread().isInterrupted());
            writer.write(picture(1));
            writer.finish();
        } finally {
            Thread.interrupted();
        }
        assertArrayEquals(expected.toByteArray(), memory.toByteArray());
    }

    @Test
    @DisplayName("a finish over a muxer of the caller's keeps its place once the muxer took a part of it: only finish or close can follow")
    void finishInSteps() throws Exception {
        var expected = MediaSink.memory();
        try (var writer = VideoWriter.open(foreign(new MatroskaMuxer(expected)), OPTIONS)) {
            writer.write(picture(0));
            writer.write(picture(1));
            writer.finish();
        }
        for (var point = 1; ; point++) {
            var memory = MediaSink.memory();
            var sink = new InterruptedSink(memory, true);
            try (var writer = VideoWriter.open(foreign(new MatroskaMuxer(sink)), OPTIONS)) {
                writer.write(picture(0));
                writer.write(picture(1));
                var before = sink.calls();
                sink.arm(before + point, 1, InterruptedSink.Moment.BEFORE);
                try {
                    writer.finish();
                    Thread.interrupted();
                    assertArrayEquals(expected.toByteArray(), memory.toByteArray(), "call " + point);
                    return;
                } catch (InterruptedException _) {
                    assertThrows(IllegalStateException.class, () -> writer.write(picture(2)));
                    writer.finish();
                }
            } finally {
                Thread.interrupted();
            }
            assertArrayEquals(expected.toByteArray(), memory.toByteArray(), "call " + point + " made again");
        }
    }
}
