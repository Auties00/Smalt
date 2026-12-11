package com.github.auties00.smalt.audio.opus;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.opus.internal.celt.MathOps;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.track.Packet;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the decoder's downmix of multistream and projection streams to mono and stereo. The Vorbis-order stereo
 * downmix must equal opusfile 0.12's {@code op_read_float_stereo} bit for bit (the reference hashes come from
 * {@code tools/testdata/opus-oracle/downmix.py}, which muxes libopus packets into Ogg with libogg and decodes them
 * with opusfile), except the right channel of quadraphonic streams, where opusfile misprints a coefficient; the
 * ambisonic, discrete and mono downmixes must equal the matrices of RFC 8486 and the decoder's contract applied
 * to the full multichannel decode.
 */
class OpusDownmixTest {
    /**
     * Name, input, rate, channels, family, application, bitrate, mode, complexity, frame us, signal, max
     * bandwidth, FEC, loss, DTX, 16-bit input, SHA-256 of the libopus bitstream, SHA-256 of opusfile's stereo
     * output, SHA-256 of its left channel.
     */
    static final String[] GOLDENS = {
            "o30 surround3_4 48000 3 1 audio 128000 vbr 10 20000 auto auto 0 0 0 0 dc0c3a38558c1fd8cd95966d4cbb243bdf161d8c3b153ff24b098eb4ff2fce63 69e0f6b6a098d42cb09a850c3eec3ce74d1982a4d54985d253e6e1a1e7881a4e d7e22238c6502de5a2ee4f03280dfbe2cc8123c1c4dca0345a87022d83cbe8cf",
            "o40 surround4_4 48000 4 1 audio 160000 vbr 10 20000 auto auto 0 0 0 0 a2aa90e91469f2df714191c5e1e6474c5df3b88c057fda3d1240ab50ab9f2b85 22604f485d9e32ae5794edaf9ec541ca5ef137e854c7597ea4b93024382e176e 4e70da5e74bd2beb95ff225c82059f9c42883e252989335e590adfc1ea15e3e2",
            "o50 surround5_4 48000 5 1 audio 192000 vbr 10 20000 auto auto 0 0 0 0 be128d6fb3b71099337da2f63e320edab7a7425ce4a7e675adf572a1ed43f4c2 2d68655c810140170eabb7b1f9bba09631c4ae32c7b8c532b7e0995c93a99d4a 14ec3c68b4f66c3f150c95ff8c00475783f97e9fe647fc3d10b0ed8244c7e60e",
            "o51 surround6_4 48000 6 1 audio 256000 vbr 10 20000 auto auto 0 0 0 0 196ac67f284843d3bb6fdd64839ee46f2a38c213c5acd0909a4d44a3ab7c6319 fc2fb13d634e87956f6815fdb988fcd16d4316f47dbad4e14e380a8d6e673a77 46ed9b1aeb427ec7618ab80fbcd6178be7da8695cd28c01f5209ff1fdfaeec13",
            "o51_voip surround6_4 48000 6 1 voip 64000 vbr 10 20000 auto auto 0 0 0 0 12636dff813e53dc5fa66eb4ae116cd5787c341313a28caa16e12389af054153 2058d429c1e214b800ca3cc06408972152200731ad3e6636be36f95d5ae549b9 c31ed97285954acc1fb32c1c54b9f2631aa33cb5c371b2f00c9e2312c1ab7bb2",
            "o61 surround7_4 48000 7 1 audio 224000 vbr 10 20000 auto auto 0 0 0 0 637ccf92643f368cbb96c0681a2adf10ccb61543a32b2b51b7493e4325595ba0 8c11b33704cad29df034cc55154e43f0e58ace8702b59955a15c5417710c5fa0 db7a95389349e59fb7951759b4add3734e71fcfcd6ddb07d206a2250966ac1c6",
            "o71 surround8_4 48000 8 1 audio 320000 vbr 10 20000 auto auto 0 0 0 0 681ddb98ac2ac09fe6213d06d1df06d9a04893e86ac4fe1d132f7df2031943e3 ad0230fc88ec867387dc318227fb269f18577de9c20c0f83401475e1ffbb1901 e4f21f9ccaf1101bc93afcfabd8a34e8795b978dad451a4a29b8d44243348111",
            "o71_40ms surround8_4 48000 8 1 audio 192000 cvbr 10 40000 auto auto 0 0 0 0 fb2bc1d69ba305df0e1a1fa703f1c38b8e687b77cee915504896dc6bbd61c8d5 d1ea536f3c8d5f7f2bf2cc0b48db0504230c60c2b50092afe3c2ae05999cbc22 b237b65120251662420d7014b6b4378f7c08c62673eca6c0a43be67d08cfa8c0",
    };

