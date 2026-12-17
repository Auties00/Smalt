package com.github.auties00.smalt.video.h264;

import com.github.auties00.smalt.exception.MediaException;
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
import com.github.auties00.smalt.video.VideoDecoder;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.h264.encoder.H264Encoder;
import com.github.auties00.smalt.video.h264.encoder.H264EncoderOptions;
import com.github.auties00.smalt.video.h264.encoder.H264PacketFormat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Interrupts the H.264 decoder inside its pictures, at every macroblock row of a slice the calling thread decodes and
 * at every picture in flight it waits for, and checks that each interrupted call had no effect: called again, the
 * decoder outputs the frames of an uninterrupted decode, bit for bit.
 */
@DisplayName("H.264 decoder interrupted inside a picture")
class H264InterruptTest {
    private static final int WIDTH = 640;

    private static final int HEIGHT = 480;

    private static final int FRAMES = 6;

    private static final Rational FRAME = new Rational(1, 25);

    private static Stream cached;

    private record Stream(VideoTrack track, List<Packet> packets) {
    }

    private record Run(List<Long> outputs, int checks, int interrupts) {
    }

    @AfterEach
    void disarm() {
        ParallelBands.disarm();
        Thread.interrupted();
    }

    @ParameterizedTest(name = "{0} threads")
    @ValueSource(ints = {1, 4})
    @DisplayName("an interrupt at any unit of work has no effect")
    void everyUnit(int threads) throws Exception {
        if (threads > 1) {
            Skip.unless(ParallelBands.enabled(), "env:threads", "picture jobs need helper threads");
        }
        var stream = stream(WIDTH, HEIGHT, FRAMES);
        var expected = run(stream, 1, 0);
        assertEquals(FRAMES, expected.outputs().size());
        var counted = run(stream, threads, 0);
        assertEquals(expected.outputs(), counted.outputs());
        if (threads == 1) {
            // one check at every macroblock row of every picture, besides the checks of the calls and NAL units
            assertTrue(counted.checks() > FRAMES * (HEIGHT / 16), "checks at every macroblock row: "
                    + counted.checks());
        }
        var step = Math.max(1, counted.checks() / 80);
        for (var point = 1; point <= counted.checks(); point += step) {
            var actual = run(stream, threads, point);
            if (threads == 1) {
                assertEquals(1, actual.interrupts(), "interrupted at check " + point);
            } else {
                assertTrue(actual.interrupts() <= 1, "interrupted at check " + point);
            }
            assertEquals(expected.outputs(), actual.outputs(), "on " + threads + " threads interrupted at check "
                    + point);
        }
    }

    @ParameterizedTest(name = "{0} threads")
    @ValueSource(ints = {1, 4})
    @DisplayName("an interrupt from another thread stops a call within a unit of work, and the retry is exact")
    void otherThread(int threads) throws Exception {
        if (threads > 1) {
            Skip.unless(ParallelBands.enabled(), "env:threads", "picture jobs need helper threads");
        }
        var stream = stream(1920, 1088, 3);
        var expected = run(stream, 1, 0);
        var interruptedAt = new AtomicLong();
        var slowest = new AtomicLong();
        var interrupts = 0;
        for (var attempt = 0; attempt < 12; attempt++) {
            var outputs = new ArrayList<Long>();
            var caught = new int[1];
            var worker = Thread.ofPlatform().start(() -> {
                try (var decoder = new H264Decoder(stream.track(), H264DecoderOptions.builder().threads(threads)
                        .build())) {
                    decodeAll(decoder, stream.packets(), outputs, caught, () -> slowest.accumulateAndGet(
                            System.nanoTime() - interruptedAt.get(), Math::max));
                } catch (Exception exception) {
                    throw new AssertionError(exception);
                }
            });
            Thread.sleep(attempt * 7L);
            interruptedAt.set(System.nanoTime());
            worker.interrupt();
            worker.join();
            assertEquals(expected.outputs(), outputs, "interrupted after " + attempt * 7 + " ms");
            interrupts += caught[0];
        }
        assertTrue(interrupts > 0, "no call was interrupted");
        // a macroblock row of a 1080p picture takes well under a millisecond; the bound leaves room for a busy host
        assertTrue(slowest.get() < 500_000_000L, "an interrupted call took " + slowest.get() / 1_000_000
                + " ms to stop");
    }

