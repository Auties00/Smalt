package com.github.auties00.smalt.video.h264;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.h264.encoder.H264Encoder;
import com.github.auties00.smalt.video.h264.encoder.H264EncoderOptions;
import com.github.auties00.smalt.video.h264.encoder.H264Level;
import com.github.auties00.smalt.video.h264.encoder.H264Profile;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers tolerant decoding and {@code decodeIncomplete}
 * beside {@code decode} and {@code finish}, and the typed {@link H264StreamInfo} accessors.
 */
@DisplayName("H.264 decoder API additions")
class H264ApiAdditionsTest {
    private static final int SIZE = 32;

    private static final VideoTrack TRACK = VideoTrack.builder().id(1).codec(Codec.H264)
            .timeBase(new Rational(1, 90_000)).width(SIZE).height(SIZE).build();

    private static YuvPicture picture(int frame) {
        var picture = YuvPicture.allocate(SIZE, SIZE, ChromaFormat.YUV420, false, ColorInfo.BT601_LIMITED);
        for (var row = 0; row < SIZE; row++) {
            for (var col = 0; col < SIZE; col++) {
                picture.y()[row * picture.yStride() + col] = (byte) (40 + ((col * 5 + row * 3 + frame * 11) & 127));
            }
        }
        Arrays.fill(picture.u(), (byte) 128);
        Arrays.fill(picture.v(), (byte) 128);
        return picture;
    }

    private static List<Packet> encode(int frames) throws Exception {
        var packets = new ArrayList<Packet>();
        try (var encoder = new H264Encoder(SIZE, SIZE, H264EncoderOptions.forRealtime())) {
            for (var i = 0; i < frames; i++) {
                Codecs.encode(encoder, new VideoFrame(picture(i), i * 3000L, 3000, false), packets::add);
            }
            Codecs.finish(encoder, packets::add);
        }
        return packets;
    }

    private record Output(byte[] samples, boolean damaged) {
        @Override
        public boolean equals(Object other) {
            return other instanceof Output that && Arrays.equals(samples, that.samples) && damaged == that.damaged;
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(samples) * 31 + Boolean.hashCode(damaged);
        }
    }

    private interface Feed {
        void feed(H264Decoder decoder, Packet packet, List<Output> outputs) throws Exception;
    }

    private static H264DecoderOptions options(boolean tolerant) {
        return H264DecoderOptions.forRealtime().toBuilder().tolerant(tolerant).build();
    }

    private static List<Output> run(List<Packet> packets, boolean tolerant, Feed feed) throws Exception {
        var outputs = new ArrayList<Output>();
        try (var decoder = new H264Decoder(TRACK, options(tolerant))) {
            for (var packet : packets) {
                feed.feed(decoder, packet, outputs);
            }
        }
        return outputs;
    }

    private static TolerantDecoding.Sink collect(List<Output> outputs) {
        return (frame, damaged) -> outputs.add(new Output(
                H264TestStreams.serialize((YuvPicture) frame.picture()), damaged));
    }

    private static List<Output> plain(List<Packet> packets) throws Exception {
        return run(packets, false, (decoder, packet, out) -> Codecs.decode(decoder, packet,
                (Throwing.Consumer<VideoFrame>) frame -> out.add(
                new Output(H264TestStreams.serialize((YuvPicture) frame.picture()), false))));
    }

    @Nested
    @DisplayName("a strict and a tolerant decoder, and decodeIncomplete")
    class Decoding {
        @Test
        @DisplayName("return the damaged frame of a corrupt packet, then only the strict decoder fails one poll")
        void corrupt() throws Exception {
            var packets = encode(3);
            var last = packets.get(2);
            packets.set(2, last.withData(Arrays.copyOf(last.data(), last.data().length * 2 / 3)));
            for (var tolerant : new boolean[]{false, true}) {
                try (var decoder = new H264Decoder(TRACK, options(tolerant))) {
                    for (var packet : packets.subList(0, 2)) {
                        decoder.decode(packet);
                        assertFalse(decoder.poll().damaged());
                        assertNull(decoder.poll());
                    }
                    assertFalse(decoder.keyframeNeeded());
                    decoder.decode(packets.get(2));
                    assertThrows(IllegalStateException.class, () -> decoder.decode(packets.get(2)));
                    assertTrue(decoder.poll().damaged());
                    if (!tolerant) {
                        assertThrows(MediaException.Malformed.class, decoder::poll);
                    }
                    assertNull(decoder.poll());
                    assertTrue(decoder.keyframeNeeded());
                    decoder.finish();
                    assertNull(decoder.poll());
                }
            }
        }