    static Stream<String> goldens() {
        return Stream.of(GOLDENS);
    }

    /** Decodes a track through {@link OpusDecoder#decode(Packet, java.util.function.Consumer)} into planes. */
    static float[][] decodeTrack(byte[] head, List<byte[]> packets, OpusDecoderOptions options) throws Exception {
        var decoder = new OpusDecoder(OpusProjectionGoldenTest.track(head, options.sampleRate()), options);
        var channels = decoder.layout().channels();
        var planes = new ArrayList<float[]>();
        var total = new int[1];
        for (var data : packets) {
            Codecs.decode(decoder, new Packet(0, data, 0, 0, 0, true), buffer -> {
                var block = new float[channels * buffer.frames()];
                for (var c = 0; c < channels; c++) {
                    System.arraycopy(buffer.plane(c), 0, block, c * buffer.frames(), buffer.frames());
                }
                planes.add(block);
                total[0] += buffer.frames();
            });
        }
        var out = new float[channels][total[0]];
        var position = 0;
        for (var block : planes) {
            var frames = block.length / channels;
            for (var c = 0; c < channels; c++) {
                System.arraycopy(block, c * frames, out[c], position, frames);
            }
            position += frames;
        }
        return out;
    }

    static List<byte[]> encode(String line, byte[][] head) throws IOException {
        var f = line.split(" ");
        var bitstream = new ByteArrayOutputStream();
        var packets = OpusProjectionGoldenTest.encode(f, 6 * 1275 + 12 + 2, bitstream);
        if (f.length > 16) {
            assertEquals(f[16], OpusProjectionGoldenTest.sha256(bitstream.toByteArray()), "bitstream of " + f[0]);
        }
        head[0] = new OpusEncoder(OpusMultistreamGoldenTest.options(f)).codecConfig().orElseThrow();
        return packets;
    }

