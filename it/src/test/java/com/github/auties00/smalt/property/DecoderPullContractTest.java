package com.github.auties00.smalt.property;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioDecoder;
import com.github.auties00.smalt.audio.AudioDecoders;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoDecoder;
import com.github.auties00.smalt.video.VideoDecoderOptions;
import com.github.auties00.smalt.video.VideoDecoders;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Holds every registered decoder to the decode and poll contract: the drained rule, output that stays valid until the
 * next call although later pictures may already be decoding on other threads, and packets that are not read once their
 * output is drained.
 */
@DisplayName("decode and poll contract of the registered decoders")
class DecoderPullContractTest {
    static Stream<Codec> videoCodecs() throws Exception {
        var codecs = new java.util.ArrayList<Codec>();
        for (var codec : Catalog.smaltCodecs()) {
            if (Catalog.stream(codec).track() instanceof VideoTrack && VideoDecoders.isSupported(codec)) {
                codecs.add(codec);
            }
        }
        return codecs.stream();
    }

    static Stream<Codec> audioCodecs() throws Exception {
        var codecs = new java.util.ArrayList<Codec>();
        for (var codec : Catalog.smaltCodecs()) {
            if (Catalog.stream(codec).track() instanceof AudioTrack && AudioDecoders.isSupported(codec)) {
                codecs.add(codec);
            }
        }
        return codecs.stream();
    }

    /** A packet whose array the test may overwrite. */
    private static Packet copy(Packet packet) {
        return new Packet(packet.trackId(), packet.data().clone(), packet.pts(), packet.dts(), packet.duration(),
                packet.flags(), packet.sideData());
    }

    @Nested
    @DisplayName("video")
    class Video {
        private static VideoDecoder open(Codec codec, int threads) throws Exception {
            return VideoDecoders.create((VideoTrack) Catalog.stream(codec).track(),
                    VideoDecoderOptions.builder().threads(threads).build());
        }