    @ParameterizedTest(name = "{0} threads")
    @ValueSource(ints = {1, 4})
    @DisplayName("an interrupt while a change of picture format waits for the pictures in flight has no effect")
    void formatChange(int threads) throws Exception {
        if (threads > 1) {
            Skip.unless(ParallelBands.enabled(), "env:threads", "picture jobs need helper threads");
        }
        everySampledUnit(formatChangeStream(), 2 * FRAMES, threads);
    }

    @ParameterizedTest(name = "{0} threads")
    @ValueSource(ints = {1, 4})
    @DisplayName("an interrupt while a gap in frame_num waits for the frame that stands in has no effect")
    void frameGap(int threads) throws Exception {
        if (threads > 1) {
            Skip.unless(ParallelBands.enabled(), "env:threads", "picture jobs need helper threads");
        }
        var whole = stream(WIDTH, HEIGHT, FRAMES);
        var packets = new ArrayList<>(whole.packets());
        packets.remove(FRAMES - 2);
        packets.remove(2);
        everySampledUnit(new Stream(whole.track(), packets), FRAMES - 2, threads);
    }

    /**
     * Interrupts the decode of a stream at unit checks spread over it, and requires the frames of an uninterrupted
     * decode on one thread.
     */
    private static void everySampledUnit(Stream stream, int frames, int threads) throws Exception {
        var expected = run(stream, 1, 0);
        assertEquals(frames, expected.outputs().size());
        var counted = run(stream, threads, 0);
        assertEquals(expected.outputs(), counted.outputs());
        var step = Math.max(1, counted.checks() / 60);
        for (var point = 1; point <= counted.checks(); point += step) {
            var actual = run(stream, threads, point);
            assertTrue(actual.interrupts() <= 1, "interrupted at check " + point);
            assertEquals(expected.outputs(), actual.outputs(), "on " + threads + " threads interrupted at check "
                    + point);
        }
    }

    @ParameterizedTest(name = "{0} threads")
    @ValueSource(ints = {1, 4})
    @DisplayName("the pictures of a configuration are decoded with the first packet, and an interrupt has no effect")
    void codedConfiguration(int threads) throws Exception {
        if (threads > 1) {
            Skip.unless(ParallelBands.enabled(), "env:threads", "picture jobs need helper threads");
        }
        var stream = formatChangeStream();
        var coded = new ByteArrayOutputStream();
        coded.write(stream.packets().get(0).data());
        coded.write(stream.packets().get(1).data());
        var rest = stream.packets().subList(2, stream.packets().size());
        var configured = new Stream(stream.track().toBuilder().codecConfig(coded.toByteArray()).build(), rest);
        // the configuration is decoded as a packet without a timestamp would be
        var packets = new ArrayList<Packet>();
        packets.add(new Packet(1, coded.toByteArray(), Packet.NO_TIMESTAMP, Packet.NO_TIMESTAMP, 0, true));
        packets.addAll(rest);
        assertEquals(run(new Stream(stream.track(), packets), 1, 0).outputs(), run(configured, threads, 0).outputs());
        everySampledUnit(configured, 2 * FRAMES, threads);
    }

    @Test
    @DisplayName("construction answers no interrupt, reports corrupt parameter sets and leaves corrupt pictures to a poll")
    void configuration() throws Exception {
        var packet = formatChangeStream().packets().getFirst();
        var slice = new byte[]{0, 0, 1, 0x65, (byte) 0x80};
        var set = new byte[]{0, 0, 1, 0x67, 0};
        Thread.currentThread().interrupt();
        try (var decoder = new H264Decoder(annexB(packet.data(), slice, packet.data()))) {
            assertTrue(Thread.interrupted(), "the interrupt status is kept");
            decoder.decode(packet);
            assertThrows(MediaException.Malformed.class, () -> {
                while (decoder.poll() != null) {
                    // the frames due before the failure
                }
            });
            decoder.decode(packet);
            assertNotNull(decoder.poll());
        }
        assertThrows(MediaException.Malformed.class, () -> new H264Decoder(annexB(set, packet.data())).close());
    }