    private static String hash(float[]... planes) {
        var frames = planes[0].length;
        var bytes = ByteBuffer.allocate(4 * frames * planes.length).order(ByteOrder.LITTLE_ENDIAN);
        for (var i = 0; i < frames; i++) {
            for (var plane : planes) {
                bytes.putFloat(plane[i]);
            }
        }
        return OpusProjectionGoldenTest.sha256(bytes.array());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("goldens")
    @DisplayName("mixes Vorbis-order surround to stereo like opusfile's op_read_float_stereo")
    void opusfile(String line) throws Exception {
        var f = line.split(" ");
        var head = new byte[1][];
        var packets = encode(line, head);
        var stereo = decodeTrack(head[0], packets, OpusDecoderOptions.builder().channels(2).build());
        assertEquals(f[18], hash(stereo[0]), "left channel of " + f[0]);
        if (f[3].equals("4")) {
            // opusfile 0.12 gives the rear-right channel 0.336 in the right row; the decoder uses 0.366.
            assertNotEquals(f[17], hash(stereo));
            var full = decodeTrack(head[0], packets, OpusDecoderOptions.defaults());
            for (var i = 0; i < full[0].length; i++) {
                var right = 0.0f;
                right += 0.4226f * full[1][i];
                right += 0.2114f * full[2][i];
                right += 0.366f * full[3][i];
                assertEquals(right, stereo[1][i], "right sample " + i);
            }
        } else {
            assertEquals(f[17], hash(stereo), "stereo downmix of " + f[0]);
        }
    }

    @Test
    @DisplayName("uses the RFC 7845 coefficients to within 5e-4")
    void rfc7845() {
        double s = Math.sqrt(0.5);
        double h = Math.sqrt(3) / 2;
        double[][][] exact = {
                {{1, s, 0}},
                {{1, 0, h, 0.5}},
                {{1, s, 0, h, 0.5}},
                {{1, s, 0, h, 0.5, s}},
                {{1, s, 0, h, 0.5, h / Math.sqrt(2), s}},
                {{1, s, 0, h, 0.5, h, 0.5, s}}
        };
        double[] norms = {1 / (1 + s), 1 / (1 + h + 0.5), 2 / (1 + s + h + 0.5), 2 / (1 + s + h + 0.5 + s),
                2 / (1 + s + h + 0.5 + h / Math.sqrt(2) + s), 2 / (2 + 2 * s + 2 * h)};
        int[][] mirror = {{2, 1, 0}, {1, 0, 3, 2}, {2, 1, 0, 4, 3}, {2, 1, 0, 4, 3, 5}, {2, 1, 0, 4, 3, 5, 6},
                {2, 1, 0, 4, 3, 6, 5, 7}};
        for (var channels = 3; channels <= 8; channels++) {
            var matrix = OpusDownmix.matrix(1, channels, 2);
            var row = exact[channels - 3][0];
            for (var c = 0; c < channels; c++) {
                var expected = row[c] * norms[channels - 3];
                assertEquals(expected, matrix[0][c], 5e-4, "left coefficient " + c + " of " + channels);
                assertEquals(expected, matrix[1][mirror[channels - 3][c]], 5e-4, "right coefficient of " + channels);
            }
        }
    }

    @Nested
    @DisplayName("ambisonics")
    class Ambisonics {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {
                "p4_128 amb4_4 48000 4 3 audio 128000 vbr 10 20000 auto auto 0 0 0 0",
                "p6_160 amb6_4 48000 6 3 audio 160000 vbr 10 20000 auto auto 0 0 0 0",
                "p9_192 amb9_2 48000 9 3 audio 192000 vbr 10 20000 auto auto 0 0 0 0",
                "a6 surround6_4_nolfe 48000 6 2 audio 160000 vbr 10 20000 auto auto 0 0 0 0",
                "a4 surround4_4 48000 4 2 audio 128000 vbr 10 20000 auto auto 0 0 0 0"})
        @DisplayName("mix to stereo and mono by RFC 8486")
        void downmix(String line) throws Exception {
            var head = new byte[1][];
            var packets = encode(line, head);
            var full = decodeTrack(head[0], packets, OpusDecoderOptions.defaults());
            var stereo = decodeTrack(head[0], packets, OpusDecoderOptions.builder().channels(2).build());
            var mono = decodeTrack(head[0], packets, OpusDecoderOptions.builder().channels(1).build());
            var channels = full.length;
            var nonDiegetic = channels == 6 || channels == 11;
            assertEquals(ChannelLayout.STEREO, new OpusDecoder(OpusProjectionGoldenTest.track(head[0], 48000),
                    OpusDecoderOptions.builder().channels(2).build()).layout());
            for (var i = 0; i < full[0].length; i++) {
                float left = 0;
                float right = 0;
                float single = 0;
                if (nonDiegetic) {
                    left += 0.25f * full[0][i];
                    left += 0.25f * full[1][i];
                    left += 0.5f * full[channels - 2][i];
                    right += 0.25f * full[0][i];
                    right += -0.25f * full[1][i];
                    right += 0.5f * full[channels - 1][i];
                    single += 0.25f * full[0][i];
                    single += 0.25f * full[channels - 2][i];
                    single += 0.25f * full[channels - 1][i];
                } else {
                    left += 0.5f * full[0][i];
                    left += 0.5f * full[1][i];
                    right += 0.5f * full[0][i];
                    right += -0.5f * full[1][i];
                    single = full[0][i];
                }
                assertEquals(left, stereo[0][i], "left sample " + i);
                assertEquals(right, stereo[1][i], "right sample " + i);
                assertEquals(single, mono[0][i], "mono sample " + i);
            }
        }
    }

