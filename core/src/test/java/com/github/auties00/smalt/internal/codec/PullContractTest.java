package com.github.auties00.smalt.internal.codec;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.pcm.PcmDecoder;
import com.github.auties00.smalt.audio.pcm.PcmEncoder;
import com.github.auties00.smalt.audio.pcm.PcmEncoderOptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.ScriptedVideoDecoder;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.FrameSideData;
import com.github.auties00.smalt.video.RawPixelFormat;
import com.github.auties00.smalt.video.RawVideoDecoder;
import com.github.auties00.smalt.video.RawVideoEncoder;
import com.github.auties00.smalt.video.RawVideoFormat;
import com.github.auties00.smalt.video.VideoFrame;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the decode and poll contract of the codec interfaces on core's own codecs: when output counts as drained, how
 * long a block stays due, and what a failure leaves behind.
 */
@DisplayName("codec decode and poll contract")
class PullContractTest {
    private static final int RATE = 8000;

    private static PcmDecoder pcm() throws MediaException {
        return new PcmDecoder(AudioTrack.builder().id(0).codec(Codec.PCM_S16LE).timeBase(Rational.timeBaseOf(RATE))
                .sampleRate(RATE).layout(ChannelLayout.MONO).build());
    }

    private static Packet packet(long pts, byte... data) {
        return new Packet(0, data, pts, pts, 1, true);
    }

    @Nested
    @DisplayName("an audio decoder")
    class Audio {
        @Test
        @DisplayName("returns null before the first packet and after the last block, as often as it is polled")
        void drained() throws MediaException, InterruptedException {
            var decoder = pcm();
            assertNull(decoder.poll());
            decoder.decode(packet(0, (byte) 0, (byte) 64));
            assertEquals(0.5f, decoder.poll().plane(0)[0]);
            assertNull(decoder.poll());
            assertNull(decoder.poll());
            assertNull(decoder.pollIntegers());
            assertNull(decoder.pollDoubles());
        }

        @Test
        @DisplayName("rejects the next call until a poll returned null, and stays usable")
        void undrained() throws MediaException, InterruptedException {
            var decoder = pcm();
            decoder.decode(packet(0, (byte) 0, (byte) 64));
            assertThrows(IllegalStateException.class, () -> decoder.decode(packet(1, (byte) 0, (byte) 32)));
            assertNotNull(decoder.poll());
            assertThrows(IllegalStateException.class, () -> decoder.decode(packet(1, (byte) 0, (byte) 32)));
            assertThrows(IllegalStateException.class, () -> decoder.conceal(8));
            assertThrows(IllegalStateException.class, decoder::finish);
            assertNull(decoder.poll());
            decoder.decode(packet(1, (byte) 0, (byte) 32));
            assertEquals(0.25f, decoder.poll().plane(0)[0]);
            assertNull(decoder.poll());
            decoder.finish();
            assertNull(decoder.poll());
        }

        @Test
        @DisplayName("holds a packet without a block to the same rule")
        void emptyPacket() throws MediaException, InterruptedException {
            var decoder = pcm();
            decoder.decode(packet(0, (byte) 1));
            assertThrows(IllegalStateException.class, () -> decoder.decode(packet(1, (byte) 0, (byte) 32)));
            assertNull(decoder.poll());
            decoder.decode(packet(1, (byte) 0, (byte) 32));
            assertNotNull(decoder.poll());
        }

        @Test
        @DisplayName("produces a concealed span block by block, as floats only")
        void concealment() throws MediaException, InterruptedException {
            var decoder = pcm();
            assertEquals(400, decoder.conceal(400));
            assertThrows(IllegalStateException.class, decoder::pollIntegers);
            assertThrows(IllegalStateException.class, decoder::pollDoubles);
            var frames = 0;
            var blocks = 0;
            for (var block = decoder.poll(); block != null; block = decoder.poll()) {
                frames += block.frames();
                blocks++;
            }
            assertEquals(400, frames);
            assertEquals(3, blocks);
            decoder.decode(packet(0, (byte) 0, (byte) 64));
            assertEquals(16384, decoder.pollIntegers().plane(0)[0]);
        }

        @Test
        @DisplayName("recycles one block and allocates nothing per packet")
        void allocation() throws Exception {
            var threads = ManagementFactory.getThreadMXBean();
            var allocated = Class.forName("com.sun.management.ThreadMXBean").getMethod("getCurrentThreadAllocatedBytes");
            var decoder = pcm();
            var packet = new Packet(0, new byte[320], 0, 0, 160, true);
            decoder.decode(packet);
            var block = decoder.poll();
            assertNull(decoder.poll());
            for (var index = 0; index < 100; index++) {
                decodeOnce(decoder, packet, block);
            }
            allocated.invoke(threads);
            var start = (long) allocated.invoke(threads);
            for (var index = 0; index < 10_000; index++) {
                decodeOnce(decoder, packet, block);
            }
            var bytes = (long) allocated.invoke(threads) - start;
            assertTrue(bytes < 10_000, bytes + " bytes for 10000 packets");
        }

