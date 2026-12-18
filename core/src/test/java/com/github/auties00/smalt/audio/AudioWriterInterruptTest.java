package com.github.auties00.smalt.audio;

import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.io.InterruptedWriters;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.transcode.OutputContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Interrupts {@link AudioWriter} at every call of its sink and at its encoder: a call that ends with
 * {@link InterruptedException} has no effect, the same or another call goes on, and the file equals that of a run
 * without the interrupt.
 */
final class AudioWriterInterruptTest {
    /**
     * The fields that may differ after a call that was taken back: scratch memory, the saved twin of the
     * resampler and what earlier calls owed, which the call handed over before its interrupt.
     */
    private static final Set<String> CACHES = Set.of("AudioWriter.converted", "AudioWriter.mixed",
            "AudioWriter.resampled", "AudioWriter.block", "AudioWriter.resamplerSaved", "WavMuxer.converted",
            "CafMuxer.converted", "AudioWriter.owed", "AudioWriter.polling", "CallOutput.owed");

    private static final int RATE = 8000;

    private static final int BLOCK = 700;

    static Stream<Arguments> containers() {
        return Stream.of(Arguments.of(OutputContainer.WAV, Codec.PCM_S16LE),
                Arguments.of(OutputContainer.AIFF, Codec.PCM_S16BE),
                Arguments.of(OutputContainer.CAF, Codec.PCM_S16BE),
                Arguments.of(OutputContainer.MOV, Codec.PCM_S16BE),
                Arguments.of(OutputContainer.MP4, Codec.PCM_S16LE),
                Arguments.of(OutputContainer.FRAGMENTED_MP4, Codec.PCM_S16LE),
                Arguments.of(OutputContainer.MATROSKA, Codec.PCM_S16LE));
    }

    private static InterruptedWriters.Scenario<AudioWriter> scenario(OutputContainer container, Codec codec) {
        var options = AudioWriterOptions.of(RATE, ChannelLayout.STEREO).toBuilder().codec(codec).build();
        List<Throwing.Consumer<AudioWriter>> calls = new ArrayList<>();
        for (var index = 0; index < 5; index++) {
            var block = block(index);
            calls.add(writer -> writer.write(block));
        }
        var late = block(9);
        return new InterruptedWriters.Scenario<>(sink -> AudioWriter.open(sink, container, options), List.of(),
                List.copyOf(calls), writer -> writer.write(late), AudioWriter::finish, true, CACHES, false, true);
    }

    /**
     * {@return a block of stereo samples that differs with its index}
     *
     * @param index the index of the block
     */
    private static AudioBuffer block(int index) {
        var planes = new float[2][BLOCK];
        for (var frame = 0; frame < BLOCK; frame++) {
            planes[0][frame] = (float) Math.sin((frame + index * BLOCK) * 0.05) * 0.5f;
            planes[1][frame] = (float) Math.cos((frame + index * 31) * 0.021) * 0.25f;
        }
        return new AudioBuffer(ChannelLayout.STEREO, RATE, planes, BLOCK);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("containers")
    @DisplayName("each write and the finish of an audio writer is atomic, on a seekable sink and on a stream")
    void atomic(OutputContainer container, Codec codec) throws Exception {
        var scenario = scenario(container, codec);
        InterruptedWriters.assertAtomic("AudioWriter to " + container, scenario, true);
        InterruptedWriters.assertAtomic("AudioWriter to " + container, scenario, false);
    }

    @Test
    @DisplayName("a write or a finish made while the thread is interrupted throws at once and has no effect")
    void interruptedBefore() throws Exception {
        var options = AudioWriterOptions.of(RATE, ChannelLayout.STEREO).toBuilder().codec(Codec.PCM_S16LE).build();
        var expected = MediaSink.memory();
        try (var writer = AudioWriter.open(expected, OutputContainer.WAV, options)) {
            writer.write(block(0));
            writer.write(block(1));
            writer.finish();
        }
        var memory = MediaSink.memory();
        try (var writer = AudioWriter.open(memory, OutputContainer.WAV, options)) {
            writer.write(block(0));
            Thread.currentThread().interrupt();
            assertThrows(InterruptedException.class, () -> writer.write(block(5)));
            assertFalse(Thread.currentThread().isInterrupted());
            Thread.currentThread().interrupt();
            assertThrows(InterruptedException.class, writer::finish);
            writer.write(block(1));
            Thread.currentThread().interrupt();
            assertThrows(InterruptedException.class, writer::finish);
            writer.finish();
        } finally {
            Thread.interrupted();
        }
        assertArrayEquals(expected.toByteArray(), memory.toByteArray());
    }
}
