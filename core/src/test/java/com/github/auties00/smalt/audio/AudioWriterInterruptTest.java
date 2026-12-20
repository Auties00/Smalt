package com.github.auties00.smalt.audio;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.io.InterruptedSink;
import com.github.auties00.smalt.testkit.io.InterruptedWriters;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.transcode.OutputContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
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

    /**
     * The options of a writer of PCM to WAV at {@link #RATE}, coded at another rate or layout when asked.
     *
     * @param codec the PCM codec
     * @param layout the input layout
     * @param outputRate the coded rate, or 0 for the input rate
     * @param outputLayout the coded layout, or {@code null} for the input layout
     */
    private static AudioWriterOptions options(Codec codec, ChannelLayout layout, int outputRate,
                                              ChannelLayout outputLayout) {
        var builder = AudioWriterOptions.of(RATE, layout).toBuilder().codec(codec);
        if (outputRate > 0) {
            builder.outputSampleRate(outputRate);
        }
        if (outputLayout != null) {
            builder.outputLayout(outputLayout);
        }
        return builder.build();
    }

    /**
     * {@return a block of samples in a layout, which differs with its index}
     *
     * @param layout the layout
     * @param index the index of the block
     */
    private static AudioBuffer block(ChannelLayout layout, int index) {
        var stereo = block(index);
        var planes = new float[layout.channels()][];
        for (var channel = 0; channel < planes.length; channel++) {
            planes[channel] = stereo.planes()[channel % 2];
        }
        return new AudioBuffer(layout, RATE, planes, BLOCK);
    }

    @Nested
    @DisplayName("an interrupt at the encoder")
    final class AtTheEncoder {
        static Stream<Arguments> formats() {
            return Stream.of(Arguments.of("resampled", options(Codec.PCM_S16LE, ChannelLayout.STEREO, 11_025, null)),
                    Arguments.of("mixed down", options(Codec.PCM_S16LE, ChannelLayout.STEREO, 0, ChannelLayout.MONO)),
                    Arguments.of("mixed up after resampling",
                            options(Codec.PCM_S16LE, ChannelLayout.MONO, 16_000, ChannelLayout.STEREO)),
                    Arguments.of("in 64-bit floats", options(Codec.PCM_F64LE, ChannelLayout.STEREO, 0, null)));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("formats")
        @DisplayName("a write of each kind of buffer made while the thread is interrupted has no effect, and the"
                + " resampler is put back")
        void write(String name, AudioWriterOptions options) throws Exception {
            var layout = options.layout();
            var expected = MediaSink.memory();
            try (var writer = AudioWriter.open(expected, OutputContainer.WAV, options)) {
                for (var index = 0; index < 4; index++) {
                    writeAs(writer, index, layout);
                }
                writer.finish();
            }
            var memory = MediaSink.memory();
            try (var writer = AudioWriter.open(memory, OutputContainer.WAV, options)) {
                for (var index = 0; index < 4; index++) {
                    Thread.currentThread().interrupt();
                    var current = index;
                    assertThrowsInterrupted(() -> writeAs(writer, current + 7, layout));
                    writeAs(writer, index, layout);
                }
                assertEquals(4L * BLOCK, writer.framesWritten(), name + ": the interrupted writes counted no input");
                Thread.currentThread().interrupt();
                assertThrowsInterrupted(writer::finish);
                writer.finish();
            } finally {
                Thread.interrupted();
            }
            assertArrayEquals(expected.toByteArray(), memory.toByteArray(), name);
        }

        /**
         * Writes a block as floats, 32-bit integers or doubles, after its index.
         */
        private static void writeAs(AudioWriter writer, int index, ChannelLayout layout) throws Exception {
            var block = block(layout, index);
            switch (index % 3) {
                case 0 -> writer.write(block);
                case 1 -> {
                    var planes = new int[layout.channels()][BLOCK];
                    for (var channel = 0; channel < planes.length; channel++) {
                        for (var frame = 0; frame < BLOCK; frame++) {
                            planes[channel][frame] = Math.round(block.planes()[channel][frame] * (1 << 23));
                        }
                    }
                    writer.write(new IntegerAudioBuffer(layout, RATE, 24, planes, BLOCK));
                }
                default -> {
                    var planes = new double[layout.channels()][BLOCK];
                    for (var channel = 0; channel < planes.length; channel++) {
                        for (var frame = 0; frame < BLOCK; frame++) {
                            planes[channel][frame] = block.planes()[channel][frame];
                        }
                    }
                    writer.write(new DoubleAudioBuffer(layout, RATE, planes, BLOCK));
                }
            }
        }
    }

    @Nested
    @DisplayName("over a caller's muxer without a checkpoint, whose finish goes on in steps")
    final class InSteps {
        private static final AudioWriterOptions PLAIN = options(Codec.PCM_S16LE, ChannelLayout.STEREO, 0, null);

        private static final AudioWriterOptions RESAMPLED = options(Codec.PCM_S16LE, ChannelLayout.STEREO, 11_025,
                null);

        /**
         * Writes blocks 0 to 4, and the late block when asked, then finishes, through the WAV profile's own muxer.
         */
        private static byte[] expected(AudioWriterOptions options, boolean late) throws Exception {
            return expected(options, late, true);
        }

        /**
         * Writes blocks 0 to 4, and the late block when asked, then finishes, through the WAV profile's own muxer,
         * to a sink that seeks or not: a WAV file to a stream reserves no room for an RF64 header.
         */
        private static byte[] expected(AudioWriterOptions options, boolean late, boolean seekable) throws Exception {
            var memory = MediaSink.memory();
            try (var writer = AudioWriter.open(new InterruptedSink(memory, seekable), OutputContainer.WAV, options)) {
                for (var index = 0; index < 5; index++) {
                    writer.write(block(index));
                }
                if (late) {
                    writer.write(block(9));
                }
                writer.finish();
            }
            return memory.toByteArray();
        }

        private static AudioWriter open(MediaSink sink, AudioWriterOptions options) throws Exception {
            return AudioWriter.open(new Opaque(Containers.openMuxer(OutputContainer.WAV, sink)), options);
        }

        @ParameterizedTest(name = "resampled: {0}")
        @ValueSource(booleans = {false, true})
        @DisplayName("the file equals that of the profile's muxer, whose finish is held")
        void sameFile(boolean resampled) throws Exception {
            var options = resampled ? RESAMPLED : PLAIN;
            var memory = MediaSink.memory();
            try (var writer = open(memory, options)) {
                for (var index = 0; index < 5; index++) {
                    writer.write(block(index));
                }
                writer.finish();
                assertThrows(IllegalStateException.class, writer::finish, "a second finish()");
            }
            assertArrayEquals(expected(options, false), memory.toByteArray());
        }

        @ParameterizedTest(name = "resampled: {0}")
        @ValueSource(booleans = {false, true})
        @DisplayName("an interrupt before the muxer took a packet of the flush takes the finish back, so a write"
                + " may follow")
        void takenBack(boolean resampled) throws Exception {
            var options = resampled ? RESAMPLED : PLAIN;
            var memory = MediaSink.memory();
            try (var writer = open(memory, options)) {
                for (var index = 0; index < 5; index++) {
                    writer.write(block(index));
                }
                for (var attempt = 0; attempt < 2; attempt++) {
                    Thread.currentThread().interrupt();
                    assertThrowsInterrupted(writer::finish);
                }
                writer.write(block(9));
                writer.finish();
            } finally {
                Thread.interrupted();
            }
            assertArrayEquals(expected(options, true), memory.toByteArray());
        }

        @ParameterizedTest(name = "seekable: {0}")
        @ValueSource(booleans = {true, false})
        @DisplayName("an interrupt at a sink call of the finish leaves only finish(), which goes on to the same file")
        void resumes(boolean seekable) throws Exception {
            var expected = expected(PLAIN, false, seekable);
            var plain = new InterruptedSink(MediaSink.memory(), seekable);
            int written;
            try (var writer = open(plain, PLAIN)) {
                for (var index = 0; index < 5; index++) {
                    writer.write(block(index));
                }
                written = plain.calls();
                writer.finish();
            }
            var total = plain.calls();
            assertTrue(total > written, "the finish calls the sink");
            var interrupted = 0;
            for (var point = written + 1; point <= total; point++) {
                for (var moment : InterruptedSink.Moment.values()) {
                    var label = "sink call " + point + " of " + total + " interrupted " + moment;
                    var memory = MediaSink.memory();
                    var sink = new InterruptedSink(memory, seekable);
                    sink.arm(point, 1, moment);
                    try (var writer = open(sink, PLAIN)) {
                        for (var index = 0; index < 5; index++) {
                            writer.write(block(index));
                        }
                        for (var done = false; !done; ) {
                            try {
                                writer.finish();
                                // the last sink call may have taken its bytes and set the status
                                Thread.interrupted();
                                done = true;
                            } catch (InterruptedException exception) {
                                assertFalse(Thread.currentThread().isInterrupted(), label + ": the status is clear");
                                var error = assertThrows(IllegalStateException.class, () -> writer.write(block(9)),
                                        label + ": a write after the muxer took a part of the finish");
                                assertTrue(error.getMessage().contains("only finish()"), label);
                                interrupted++;
                            }
                        }
                        assertThrows(IllegalStateException.class, writer::finish, label + ": a second finish()");
                    } finally {
                        Thread.interrupted();
                    }
                    assertArrayEquals(expected, memory.toByteArray(), label);
                }
            }
            assertTrue(interrupted > 0, "some finish was interrupted");
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.smalt.audio.AudioWriterInterruptTest$InSteps#moments")
        @DisplayName("packets a write owes after an interrupt are handed over before the finish")
        void owed(InterruptedSink.Moment moment) throws Exception {
            var expected = expected(PLAIN, false);
            var plain = new InterruptedSink(MediaSink.memory(), true);
            int before;
            try (var writer = open(plain, PLAIN)) {
                for (var index = 0; index < 4; index++) {
                    writer.write(block(index));
                }
                before = plain.calls();
                writer.write(block(4));
                assertTrue(plain.calls() > before, "the last write calls the sink");
            }
            var memory = MediaSink.memory();
            var sink = new InterruptedSink(memory, true);
            sink.arm(before + 1, 1, moment);
            try (var writer = open(sink, PLAIN)) {
                for (var index = 0; index < 5; index++) {
                    writer.write(block(index));
                }
                assertTrue(Thread.interrupted(), "the write that owes returns with the status set");
                writer.finish();
            } finally {
                Thread.interrupted();
            }
            assertArrayEquals(expected, memory.toByteArray());
        }

        static Stream<InterruptedSink.Moment> moments() {
            return Stream.of(InterruptedSink.Moment.values());
        }
    }

    private static void assertThrowsInterrupted(Throwing.Runnable call) {
        assertThrows(InterruptedException.class, call::run);
        assertFalse(Thread.currentThread().isInterrupted(), "the status is clear after the throw");
    }

    /**
     * Passes every call on to a muxer, so that no checkpoint is registered for it.
     */
    private record Opaque(Muxer muxer) implements Muxer {
        @Override
        public void addTrack(Track track) throws IOException, MediaException.Malformed, MediaException.Unsupported,
                MediaException.LimitExceeded, InterruptedException {
            muxer.addTrack(track);
        }

        @Override
        public boolean supportsTags() {
            return muxer.supportsTags();
        }

        @Override
        public void setTags(MediaTags tags) throws IOException, MediaException.Unsupported,
                MediaException.CapacityExceeded, InterruptedException {
            muxer.setTags(tags);
        }

        @Override
        public void writePacket(Packet packet) throws IOException, MediaException.Malformed,
                MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                InterruptedException {
            muxer.writePacket(packet);
        }

        @Override
        public void updateCodecConfig(int trackId, byte[] config) throws IOException, MediaException.Malformed,
                MediaException.CapacityExceeded, InterruptedException {
            muxer.updateCodecConfig(trackId, config);
        }

        @Override
        public void finish() throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
                MediaException.CapacityExceeded, InterruptedException {
            muxer.finish();
        }

        @Override
        public void close() {
            muxer.close();
        }
    }
}