    private static VideoTrack annexB(byte[]... parts) {
        var config = new ByteArrayOutputStream();
        for (var part : parts) {
            config.writeBytes(part);
        }
        return VideoTrack.builder().id(1).codec(Codec.H264).timeBase(FRAME).width(WIDTH).height(HEIGHT)
                .codecConfig(config.toByteArray()).build();
    }

    @Test
    @DisplayName("an interrupted end of the stream resumes")
    void interruptedEnd() throws Exception {
        Skip.unless(ParallelBands.enabled(), "env:threads", "picture jobs need helper threads");
        var stream = stream(WIDTH, HEIGHT, FRAMES);
        var expected = run(stream, 1, 0);
        try (var decoder = new H264Decoder(stream.track(), H264DecoderOptions.builder().threads(4).build())) {
            var outputs = new ArrayList<Long>();
            for (var packet : stream.packets()) {
                decoder.decode(packet);
                poll(decoder, outputs, new int[1]);
            }
            decoder.finish();
            var interrupts = 0;
            for (var point = 1; ; point++) {
                ParallelBands.interruptAt(point);
                try {
                    var frame = decoder.poll();
                    ParallelBands.disarm();
                    if (frame == null) {
                        break;
                    }
                    outputs.add(checksum(frame));
                } catch (InterruptedException interrupted) {
                    assertFalse(Thread.currentThread().isInterrupted());
                    interrupts++;
                }
            }
            assertEquals(expected.outputs(), outputs);
            assertTrue(interrupts > 0, "the end of the stream was never interrupted");
        }
    }

    private static void decodeAll(VideoDecoder decoder, List<Packet> packets, List<Long> outputs, int[] interrupts,
                                  Runnable stopped) throws Exception {
        for (var packet : packets) {
            retry(interrupts, stopped, () -> {
                decoder.decode(packet);
                return null;
            });
            for (var frame = retry(interrupts, stopped, decoder::poll); frame != null;
                 frame = retry(interrupts, stopped, decoder::poll)) {
                outputs.add(checksum(frame));
            }
        }
        retry(interrupts, stopped, () -> {
            decoder.finish();
            return null;
        });
        for (var frame = retry(interrupts, stopped, decoder::poll); frame != null;
             frame = retry(interrupts, stopped, decoder::poll)) {
            outputs.add(checksum(frame));
        }
    }

    private interface Call<T> {
        T call() throws Exception;
    }

    private static <T> T retry(int[] interrupts, Runnable stopped, Call<T> call) throws Exception {
        while (true) {
            try {
                return call.call();
            } catch (InterruptedException interrupted) {
                stopped.run();
                assertFalse(Thread.currentThread().isInterrupted(), "the interrupt status is clear after the throw");
                interrupts[0]++;
            }
        }
    }

    private static void poll(VideoDecoder decoder, List<Long> outputs, int[] interrupts) throws Exception {
        for (var frame = retry(interrupts, () -> { }, decoder::poll); frame != null;
             frame = retry(interrupts, () -> { }, decoder::poll)) {
            outputs.add(checksum(frame));
        }
    }

    /**
     * Decodes the stream, the calling thread armed to be interrupted at its {@code point}-th unit check, or counting
     * its checks when {@code point} is 0, calling each interrupted call again.
     */
    private static Run run(Stream stream, int threads, int point) throws Exception {
        var outputs = new ArrayList<Long>();
        var interrupts = new int[1];
        int left;
        try (var decoder = new H264Decoder(stream.track(), H264DecoderOptions.builder().threads(threads).build())) {
            ParallelBands.interruptAt(point == 0 ? Integer.MAX_VALUE : point);
            try {
                decodeAll(decoder, stream.packets(), outputs, interrupts, () -> { });
            } finally {
                left = ParallelBands.disarm();
            }
        }
        return new Run(outputs, point == 0 ? Integer.MAX_VALUE - left : 0, interrupts[0]);
    }