        private static long checksum(Picture picture) {
            var crc = new CRC32();
            switch (picture) {
                case YuvPicture yuv -> {
                    rows(crc, yuv.y(), yuv.yStride(), yuv.width(), yuv.height());
                    if (yuv.chromaFormat().hasChroma()) {
                        rows(crc, yuv.u(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
                        rows(crc, yuv.v(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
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

        private static void poll(VideoDecoder decoder, List<Long> output, boolean hold) throws Exception {
            for (var frame = decoder.poll(); frame != null; frame = decoder.poll()) {
                var checksum = checksum(frame.picture());
                assertFalse(frame.damaged());
                if (hold) {
                    Thread.sleep(3);
                    assertEquals(checksum, checksum(frame.picture()), "the picture changed before the next call");
                }
                output.add(checksum);
            }
        }

        private static List<Long> decode(Codec codec, int threads, boolean hostile) throws Exception {
            var output = new ArrayList<Long>();
            try (var decoder = open(codec, threads)) {
                // twice, so that the second pass runs on recycled buffers
                for (var pass = 0; pass < 2; pass++) {
                    for (var packet : Catalog.stream(codec).packets()) {
                        var taken = hostile ? copy(packet) : packet;
                        decoder.decode(taken);
                        poll(decoder, output, hostile);
                        if (hostile) {
                            Arrays.fill(taken.data(), (byte) 0x55);
                        }
                    }
                }
                decoder.finish();
                poll(decoder, output, hostile);
            }
            return output;
        }

        @ParameterizedTest
        @MethodSource("com.github.auties00.smalt.property.DecoderPullContractTest#videoCodecs")
        @DisplayName("keeps each picture until the next call and no packet after its output")
        void lifetimes(Codec codec) throws Exception {
            var expected = decode(codec, 1, false);
            assertEquals(2 * Catalog.stream(codec).packets().size(), expected.size());
            assertEquals(expected, decode(codec, 1, true));
            assertEquals(expected, decode(codec, 4, true));
        }

        @ParameterizedTest
        @MethodSource("com.github.auties00.smalt.property.DecoderPullContractTest#videoCodecs")
        @DisplayName("takes a packet only once the output of the last one is drained")
        void drained(Codec codec) throws Exception {
            var packets = Catalog.stream(codec).packets();
            try (var decoder = open(codec, 1)) {
                assertNull(decoder.poll());
                decoder.decode(packets.getFirst());
                assertThrows(IllegalStateException.class, () -> decoder.decode(packets.get(1)));
                assertThrows(IllegalStateException.class, decoder::finish);
                var frames = 0;
                while (decoder.poll() != null) {
                    frames++;
                    assertThrows(IllegalStateException.class, () -> decoder.decode(packets.get(1)));
                }
                assertNull(decoder.poll());
                decoder.decode(packets.get(1));
                while (decoder.poll() != null) {
                    frames++;
                }
                decoder.finish();
                while (decoder.poll() != null) {
                    frames++;
                }
                assertEquals(2, frames);
            }
        }

        @ParameterizedTest
        @MethodSource("com.github.auties00.smalt.property.DecoderPullContractTest#videoCodecs")
        @DisplayName("ends the output of a corrupt packet with the poll that throws, and goes on")
        void corrupt(Codec codec) throws Exception {
            var packets = Catalog.stream(codec).packets();
            var expected = decode(codec, 1, false);
            try (var decoder = open(codec, 1)) {
                for (var length : new int[]{0, 1, 5, packets.getFirst().data().length / 2}) {
                    var first = packets.getFirst();
                    var broken = new Packet(first.trackId(), Arrays.copyOf(first.data(), length), first.pts(),
                            first.dts(), first.duration(), first.flags(), first.sideData());
                    try {
                        decoder.decode(broken);
                        while (decoder.poll() != null) {
                            // a decoder may conceal the damage
                        }
                    } catch (MediaException expectedFailure) {
                        assertNull(decoder.poll());
                    }
                }
                decoder.finish();
                try {
                    while (decoder.poll() != null) {
                        // what the decoder held of the broken packets
                    }
                } catch (MediaException expectedFailure) {
                    assertNull(decoder.poll());
                }
                var output = new ArrayList<Long>();
                for (var packet : packets) {
                    decoder.decode(packet);
                    poll(decoder, output, false);
                }
                decoder.finish();
                poll(decoder, output, false);
                assertEquals(expected.subList(expected.size() / 2, expected.size()), output);
            }
        }
    }

    @Nested
    @DisplayName("audio")
    class Audio {
        private static AudioDecoder open(Codec codec) throws Exception {
            return AudioDecoders.create((AudioTrack) Catalog.stream(codec).track());
        }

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

        private static List<Long> decode(Codec codec, boolean hostile) throws Exception {
            var output = new ArrayList<Long>();
            try (var decoder = open(codec)) {
                for (var packet : Catalog.stream(codec).packets()) {
                    var taken = hostile ? copy(packet) : packet;
                    decoder.decode(taken);
                    for (var block = decoder.poll(); block != null; block = decoder.poll()) {
                        output.add(checksum(block));
                        if (hostile) {
                            // the block is the caller's until the next call: nothing is carried over in it
                            for (var plane : block.planes()) {
                                Arrays.fill(plane, 0, block.frames(), Float.NaN);
                            }
                        }
                    }
                    if (hostile) {
                        Arrays.fill(taken.data(), (byte) 0x55);
                    }
                }
                decoder.finish();
                for (var block = decoder.poll(); block != null; block = decoder.poll()) {
                    output.add(checksum(block));
                }
            }
            return output;
        }

        @ParameterizedTest
        @MethodSource("com.github.auties00.smalt.property.DecoderPullContractTest#audioCodecs")
        @DisplayName("carries nothing over in the recycled block and keeps no packet after its output")
        void lifetimes(Codec codec) throws Exception {
            var expected = decode(codec, false);
            assertFalse(expected.isEmpty());
            assertEquals(expected, decode(codec, true));
        }

        @ParameterizedTest
        @MethodSource("com.github.auties00.smalt.property.DecoderPullContractTest#audioCodecs")
        @DisplayName("takes a packet, a loss or the end only once the output of the last call is drained")
        void drained(Codec codec) throws Exception {
            var packets = Catalog.stream(codec).packets();
            try (var decoder = open(codec)) {
                assertNull(decoder.poll());
                decoder.decode(packets.getFirst());
                assertThrows(IllegalStateException.class, () -> decoder.decode(packets.get(1)));
                assertThrows(IllegalStateException.class, decoder::finish);
                if (decoder.supportsConcealment()) {
                    assertThrows(IllegalStateException.class, () -> decoder.conceal(960));
                }
                while (decoder.poll() != null) {
                    assertThrows(IllegalStateException.class, () -> decoder.decode(packets.get(1)));
                }
                assertNull(decoder.poll());
                decoder.decode(packets.get(1));
                while (decoder.poll() != null) {
                    // drained
                }
                decoder.finish();
                while (decoder.poll() != null) {
                    // drained
                }
                assertNull(decoder.poll());
            }
        }

        @ParameterizedTest
        @MethodSource("com.github.auties00.smalt.property.DecoderPullContractTest#audioCodecs")
        @DisplayName("announces exactly the samples a concealed span yields")
        void concealment(Codec codec) throws Exception {
            var packets = Catalog.stream(codec).packets();
            try (var decoder = open(codec)) {
                if (!decoder.supportsConcealment()) {
                    assertThrows(UnsupportedOperationException.class, () -> decoder.conceal(960));
                    return;
                }
                for (var round = 0; round < 3; round++) {
                    for (var samples : new int[]{1, 960, 30_000}) {
                        var announced = decoder.conceal(samples);
                        if (decoder.supportsIntegerOutput()) {
                            assertThrows(IllegalStateException.class, decoder::pollIntegers);
                        }
                        var frames = 0;
                        for (var block = decoder.poll(); block != null; block = decoder.poll()) {
                            frames += block.frames();
                        }
                        assertEquals(announced, frames, codec + " after " + samples + " lost samples");
                    }
                    decoder.decode(packets.get(round));
                    while (decoder.poll() != null) {
                        // drained
                    }
                }
                assertNotNull(decoder.layout());
            }
        }
    }
}