    @Test
    @DisplayName("mixes 5.1 to mono as the average of the stereo rows and discrete channels by index")
    void monoAndDiscrete() throws Exception {
        var head = new byte[1][];
        var packets = encode("o51 surround6_4 48000 6 1 audio 256000 vbr 10 20000 auto auto 0 0 0 0", head);
        var coded = decodeTrack(head[0], packets, OpusDecoderOptions.defaults());
        var mono = decodeTrack(head[0], packets, OpusDecoderOptions.builder().channels(1).build());
        var matrix = OpusDownmix.matrix(1, 6, 2);
        // The full decode is in WAVE order: FL FR FC LFE BL BR; the matrix is in Vorbis order.
        int[] wave = {0, 2, 1, 4, 5, 3};
        for (var i = 0; i < mono[0].length; i++) {
            float expected = 0;
            for (var v = 0; v < 6; v++) {
                var c = 0.5f * (matrix[0][v] + matrix[1][v]);
                if (c != 0) {
                    expected += c * coded[wave[v]][i];
                }
            }
            assertEquals(expected, mono[0][i], "mono sample " + i);
        }
        var discrete = new byte[1][];
        var discretePackets = encode("d6 surround6_4 48000 6 255 audio 192000 vbr 10 20000 auto auto 0 0 0 0",
                discrete);
        var all = decodeTrack(discrete[0], discretePackets, OpusDecoderOptions.defaults());
        var two = decodeTrack(discrete[0], discretePackets, OpusDecoderOptions.builder().channels(2).build());
        var one = decodeTrack(discrete[0], discretePackets, OpusDecoderOptions.builder().channels(1).build());
        for (var i = 0; i < all[0].length; i++) {
            assertEquals(all[0][i], two[0][i]);
            assertEquals(all[1][i], two[1][i]);
            float expected = 0;
            expected += 0.5f * all[0][i];
            expected += 0.5f * all[1][i];
            assertEquals(expected, one[0][i]);
        }
    }

