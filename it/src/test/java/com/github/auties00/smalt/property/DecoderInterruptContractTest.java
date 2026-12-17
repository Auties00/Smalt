package com.github.auties00.smalt.property;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioDecoder;
import com.github.auties00.smalt.audio.AudioDecoders;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.io.TimedInterrupts;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoDecoder;
import com.github.auties00.smalt.video.VideoDecoderOptions;
import com.github.auties00.smalt.video.VideoDecoders;
import com.github.auties00.smalt.video.VideoFrame;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Holds every registered decoder to the interrupt contract: a call checks the interrupt status at its start and at
 * every unit of work, and a call that throws {@link InterruptedException} had no effect, so that calling it again
 * gives the output of an uninterrupted run, bit for bit.
 *
 * <p>The test interrupts a decode of the stream of each codec at every unit check of the calling thread in turn
 * ({@link ParallelBands#interruptAt(int)}), retries the interrupted call, and compares every output with the
 * uninterrupted run. A second set of runs is interrupted by another thread ({@link TimedInterrupts}), which also
 * bounds the time to the answer and finds work that goes on after it.
 */
@DisplayName("interrupt contract of the registered decoders")
class DecoderInterruptContractTest {
    /**
     * The most interrupt points tried per stream; longer streams are sampled evenly.
     */
    private static final int MOST_POINTS = 240;

    @AfterEach
    void disarm() {
        ParallelBands.disarm();
        Thread.interrupted();
    }

    /**
     * Runs one decoder call, calling it again as long as it throws {@link InterruptedException}, which must leave the
     * interrupt status clear.
     */
    private static <T> T retry(int[] interrupts, Throwing.Supplier<T> call) throws Exception {
        while (true) {
            try {
                return call.get();
            } catch (InterruptedException interrupted) {
                assertFalse(Thread.currentThread().isInterrupted(), "the interrupt status is clear after the throw");
                interrupts[0]++;
            }
        }
    }

    /**
     * Returns the interrupt points to try for a run of {@code checks} unit checks.
     */
    private static int[] points(int checks) {
        var count = Math.min(checks, MOST_POINTS);
        var points = new int[count];
        for (var index = 0; index < count; index++) {
            points[index] = 1 + (int) ((long) index * checks / count);
        }
        return points;
    }

    /**
     * The outputs of a run and the number of unit checks the calling thread made.
     */
    private record Run(List<Long> outputs, int checks, int interrupts) {
    }

    @Nested
    @DisplayName("video")
    class Video {
        private static long checksum(Picture picture) {
            var crc = new CRC32();
            switch (picture) {
                case YuvPicture yuv -> {
                    rows(crc, yuv.y(), yuv.yStride(), yuv.width(), yuv.height());
                    if (yuv.chromaFormat().hasChroma()) {
                        rows(crc, yuv.u(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
                        rows(crc, yuv.v(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
                    }
                    if (yuv.alpha() != null) {
                        rows(crc, yuv.alpha(), yuv.alphaStride(), yuv.width(), yuv.height());
                    }
                }
                case Yuv16Picture yuv -> {
                    for (var sample : yuv.y()) {
                        crc.update(sample);
                        crc.update(sample >> 8);
                    }
                }
                case RgbaPicture rgba -> rows(crc, rgba.pixels(), rgba.stride(), rgba.width() * 4, rgba.height());
                case Rgba16Picture rgba -> {
                    for (var sample : rgba.pixels()) {
                        crc.update(sample);
                        crc.update(sample >> 8);
                    }
                }
                default -> throw new AssertionError(picture.getClass());
            }
            return crc.getValue();
        }

        private static void rows(CRC32 crc, byte[] plane, int stride, int width, int height) {
            for (var row = 0; row < height; row++) {
                crc.update(plane, row * stride, width);
            }
        }

        private static void poll(VideoDecoder decoder, List<Long> outputs, int[] interrupts) throws Exception {
            for (var frame = retry(interrupts, decoder::poll); frame != null; frame = retry(interrupts, decoder::poll)) {
                outputs.add(checksum(frame.picture()) * 31 + frame.pts());
            }
        }

        /**
         * Decodes the stream of a codec twice over, the calling thread armed to be interrupted at its
         * {@code point}-th unit check, or never when {@code point} is 0.
         */
        private static Run run(Codec codec, int threads, int point) throws Exception {
            return run(Catalog.stream(codec), threads, point);
        }

        private static Run run(Streams.Encoded stream, int threads, int point) throws Exception {
            var outputs = new ArrayList<Long>();
            var interrupts = new int[1];
            int left;
            try (var decoder = VideoDecoders.create((VideoTrack) stream.track(),
                    VideoDecoderOptions.builder().threads(threads).build())) {
                ParallelBands.interruptAt(point == 0 ? Integer.MAX_VALUE : point);
                try {
                    for (var pass = 0; pass < 2; pass++) {
                        for (var packet : stream.packets()) {
                            retry(interrupts, () -> {
                                decoder.decode(packet);
                                return null;
                            });
                            poll(decoder, outputs, interrupts);
                        }
                    }
                    retry(interrupts, () -> {
                        decoder.finish();
                        return null;
                    });
                    poll(decoder, outputs, interrupts);
                } finally {
                    left = ParallelBands.disarm();
                }
            }
            return new Run(outputs, point == 0 ? Integer.MAX_VALUE - left : 0, interrupts[0]);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.smalt.property.DecoderPullContractTest#videoCodecs")
        @DisplayName("an interrupted call has no effect, on one thread")
        void singleThread(Codec codec) throws Exception {
            var expected = run(codec, 1, 0);
            assertEquals(0, expected.interrupts());
            assertTrue(expected.checks() >= 3 * Catalog.stream(codec).packets().size(),
                    codec + " checks at the start of every call: " + expected.checks());
            for (var point : points(expected.checks())) {
                var actual = run(codec, 1, point);
                assertEquals(1, actual.interrupts(), codec + " interrupted at check " + point);
                assertEquals(expected.outputs(), actual.outputs(), codec + " interrupted at check " + point);
            }
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.smalt.property.DecoderPullContractTest#videoCodecs")
        @DisplayName("an interrupted call has no effect, on several threads")
        void threads(Codec codec) throws Exception {
            var expected = run(codec, 1, 0);
            var counted = run(codec, 4, 0);
            assertEquals(expected.outputs(), counted.outputs());
            var points = points(counted.checks());
            for (var index = 0; index < points.length; index += 3) {
                var actual = run(codec, 4, points[index]);
                assertTrue(actual.interrupts() <= 1, codec + " interrupted at check " + points[index]);
                assertEquals(expected.outputs(), actual.outputs(), codec + " interrupted at check " + points[index]);
            }
        }

        static Stream<Codec> largeCodecs() {
            return Stream.of(Codec.H264, Codec.HEVC, Codec.VP8, Codec.VP9, Codec.AV1, Codec.MJPEG);
        }

        private static final Map<Codec, Streams.Encoded> LARGE = new ConcurrentHashMap<>();

        /**
         * Returns a stream of pictures with many units of work: several macroblock, superblock or tile rows, and
         * loop filter and threading paths that small pictures skip.
         */
        private static Streams.Encoded large(Codec codec) throws Exception {
            var stream = LARGE.get(codec);
            if (stream == null) {
                var realtime = codec != Codec.H264 && codec != Codec.HEVC;
                stream = Streams.video(codec, 640, 352, 6, builder -> builder.realtime(realtime).threads(1)
                        .keyframeInterval(3));
                LARGE.put(codec, stream);
            }
            return stream;
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("largeCodecs")
        @DisplayName("an interrupted call has no effect on a stream of larger pictures")
        void largePictures(Codec codec) throws Exception {
            var stream = large(codec);
            var expected = run(stream, 1, 0);
            for (var threads : new int[]{1, 4}) {
                var counted = run(stream, threads, 0);
                assertEquals(expected.outputs(), counted.outputs());
                var points = points(counted.checks());
                for (var index = 0; index < points.length; index += Math.max(1, points.length / 40)) {
                    var actual = run(stream, threads, points[index]);
                    assertTrue(actual.interrupts() <= 1, codec + " interrupted at check " + points[index]);
                    if (threads == 1) {
                        assertEquals(1, actual.interrupts(), codec + " interrupted at check " + points[index]);
                    }
                    assertEquals(expected.outputs(), actual.outputs(),
                            codec + " on " + threads + " threads interrupted at check " + points[index]);
                }
            }
        }

        private static void drain(VideoDecoder decoder, List<Long> outputs, TimedInterrupts calls) throws Exception {
            for (var frame = calls.call(decoder::poll); frame != null; frame = calls.call(decoder::poll)) {
                outputs.add(checksum(frame.picture()) * 31 + frame.pts());
            }
        }

        private static List<Long> timed(Streams.Encoded stream, int threads, TimedInterrupts calls) throws Exception {
            var outputs = new ArrayList<Long>();
            try (var decoder = VideoDecoders.create((VideoTrack) stream.track(),
                    VideoDecoderOptions.builder().threads(threads).build())) {
                for (var packet : stream.packets()) {
                    calls.call(() -> {
                        decoder.decode(packet);
                        return null;
                    });
                    drain(decoder, outputs, calls);
                }
                calls.call(() -> {
                    decoder.finish();
                    return null;
                });
                drain(decoder, outputs, calls);
            }
            TimedInterrupts.assertIdle(stream.track().codec() + " after close()");
            return outputs;
        }

        private static void timed(Codec codec, Streams.Encoded stream, boolean answers)
                throws Exception {
            for (var threads : new int[]{1, 4}) {
                var calls = new TimedInterrupts(codec + " decoder, " + threads + " threads", 40 + threads, 30, threads > 1);
                var expected = timed(stream, threads, calls.measure());
                // with several threads a call often finds its picture decoded, and answers nothing
                var answer = answers && threads == 1;
                for (var round = 0; round < (answer && calls.answered() == 0 ? 60 : 3); round++) {
                    assertEquals(expected, timed(stream, threads, calls.interrupt()), codec + " on " + threads
                            + " threads");
                }
                assertTrue(!answer || calls.answered() > 0, codec + " never answered");
                calls.report();
            }
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.smalt.property.DecoderPullContractTest#videoCodecs")
        @DisplayName("a call answers the interrupt of another thread")
        void anotherThread(Codec codec) throws Exception {
            // the pictures of the catalog are small, and some decoders are done with a packet before an interrupt lands
            timed(codec, Catalog.stream(codec), false);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("largeCodecs")
        @DisplayName("a call answers the interrupt of another thread on a stream of larger pictures")
        void anotherThreadLarge(Codec codec) throws Exception {
            timed(codec, large(codec), true);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.smalt.property.DecoderPullContractTest#videoCodecs")
        @DisplayName("a call on an interrupted thread throws at its start and clears the status")
        void interruptedThread(Codec codec) throws Exception {
            var stream = Catalog.stream(codec);
            try (var decoder = VideoDecoders.create((VideoTrack) stream.track())) {
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, () -> decoder.decode(stream.packets().getFirst()));
                assertFalse(Thread.currentThread().isInterrupted());
                decoder.decode(stream.packets().getFirst());
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, decoder::poll);
                assertFalse(Thread.currentThread().isInterrupted());
                VideoFrame frame = decoder.poll();
                while (frame != null) {
                    frame = decoder.poll();
                }
            }
        }
    }

    @Nested
    @DisplayName("audio")
    class Audio {
        private static long checksum(AudioBuffer block) {
            var crc = new CRC32();
            for (var plane : block.planes()) {
                for (var index = 0; index < block.frames(); index++) {
                    var bits = Float.floatToRawIntBits(plane[index]);
                    for (var shift = 0; shift < 32; shift += 8) {
                        crc.update(bits >> shift);
                    }
                }
            }
            return crc.getValue();
        }

        private static void poll(AudioDecoder decoder, List<Long> outputs, int[] interrupts) throws Exception {
            for (var block = retry(interrupts, decoder::poll); block != null; block = retry(interrupts, decoder::poll)) {
                outputs.add(checksum(block));
            }
        }

        private static Run run(Codec codec, int point) throws Exception {
            var stream = Catalog.stream(codec);
            var outputs = new ArrayList<Long>();
            var interrupts = new int[1];
            int left;
            try (var decoder = AudioDecoders.create((AudioTrack) stream.track())) {
                ParallelBands.interruptAt(point == 0 ? Integer.MAX_VALUE : point);
                try {
                    var index = 0;
                    for (var packet : stream.packets()) {
                        if (decoder.supportsConcealment() && index++ == 3) {
                            retry(interrupts, () -> decoder.conceal(960));
                            poll(decoder, outputs, interrupts);
                        }
                        retry(interrupts, () -> {
                            decoder.decode(packet);
                            return null;
                        });
                        poll(decoder, outputs, interrupts);
                    }
                    retry(interrupts, () -> {
                        decoder.finish();
                        return null;
                    });
                    poll(decoder, outputs, interrupts);
                } finally {
                    left = ParallelBands.disarm();
                }
            }
            return new Run(outputs, point == 0 ? Integer.MAX_VALUE - left : 0, interrupts[0]);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.smalt.property.DecoderPullContractTest#audioCodecs")
        @DisplayName("an interrupted call has no effect")
        void interrupted(Codec codec) throws Exception {
            var expected = run(codec, 0);
            assertEquals(0, expected.interrupts());
            assertTrue(expected.checks() >= 2 * Catalog.stream(codec).packets().size(),
                    codec + " checks at the start of every call: " + expected.checks());
            for (var point : points(expected.checks())) {
                var actual = run(codec, point);
                assertEquals(1, actual.interrupts(), codec + " interrupted at check " + point);
                assertEquals(expected.outputs(), actual.outputs(), codec + " interrupted at check " + point);
            }
        }

        private static List<Long> timed(Codec codec, TimedInterrupts calls) throws Exception {
            var stream = Catalog.stream(codec);
            var outputs = new ArrayList<Long>();
            try (var decoder = AudioDecoders.create((AudioTrack) stream.track())) {
                for (var packet : stream.packets()) {
                    calls.call(() -> {
                        decoder.decode(packet);
                        return null;
                    });
                    for (var block = calls.call(decoder::poll); block != null; block = calls.call(decoder::poll)) {
                        outputs.add(checksum(block));
                    }
                }
                calls.call(() -> {
                    decoder.finish();
                    return null;
                });
                for (var block = calls.call(decoder::poll); block != null; block = calls.call(decoder::poll)) {
                    outputs.add(checksum(block));
                }
            }
            return outputs;
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.smalt.property.DecoderPullContractTest#audioCodecs")
        @DisplayName("a call answers the interrupt of another thread")
        void anotherThread(Codec codec) throws Exception {
            var calls = new TimedInterrupts(codec + " decoder", 43, 30, false);
            var expected = timed(codec, calls.measure());
            for (var round = 0; round < 3; round++) {
                assertEquals(expected, timed(codec, calls.interrupt()), codec.toString());
            }
            calls.report();
        }
    }
}