        private static void decodeOnce(PcmDecoder decoder, Packet packet, AudioBuffer expected) throws MediaException, InterruptedException {
            decoder.decode(packet);
            if (decoder.poll() != expected || decoder.poll() != null) {
                throw new AssertionError("expected one recycled block");
            }
        }
    }

    @Nested
    @DisplayName("a video decoder")
    class Video {
        private static RawVideoDecoder raw() throws MediaException {
            return new RawVideoDecoder(VideoTrack.builder().id(0).codec(Codec.RAW_VIDEO).timeBase(new Rational(1, 25))
                    .width(2).height(2).codecConfig(RawVideoFormat.of(RawPixelFormat.GRAY).toCodecConfig()).build());
        }

        @Test
        @DisplayName("recycles one picture, rejects a packet before the last one is drained and skips a corrupt one")
        void rawVideo() throws MediaException, InterruptedException {
            var decoder = raw();
            assertNull(decoder.poll());
            assertThrows(MediaException.Malformed.class, () -> decoder.decode(packet(0, (byte) 1)));
            assertNull(decoder.poll());
            decoder.decode(packet(1, (byte) 1, (byte) 2, (byte) 3, (byte) 4));
            var first = decoder.poll();
            assertEquals(1, first.pts());
            assertFalse(first.damaged());
            assertThrows(IllegalStateException.class, () -> decoder.decode(packet(2, new byte[4])));
            assertThrows(IllegalStateException.class, decoder::finish);
            assertNull(decoder.poll());
            decoder.decode(packet(2, (byte) 5, (byte) 6, (byte) 7, (byte) 8));
            var second = decoder.poll();
            assertSame(first.picture(), second.picture());
            assertEquals(5, ((YuvPicture) second.picture()).y()[0]);
        }

        @Test
        @DisplayName("with alpha keeps a frame's alpha plane until the next call, and its failures after its frames")
        void alpha() throws Exception {
            var color = new ScriptedVideoDecoder() {
                @Override
                protected void script(Packet packet, Consumer<VideoFrame> output) throws MediaException {
                    for (var index = 0; index < packet.data().length; index++) {
                        output.accept(new VideoFrame(YuvPicture.allocate(2, 2, ChromaFormat.YUV420, false,
                                ColorInfo.BT601_LIMITED), packet.pts() + index, 1, true, FrameSideData.NONE, index == 1));
                    }
                    throw new MediaException.Malformed("the rest of the packet is corrupt");
                }
            };
            var decoder = new AlphaVideoDecoder(color, raw());
            decoder.decode(packet(0, (byte) 0, (byte) 0));
            assertFalse(decoder.poll().damaged());
            var last = decoder.poll();
            assertEquals(1, last.pts());
            assertTrue(last.damaged(), "damage passes through");
            assertTrue(last.picture().hasAlpha());
            assertThrows(IllegalStateException.class, () -> decoder.decode(packet(2, (byte) 0)));
            assertThrows(MediaException.Malformed.class, decoder::poll);
            assertNull(decoder.poll());
            decoder.decode(packet(2, (byte) 0));
            assertEquals(2, decoder.poll().pts());
        }
    }

    @Nested
    @DisplayName("an encoder")
    class Encoders {
        @Test
        @DisplayName("queues the packets not polled yet, in order, and leaves them to the caller")
        void audioQueue() throws InterruptedException {
            var encoder = new PcmEncoder(PcmEncoderOptions.of(Codec.PCM_S16LE, RATE, ChannelLayout.MONO).toBuilder()
                    .framesPerPacket(2).build());
            assertNull(encoder.poll());
            var input = new AudioBuffer(ChannelLayout.MONO, RATE, new float[][]{{0.5f, 0.25f, -0.5f, 0, 0.125f}}, 5);
            encoder.encode(input);
            encoder.finish();
            var first = encoder.poll();
            var second = encoder.poll();
            var last = encoder.poll();
            assertNull(encoder.poll());
            assertArrayEquals(new byte[]{0, 64, 0, 32}, first.data());
            assertArrayEquals(new byte[]{0, -64, 0, 0}, second.data());
            assertArrayEquals(new byte[]{0, 16}, last.data());
            assertEquals(4, last.pts());
            encoder.encode(input);
            assertEquals(5, encoder.poll().pts());
            assertArrayEquals(new byte[]{0, 64, 0, 32}, first.data());
        }

        @Test
        @DisplayName("of raw video codes one packet per frame, whenever it is polled")
        void videoQueue() throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
            var encoder = new RawVideoEncoder(RawVideoFormat.of(RawPixelFormat.GRAY), 2, 2, new Rational(25, 1), null);
            for (var index = 0; index < 3; index++) {
                var picture = YuvPicture.allocate(2, 2, ChromaFormat.MONOCHROME, false, ColorInfo.JPEG);
                picture.y()[0] = (byte) index;
                encoder.encode(new VideoFrame(picture, index, 1, true));
            }
            encoder.finish();
            for (var index = 0; index < 3; index++) {
                var packet = encoder.poll();
                assertEquals(index, packet.pts());
                assertEquals(index, packet.data()[0]);
            }
            assertNull(encoder.poll());
        }
    }
}
