package com.github.auties00.smalt.property;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioEncoder;
import com.github.auties00.smalt.audio.AudioEncoderOptions;
import com.github.auties00.smalt.audio.AudioEncoders;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.io.TimedInterrupts;
import com.github.auties00.smalt.testkit.io.InterruptedVideoEncoder;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.video.VideoEncoderOptions;
import com.github.auties00.smalt.video.VideoEncoders;
import com.github.auties00.smalt.video.VideoFrame;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every registered encoder answers an interrupt at a unit of work and a call it ends had no effect: the stream that
 * follows is the one a run without the interrupt makes. The codecs' own tests cover their modes.
 */
@DisplayName("interrupted encoders")
class EncoderInterruptContractTest {
    @Nested
    @DisplayName("video")
    class Video {
        static Stream<Arguments> encoders() {
            return Arrays.stream(Codec.values()).filter(VideoEncoders::isSupported)
                    .flatMap(codec -> Stream.of(Arguments.of(codec, true), Arguments.of(codec, false)));
        }

        @ParameterizedTest(name = "{0}, real time {1}")
        @MethodSource("encoders")
        @DisplayName("an interrupted call has no effect")
        void interrupted(Codec codec, boolean realtime) throws Exception {
            var options = VideoEncoderOptions.builder().size(96, 80).frameRate(Streams.FRAME_RATE).keyframeInterval(5)
                    .bitrate(200_000).realtime(realtime).threads(1).build();
            long duration;
            try (var encoder = VideoEncoders.create(codec, options)) {
                duration = encoder.timeBase().denominator() / (encoder.timeBase().numerator() * 25L);
            }
            var frames = InterruptedVideoEncoder.frames(96, 80, 8, 5).stream()
                    .map(frame -> new VideoFrame(frame.picture(), frame.pts() * duration, duration, false)).toList();
            var checks = InterruptedVideoEncoder.check(new InterruptedVideoEncoder.Case(codec + ", real time " + realtime,
                    () -> VideoEncoders.create(codec, options), frames), 15);
            assertTrue(checks >= 2 * frames.size(), codec + " checks at the start of every call: " + checks);
        }
    }

    @Nested
    @DisplayName("audio")
    class Audio {
        static Stream<Codec> encoders() {
            return Arrays.stream(Codec.values()).filter(AudioEncoders::isSupported);
        }

        private static AudioEncoder create(Codec codec) throws Exception {
            var mono = codec == Codec.AMR_NB || codec == Codec.AMR_WB;
            var rate = codec == Codec.AMR_NB ? 8000 : codec == Codec.AMR_WB ? 16_000 : 48_000;
            return AudioEncoders.create(codec, AudioEncoderOptions.builder()
                    .format(rate, mono ? ChannelLayout.MONO : ChannelLayout.STEREO).build());
        }

        private static List<AudioBuffer> blocks(AudioEncoder encoder) {
            var blocks = new ArrayList<AudioBuffer>();
            // blocks that do not fall on the codec's frames, so that a call completes none or several packets
            var planes = Streams.samples(encoder.layout(), encoder.sampleRate(), 6 * 1500, 16, 11);
            for (var start = 0; start < 6 * 1500; start += 1500) {
                var from = start;
                blocks.add(new AudioBuffer(encoder.layout(), encoder.sampleRate(), Arrays.stream(planes)
                        .map(plane -> Arrays.copyOfRange(plane, from, from + 1500)).toArray(float[][]::new), 1500));
            }
            return blocks;
        }

        private static void retry(int[] interrupts, Throwing.Runnable call) throws Exception {
            while (true) {
                try {
                    call.run();
                    return;
                } catch (InterruptedException interrupted) {
                    assertFalse(Thread.currentThread().isInterrupted());
                    interrupts[0]++;
                }
            }
        }

        private static void poll(AudioEncoder encoder, List<String> packets, int[] interrupts) throws Exception {
            var more = new boolean[]{true};
            while (more[0]) {
                retry(interrupts, () -> {
                    var packet = encoder.poll();
                    if (packet == null) {
                        more[0] = false;
                    } else {
                        packets.add(packet.pts() + "+" + packet.duration() + " " + Arrays.hashCode(packet.data()));
                    }
                });
            }
        }

        private static List<String> run(Codec codec, int point, int[] interrupts, int[] checks) throws Exception {
            var packets = new ArrayList<String>();
            try (var encoder = create(codec)) {
                var blocks = blocks(encoder);
                ParallelBands.interruptAt(point);
                try {
                    for (var block : blocks) {
                        retry(interrupts, () -> encoder.encode(block));
                        poll(encoder, packets, interrupts);
                    }
                    retry(interrupts, encoder::finish);
                    poll(encoder, packets, interrupts);
                } finally {
                    checks[0] = point - ParallelBands.disarm();
                }
            }
            return packets;
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("encoders")
        @DisplayName("an interrupted call has no effect")
        void interrupted(Codec codec) throws Exception {
            var interrupts = new int[1];
            var checks = new int[1];
            var expected = run(codec, Integer.MAX_VALUE, interrupts, checks);
            assertEquals(0, interrupts[0]);
            var count = checks[0];
            assertTrue(count >= 2 * 6 + 2, codec + " checks at the start of every call: " + count);
            for (var point = 1; point <= count; point += Math.max(1, count / 40)) {
                interrupts[0] = 0;
                assertEquals(expected, run(codec, point, interrupts, checks), codec + " interrupted at check " + point);
                assertEquals(1, interrupts[0], codec + " interrupted at check " + point);
            }
        }

        private static List<String> timed(Codec codec, TimedInterrupts calls) throws Exception {
            var packets = new ArrayList<String>();
            try (var encoder = create(codec)) {
                for (var block : blocks(encoder)) {
                    calls.call(() -> {
                        encoder.encode(block);
                        return null;
                    });
                    for (var packet = calls.call(encoder::poll); packet != null; packet = calls.call(encoder::poll)) {
                        packets.add(packet.pts() + " " + Arrays.hashCode(packet.data()));
                    }
                }
                calls.call(() -> {
                    encoder.finish();
                    return null;
                });
                for (var packet = calls.call(encoder::poll); packet != null; packet = calls.call(encoder::poll)) {
                    packets.add(packet.pts() + " " + Arrays.hashCode(packet.data()));
                }
            }
            return packets;
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("encoders")
        @DisplayName("a call answers the interrupt of another thread")
        void anotherThread(Codec codec) throws Exception {
            var calls = new TimedInterrupts(codec + " encoder", 59, 30, false);
            var expected = timed(codec, calls.measure());
            for (var round = 0; round < 3; round++) {
                assertEquals(expected, timed(codec, calls.interrupt()), codec.toString());
            }
            calls.report();
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("encoders")
        @DisplayName("a call on an interrupted thread throws at its start and clears the status")
        void interruptedThread(Codec codec) throws Exception {
            try (var encoder = create(codec)) {
                var block = blocks(encoder).getFirst();
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, () -> encoder.encode(block));
                assertFalse(Thread.currentThread().isInterrupted());
                assertEquals(null, encoder.poll());
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, encoder::finish);
                assertFalse(Thread.currentThread().isInterrupted());
            }
        }
    }
}