        @Test
        @DisplayName("a tolerant decoder outputs the frames of a strict one, intact")
        void whole() throws Exception {
            var packets = encode(4);
            var expected = plain(packets);
            var actual = run(packets, true, (decoder, packet, out) -> TolerantDecoding.decode(decoder, packet,
                    collect(out)));
            assertEquals(4, actual.size());
            assertEquals(expected, actual);
            assertTrue(actual.stream().noneMatch(Output::damaged));
        }

        @Test
        @DisplayName("corrupt data of an incomplete packet fails no poll of a strict decoder")
        void corruptIncomplete() throws Exception {
            var packets = encode(2);
            var last = packets.get(1);
            try (var decoder = new H264Decoder(TRACK, options(false))) {
                TolerantDecoding.decodeIncomplete(decoder, packets.getFirst(), (frame, damaged) -> assertTrue(damaged));
                TolerantDecoding.decodeIncomplete(decoder,
                        last.withData(Arrays.copyOf(last.data(), last.data().length * 2 / 3)),
                        (frame, damaged) -> assertTrue(damaged));
                assertTrue(decoder.keyframeNeeded());
            }
        }

        @Test
        @DisplayName("decodeIncomplete decodes the same samples and flags the picture damaged")
        void incomplete() throws Exception {
            var packets = encode(3);
            var expected = plain(packets);
            var actual = run(packets, false, (decoder, packet, out) ->
                    TolerantDecoding.decodeIncomplete(decoder, packet,
                    collect(out)));
            assertEquals(expected.stream().map(output -> Arrays.toString(output.samples())).toList(),
                    actual.stream().map(output -> Arrays.toString(output.samples())).toList());
            assertFalse(actual.isEmpty());
            assertTrue(actual.getFirst().damaged());
            try (var decoder = new H264Decoder(TRACK, H264DecoderOptions.forRealtime())) {
                TolerantDecoding.decodeIncomplete(decoder, packets.getFirst(), (frame, damaged) -> { });
                assertTrue(decoder.keyframeNeeded());
            }
        }
    }

    @Nested
    @DisplayName("H264StreamInfo")
    class StreamInfo {
        private static byte[] sps(int profileIdc, int constraintFlags, int levelIdc) {
            var writer = new H264BitWriter();
            writer.bits(profileIdc, 8).bits(constraintFlags, 8).bits(levelIdc, 8).ue(0);
            switch (profileIdc) {
                case 100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135 ->
                        writer.ue(1).ue(0).ue(0).bit(0).bit(0);
                default -> {
                }
            }
            writer.ue(0).ue(2).ue(1).bit(0).ue(1).ue(1).bit(1).bit(1).bit(0).bit(0);
            return H264BitWriter.nal(3, 7, writer.trailing());
        }

