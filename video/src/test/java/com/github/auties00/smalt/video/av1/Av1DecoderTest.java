package com.github.auties00.smalt.video.av1;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaSiting;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ContentLightLevel;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.vp9.internal.Vp9TestVideo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the {@link Av1Decoder} contracts that do not depend on conformance streams: the color
 * description of its pictures and the handling of an exception thrown by the consumer.
 */
@DisplayName("Av1Decoder")
class Av1DecoderTest {
    private static final ContentLightLevel LIGHT_LEVEL = new ContentLightLevel(1000, 400);

    @Nested
    @DisplayName("color description")
    class Color {
        @Test
        @DisplayName("without a track description, the stream's high-dynamic-range metadata is reported")
        void signaled() throws Exception {
            var color = decodeColor(Optional.empty());
            assertEquals(Optional.of(LIGHT_LEVEL), color.contentLightLevel());
            assertEquals(ColorInfo.BT601_LIMITED.matrix(), color.matrix());
        }

        @Test
        @DisplayName("a track description wins but keeps the stream's metadata it leaves unspecified")
        void trackDeclared() throws Exception {
            var declared = ColorInfo.BT709_LIMITED;
            var color = decodeColor(Optional.of(declared));
            assertEquals(declared.matrix(), color.matrix());
            assertEquals(declared.primaries(), color.primaries());
            assertEquals(declared.transfer(), color.transfer());
            assertEquals(declared.range(), color.range());
            assertEquals(Optional.of(LIGHT_LEVEL), color.contentLightLevel());
        }

        @Test
        @DisplayName("metadata and siting the track declares are kept")
        void trackMetadataWins() throws Exception {
            var light = new ContentLightLevel(4000, 1000);
            var declared = ColorInfo.BT709_LIMITED.withContentLightLevel(light).withChromaSiting(ChromaSiting.CENTER);
            var color = decodeColor(Optional.of(declared));
            assertEquals(Optional.of(light), color.contentLightLevel());
            assertEquals(ChromaSiting.CENTER, color.chromaSiting());
        }

        private static ColorInfo decodeColor(Optional<ColorInfo> declared) throws Exception {
            var packet = withLightLevel(encode(1).getFirst());
            var colors = new ArrayList<ColorInfo>();
            try (var decoder = new Av1Decoder(track(declared))) {
                Codecs.decode(decoder, packet, frame -> colors.add(((YuvPicture) frame.picture()).color()));
            }
            assertEquals(1, colors.size());
            return colors.getFirst();
        }

        /**
         * Returns a packet with a {@code METADATA_TYPE_HDR_CLL} metadata OBU after its temporal
         * delimiter.
         */
        private static Packet withLightLevel(Packet packet) {
            var data = packet.data();
            assertEquals(0x12, data[0]);
            assertEquals(0x00, data[1]);
            // OBU_METADATA with a size field, 6 payload bytes: type 1, max_cll 1000, max_fall 400, trailing bits.
            var metadata = new byte[]{0x2A, 6, 1, 0x03, (byte) 0xE8, 0x01, (byte) 0x90, (byte) 0x80};
            var result = new byte[data.length + metadata.length];
            System.arraycopy(data, 0, result, 0, 2);
            System.arraycopy(metadata, 0, result, 2, metadata.length);
            System.arraycopy(data, 2, result, 2 + metadata.length, data.length - 2);
            return packet.withData(result);
        }
    }

    @Nested
    @DisplayName("corrupt packets")
    class Corrupt {
        @ParameterizedTest(name = "at a frame delay of {0}")
        @ValueSource(ints = {1, 4})
        @DisplayName("fail one poll and keep the frames of the packets before them")
        void framesSurvive(int delay) throws Exception {
            var packets = encode(3);
            var last = packets.get(2);
            packets.set(2, last.withData(Arrays.copyOf(last.data(), last.data().length / 2)));
            var frames = new ArrayList<Long>();
            var failures = 0;
            var options = Av1DecoderOptions.builder().maxFrameDelay(delay).build();
            try (var decoder = new Av1Decoder(track(Optional.empty()), options)) {
                for (var step = 0; step <= packets.size(); step++) {
                    if (step < packets.size()) {
                        decoder.decode(packets.get(step));
                    } else {
                        decoder.finish();
                    }
                    try {
                        for (var frame = decoder.poll(); frame != null; frame = decoder.poll()) {
                            frames.add(frame.pts());
                        }
                    } catch (MediaException.Malformed expected) {
                        failures++;
                        assertNull(decoder.poll());
                    }
                }
            }
            assertEquals(List.of(0L, 3000L), frames);
            assertEquals(1, failures);
        }
    }

    @Nested
    @DisplayName("interrupts")
    class Interrupts {
        @Test
        @DisplayName("an interrupted call has no effect, also with frames in flight: retried, it decodes the same frames")
        void framesInFlightResume() throws Exception {
            var packets = encode(16, 320, 240);
            var options = Av1DecoderOptions.builder().maxFrameDelay(4).build();
            var expected = decodeAll(packets, options, 0);
            assertEquals(16, expected.frames().size());
            var counted = decodeAll(packets, options, Integer.MAX_VALUE);
            assertEquals(expected.frames(), counted.frames());
            var checks = Integer.MAX_VALUE - counted.left();
            assertTrue(checks > 2 * packets.size(), "checks at every OBU and task: " + checks);
            for (var point = 1; point < checks; point += Math.max(1, checks / 50)) {
                var run = decodeAll(packets, options, point);
                assertEquals(expected.frames(), run.frames(), "interrupted at check " + point);
            }
            Thread.currentThread().interrupt();
            try (var decoder = new Av1Decoder(track(Optional.empty(), 320, 240), options)) {
                assertThrows(InterruptedException.class, () -> decoder.decode(packets.getFirst()));
                assertFalse(Thread.currentThread().isInterrupted());
            }
        }