    private static long checksum(VideoFrame frame) {
        var crc = new CRC32();
        var picture = (YuvPicture) frame.picture();
        for (var row = 0; row < picture.height(); row++) {
            crc.update(picture.y(), row * picture.yStride(), picture.width());
        }
        for (var row = 0; row < picture.chromaHeight(); row++) {
            crc.update(picture.u(), row * picture.uvStride(), picture.chromaWidth());
            crc.update(picture.v(), row * picture.uvStride(), picture.chromaWidth());
        }
        return crc.getValue() * 31 + frame.pts();
    }

    private static synchronized Stream stream(int width, int height, int frames) throws Exception {
        if (width == WIDTH && cached != null) {
            return cached;
        }
        var packets = new ArrayList<Packet>();
        byte[] config;
        var options = H264EncoderOptions.builder().frameRate(new Rational(25, 1)).timeBase(FRAME).build();
        try (var encoder = new H264Encoder(width, height, options)) {
            for (var i = 0; i < frames; i++) {
                Codecs.encode(encoder, new VideoFrame(picture(width, height, i), i, 1, false), packets::add);
            }
            Codecs.finish(encoder, packets::add);
            config = encoder.codecConfig().orElse(null);
        }
        var track = VideoTrack.builder().id(1).codec(Codec.H264).timeBase(FRAME).width(width).height(height)
                .codecConfig(config).build();
        var built = new Stream(track, packets);
        if (width == WIDTH) {
            cached = built;
        }
        return built;
    }

    /**
     * Encodes an Annex B stream whose second half changes the picture size at an IDR picture, its parameter sets in
     * band, so that the decoder waits for every picture in flight before it reallocates its buffers.
     */
    private static Stream formatChangeStream() throws Exception {
        var packets = new ArrayList<Packet>();
        var options = H264EncoderOptions.builder().frameRate(new Rational(25, 1)).timeBase(FRAME)
                .packetFormat(H264PacketFormat.ANNEX_B).build();
        var sizes = new int[][]{{WIDTH, HEIGHT}, {WIDTH / 2 + 16, HEIGHT / 2}};
        for (var part = 0; part < sizes.length; part++) {
            var width = sizes[part][0];
            var height = sizes[part][1];
            var first = part * FRAMES;
            try (var encoder = new H264Encoder(width, height, options)) {
                var encoded = new ArrayList<Packet>();
                for (var i = 0; i < FRAMES; i++) {
                    Codecs.encode(encoder, new VideoFrame(picture(width, height, first + i), i, 1, false),
                            encoded::add);
                }
                Codecs.finish(encoder, encoded::add);
                for (var packet : encoded) {
                    packets.add(packet.withTiming(packet.pts() + first, packet.dts() + first, packet.duration()));
                }
            }
        }
        var track = VideoTrack.builder().id(1).codec(Codec.H264).timeBase(FRAME).width(WIDTH).height(HEIGHT)
                .build();
        return new Stream(track, packets);
    }

    private static YuvPicture picture(int width, int height, int index) {
        var picture = YuvPicture.allocate(width, height, ChromaFormat.YUV420, false, ColorInfo.BT601_LIMITED);
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                picture.y()[y * picture.yStride() + x] = (byte) ((x * 3 + y * 2 + index * 5) ^ (x * y >> 4));
            }
        }
        for (var y = 0; y < height / 2; y++) {
            for (var x = 0; x < width / 2; x++) {
                picture.u()[y * picture.uvStride() + x] = (byte) (128 + x - index);
                picture.v()[y * picture.uvStride() + x] = (byte) (128 - y + index);
            }
        }
        return picture;
    }
}