        @ParameterizedTest(name = "profile_idc {0}, flags {1} -> {2}")
        @CsvSource({
                "66, 0x00, Baseline",
                "66, 0x40, Constrained Baseline",
                "66, 0xC0, Constrained Baseline",
                "77, 0x00, Main",
                "77, 0x80, Main",
                "88, 0x00, Extended",
                "100, 0x00, High",
                "100, 0x08, Progressive High",
                "100, 0x0C, Constrained High",
                "110, 0x00, High 10",
                "110, 0x10, High 10 Intra",
                "110, 0x08, Progressive High 10",
                "122, 0x00, High 4:2:2",
                "122, 0x10, High 4:2:2 Intra",
                "244, 0x00, High 4:4:4 Predictive",
                "244, 0x10, High 4:4:4 Intra",
                "44, 0x10, CAVLC 4:4:4 Intra",
                "83, 0x00, Scalable Baseline",
                "83, 0x04, Scalable Constrained Baseline",
                "86, 0x00, Scalable High",
                "86, 0x04, Scalable Constrained High",
                "86, 0x10, Scalable High Intra",
                "118, 0x00, Multiview High",
                "128, 0x00, Stereo High"
        })
        @DisplayName("names the profile from profile_idc and the constraint flags")
        void profileName(int profileIdc, String flags, String name) throws MediaException {
            var info = H264StreamInfo.probe(sps(profileIdc, Integer.decode(flags), 30));
            assertEquals(Optional.of(name), info.profileName());
        }

        @Test
        @DisplayName("gives no name to a profile_idc the standard does not define")
        void unknownProfile() throws MediaException {
            assertEquals(Optional.empty(), H264StreamInfo.probe(sps(1, 0, 30)).profileName());
        }

        @ParameterizedTest(name = "profile_idc {0}, flags {1} -> {2}")
        @CsvSource({
                "66, 0x40, true",
                "66, 0xC0, true",
                "66, 0x80, false",
                "77, 0x80, true",
                "77, 0x40, false",
                "88, 0xC0, true",
                "88, 0x80, false",
                "100, 0xC0, false"
        })
        @DisplayName("isConstrainedBaseline follows the RFC 6184 profile and flag combinations")
        void constrainedBaseline(int profileIdc, String flags, boolean expected) throws MediaException {
            assertEquals(expected, H264StreamInfo.probe(sps(profileIdc, Integer.decode(flags), 30))
                    .isConstrainedBaseline());
        }

        @ParameterizedTest(name = "profile_idc {0}, flags {1}, level_idc {2} -> {3}")
        @CsvSource({
                "66, 0x00, 10, LEVEL_1",
                "66, 0x10, 11, LEVEL_1B",
                "77, 0x10, 11, LEVEL_1B",
                "88, 0x10, 11, LEVEL_1B",
                "66, 0x00, 11, LEVEL_1_1",
                "100, 0x00, 9, LEVEL_1B",
                "100, 0x10, 11, LEVEL_1_1",
                "100, 0x00, 31, LEVEL_3_1",
                "100, 0x00, 62, LEVEL_6_2"
        })
        @DisplayName("resolves level_idc to a level, with both encodings of level 1b")
        void level(int profileIdc, String flags, int levelIdc, H264Level expected) throws MediaException {
            var info = H264StreamInfo.probe(sps(profileIdc, Integer.decode(flags), levelIdc));
            assertEquals(levelIdc, info.levelIdc());
            assertEquals(Optional.of(expected), info.level());
        }

        @Test
        @DisplayName("reports no level for a level_idc outside Annex A")
        void unknownLevel() throws MediaException {
            assertEquals(Optional.empty(), H264StreamInfo.probe(sps(100, 0, 33)).level());
        }

        @Test
        @DisplayName("describes the encoder's own streams consistently with its options")
        void encoderStreams() throws Exception {
            var realtime = H264StreamInfo.probe(encode(1).getFirst().data());
            assertTrue(realtime.isConstrainedBaseline());
            assertEquals(Optional.of("Constrained Baseline"), realtime.profileName());
            var options = H264EncoderOptions.builder().profile(H264Profile.HIGH).level(H264Level.LEVEL_3_1).build();
            try (var encoder = new H264Encoder(SIZE, SIZE, options)) {
                var info = H264StreamInfo.probe(encoder.codecConfig().orElseThrow());
                assertEquals(Optional.of(H264Level.LEVEL_3_1), info.level());
                assertEquals(Optional.of("High"), info.profileName());
                assertFalse(info.isConstrainedBaseline());
            }
        }
    }
}