        @ParameterizedTest(name = "frame delay {0}")
        @ValueSource(ints = {1, 4})
        @DisplayName("the frames of a configuration are decoded with the first packet, for reference only")
        void codedConfiguration(int delay) throws Exception {
            var packets = encode(8, 320, 240);
            var options = Av1DecoderOptions.builder().maxFrameDelay(delay).build();
            var rest = packets.subList(2, packets.size());
            var config = configured(packets.get(0).data(), packets.get(1).data());
            var expected = decodeAll(packets, options, 0).frames();
            var counted = decodeAll(config, rest, options, Integer.MAX_VALUE);
            assertEquals(expected.subList(2, expected.size()), counted.frames());
            var checks = Integer.MAX_VALUE - counted.left();
            for (var point = 1; point < checks; point += Math.max(1, checks / 50)) {
                assertEquals(counted.frames(), decodeAll(config, rest, options, point).frames(),
                        "interrupted at check " + point);
            }
        }

        @Test
        @DisplayName("construction answers no interrupt, reports a corrupt sequence header and leaves corrupt frames to"
                + " a poll")
        void configuration() throws Exception {
            var packets = encode(2, 320, 240);
            // a tile group without a frame header
            var tiles = new byte[]{0x22, 1, 0};
            Thread.currentThread().interrupt();
            try (var decoder = new Av1Decoder(configured(tiles))) {
                assertTrue(Thread.interrupted(), "the interrupt status is kept");
                decoder.decode(packets.getFirst());
                assertThrows(MediaException.Malformed.class, decoder::poll);
                assertNull(decoder.poll());
                decoder.decode(packets.getFirst());
                assertEquals(0, decoder.poll().pts());
            }
            assertThrows(MediaException.Malformed.class,
                    () -> new Av1Decoder(configured(new byte[]{0x0A, 1, (byte) 0xFF}, packets.getFirst().data())).close());
        }

        private static VideoTrack configured(byte[]... obus) {
            var config = new ByteArrayOutputStream();
            config.writeBytes(new byte[]{(byte) 0x81, 0, 0, 0});
            for (var obu : obus) {
                config.writeBytes(obu);
            }
            return track(Optional.empty(), 320, 240).toBuilder().codecConfig(config.toByteArray()).build();
        }

        /**
         * The frames of a run and the unit checks left of the count it was armed with.
         */
        private record Run(List<String> frames, int left) {
        }

        /**
         * Decodes packets, the calling thread armed to be interrupted at its {@code point}-th unit check (never when
         * 0), calling each interrupted call again.
         */
        private static Run decodeAll(List<Packet> packets, Av1DecoderOptions options, int point) throws Exception {
            return decodeAll(track(Optional.empty(), 320, 240), packets, options, point);
        }

        private static Run decodeAll(VideoTrack track, List<Packet> packets, Av1DecoderOptions options, int point)
                throws Exception {
            var frames = new ArrayList<String>();
            int left;
            try (var decoder = new Av1Decoder(track, options)) {
                ParallelBands.interruptAt(point == 0 ? Integer.MAX_VALUE : point);
                try {
                    for (var step = 0; step <= packets.size(); step++) {
                        while (true) {
                            try {
                                if (step < packets.size()) {
                                    decoder.decode(packets.get(step));
                                } else {
                                    decoder.finish();
                                }
                                break;
                            } catch (InterruptedException interrupted) {
                                assertFalse(Thread.currentThread().isInterrupted());
                            }
                        }
                        while (true) {
                            VideoFrame frame;
                            try {
                                frame = decoder.poll();
                            } catch (InterruptedException interrupted) {
                                assertFalse(Thread.currentThread().isInterrupted());
                                continue;
                            }
                            if (frame == null) {
                                break;
                            }
                            frames.add(frame.pts() + ":" + Av1Streams.md5(frame.picture()));
                        }
                    }
                } finally {
                    left = ParallelBands.disarm();
                }
            }
            return new Run(frames, left);
        }
    }

    private static List<Packet> encode(int frames) throws Exception {
        return encode(frames, 64, 48);
    }

    private static List<Packet> encode(int frames, int width, int height) throws Exception {
        var packets = new ArrayList<Packet>();
        var pictures = Vp9TestVideo.synthesize(width, height, frames);
        try (var encoder = new Av1Encoder(width, height, Av1EncoderOptions.forRealtime().toBuilder()
                .dropFrames(false).build())) {
            for (var i = 0; i < frames; i++) {
                Codecs.encode(encoder, new VideoFrame(pictures.get(i), i * 3000L, 3000, false), packets::add);
            }
        }
        assertEquals(frames, packets.size());
        return packets;
    }

    private static VideoTrack track(Optional<ColorInfo> color) {
        return track(color, 64, 48);
    }

    private static VideoTrack track(Optional<ColorInfo> color, int width, int height) {
        var builder = VideoTrack.builder().id(1).codec(Codec.AV1).timeBase(new Rational(1, 90_000)).width(width)
                .height(height);
        color.ifPresent(builder::color);
        return builder.build();
    }
}