    @ParameterizedTest(name = "{0} channels")
    @ValueSource(ints = {1, 2})
    @DisplayName("gives the per-packet methods the downmix of the track decoder, rounded for 16-bit output")
    void perPacket(int target) throws Exception {
        for (var line : new String[]{"o51 surround6_4 48000 6 1 audio 256000 vbr 10 20000 auto auto 0 0 0 0",
                "p9_192 amb9_2 48000 9 3 audio 192000 vbr 10 20000 auto auto 0 0 0 0",
                "p6_160 amb6_4 48000 6 3 audio 160000 vbr 10 20000 auto auto 0 0 0 0",
                "a6 surround6_4_nolfe 48000 6 2 audio 160000 vbr 10 20000 auto auto 0 0 0 0"}) {
            var head = new byte[1][];
            var packets = encode(line, head);
            var options = OpusDecoderOptions.builder().channels(target).build();
            var track = decodeTrack(head[0], packets, options);
            assertEquals(target, track.length, line);
            var floats = new OpusDecoder(OpusProjectionGoldenTest.track(head[0], 48000), options);
            var preSkip = OpusHead.parse(head[0], MediaLimits.DEFAULT).preSkip();
            var pcm = new float[5760 * target];
            var position = -preSkip;
            for (var p : packets) {
                var samples = floats.decode(p, 0, p.length, pcm, 0, 5760);
                for (var i = 0; i < samples; i++) {
                    for (var c = 0; position + i >= 0 && c < target; c++) {
                        assertEquals(track[c][position + i], pcm[target * i + c], line);
                    }
                }
                position += samples;
            }
            // 16-bit output soft-clips each stream before mixing, which leaves a stream within range unchanged.
            var shorts = new OpusDecoder(OpusProjectionGoldenTest.track(head[0], 48000), options);
            var reference = new OpusDecoder(OpusProjectionGoldenTest.track(head[0], 48000), options);
            var s16 = new short[5760 * target];
            for (var p : packets.subList(0, 20)) {
                var samples = shorts.decode(p, 0, p.length, s16, 0, 5760);
                reference.decode(p, 0, p.length, pcm, 0, 5760);
                for (var i = 0; i < target * samples; i++) {
                    assertEquals(MathOps.float2int16(pcm[i]), s16[i], "sample " + i + " of " + line);
                }
            }
            // Concealment and FEC rebuilding mix the concealed streams the same way in both formats.
            var lossFloats = new OpusDecoder(OpusProjectionGoldenTest.track(head[0], 48000), options);
            var lossShorts = new OpusDecoder(OpusProjectionGoldenTest.track(head[0], 48000), options);
            var full = new OpusDecoder(OpusProjectionGoldenTest.track(head[0], 48000));
            var fullPcm = new float[5760 * full.layout().channels()];
            for (var n = 0; n < 12; n++) {
                var p = packets.get(n);
                int a;
                int b;
                if (n % 4 == 2) {
                    var next = packets.get(n + 1);
                    a = lossFloats.recover(next, 0, next.length, pcm, 0, 960);
                    b = lossShorts.recover(next, 0, next.length, s16, 0, 960);
                    full.recover(next, 0, next.length, fullPcm, 0, 960);
                } else if (n % 4 == 3) {
                    a = lossFloats.conceal(pcm, 0, 960);
                    b = lossShorts.conceal(s16, 0, 960);
                    full.conceal(fullPcm, 0, 960);
                } else {
                    a = lossFloats.decode(p, 0, p.length, pcm, 0, 5760);
                    b = lossShorts.decode(p, 0, p.length, s16, 0, 5760);
                    full.decode(p, 0, p.length, fullPcm, 0, 5760);
                }
                assertEquals(a, b);
                var anySignal = false;
                for (var i = 0; i < target * a; i++) {
                    assertEquals(MathOps.float2int16(pcm[i]), s16[i], "lossy sample " + i + " of " + line);
                    anySignal |= pcm[i] != 0;
                }
                var fullSignal = false;
                for (var i = 0; i < a * full.layout().channels(); i++) {
                    fullSignal |= fullPcm[i] != 0;
                }
                assertEquals(fullSignal, anySignal, "packet " + n + " of " + line);
            }
        }
    }

    @Test
    @DisplayName("mixes a real film 5.1 Opus track to stereo with the RFC 7845 matrix over its decoded channels")
    void realFilm() throws Exception {
        // the first 1500 packets (30 s at 20 ms) of opusenc's 5.1 Sintel mix
        var stream = OggOpusIO.read(com.github.auties00.smalt.testkit.Fixtures.read(
                com.github.auties00.smalt.testkit.Conformance.vector("xiph-sintel-master-51.opus")));
        var head = OpusHead.parse(stream.head(), MediaLimits.DEFAULT);
        assertEquals(1, head.mappingFamily());
        assertEquals(6, head.channels());
        var packets = stream.packets().subList(0, Math.min(1500, stream.packets().size()));
        var stereo = decodeTrack(stream.head(), packets, OpusDecoderOptions.builder().channels(2).build());
        var full = decodeTrack(stream.head(), packets, OpusDecoderOptions.defaults());
        var matrix = OpusDownmix.matrix(1, 6, 2);
        assertEquals(full[0].length, stereo[0].length, "frames");
        var energy = 0.0;
        for (var i = 0; i < full[0].length; i++) {
            for (var row = 0; row < 2; row++) {
                var expected = 0.0;
                for (var c = 0; c < 6; c++) {
                    expected += matrix[row][c] * full[head.wavePosition(c)][i];
                }
                assertEquals(expected, stereo[row][i], 1e-5, "row " + row + " sample " + i);
                energy += expected * expected;
            }
        }
        assertTrue(energy > 0, "the excerpt is silent");
    }
}
