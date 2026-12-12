package com.github.auties00.smalt.audio.opus;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.opus.internal.OpusDefines;
import com.github.auties00.smalt.audio.opus.internal.OpusMultistreamEncoder;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks mapping family 3 (RFC 8486 projection) against libopus 1.6.1: the encoder must emit the packets and
 * final ranges of {@code opus_projection_ambisonics_encoder_create} with {@code opus_projection_encode_float}
 * (or {@code opus_projection_encode} for 16-bit input), its identification header must carry the demixing
 * matrix and gain libopus reports, and the decoder must reproduce, sample for sample, the output of
 * {@code opus_projection_decode_float} with the demixing gain set as the output gain. The reference hashes come
 * from {@code tools/testdata/opus-oracle/goldens.py} (its "p" lines); the inputs are the "amb" inputs of
 * {@link OpusMultistreamGoldenTest}.
 */
class OpusProjectionGoldenTest {
    /**
     * The fields of {@link OpusMultistreamGoldenTest#GOLDENS}: name, input, rate, channels, family, application,
     * bitrate, mode, complexity, frame us, signal, max bandwidth, FEC, loss, DTX, 16-bit input, SHA-256 of the
     * bitstream, SHA-256 of the libopus projection decoder's float output.
     */
    static final String[] GOLDENS = {
            "p4_128 amb4_4 48000 4 3 audio 128000 vbr 10 20000 auto auto 0 0 0 0 51872e564b2adbdffb4f65738342735b2964d68d441b9d2a045e111cb4ad969d c02f640cbe6e06b215ee7edeb8dd14d3b65b2225e939ac46a78ea6c87d120a9c",
            "p4_cbr96 amb4_4 48000 4 3 audio 96000 cbr 10 20000 auto auto 0 0 0 0 79c0de4c23a9c40c83168175c4bf00148e0df6fe8be5e710a376a14b243e2435 4a5178dc3a6375c211608ef8aa28786a585ac3d16d803f2576a952c7f1f308f7",
            "p4_s16 amb4_4 48000 4 3 audio 128000 vbr 10 20000 auto auto 0 0 0 1 eab5c9e1bb75ca0542f029fa22cbfb056920a61587e5c2a2e365a5991cb7e950 ee247ad8bb8af2db5e6693576ab0f72023b406e956ac206a67b01e1b1f4f33f0",
            "p4_auto amb4_4 48000 4 3 audio auto vbr 10 20000 auto auto 0 0 0 0 6525227c414a10cf517b0608855748f1bea569faf9ad7402c7ac8f43743e58ca 5ca6b092319257d2c97d748c87e3cbd65c254523be137f264f6b06be32095577",
            "p4_voip_dtx amb4_4 48000 4 3 voip 32000 vbr 10 20000 auto auto 1 20 1 0 f7c2e0fe4f91bf88bcd35d9b1a769f8447fe48fda67ec04faa496da943d1f7f9 18d67c2b6def05d57ed75c926c40c6dafbd5fe22eaa04e6b0e309376a6585269",
            "p6_160 amb6_4 48000 6 3 audio 160000 vbr 10 20000 auto auto 0 0 0 0 034106adaf660aa4278e3fa2d795136a33cf78c68e85ae9b723d5afe6bb5dc37 bd7575d6ba39f762435d88ad2be2232f8d897fcc0d4e78f02eaf1f9b9a4265e8",
            "p9_192 amb9_2 48000 9 3 audio 192000 vbr 10 20000 auto auto 0 0 0 0 3c0603f0fa141b3e7555975febb3c55bb821d07f824547e3d26fc284fe41a79a 95b795753d8f036c2c67971e8660f1facdc4acff5121caeb196cc70a5bd21ea3",
            "p9_voip_fec amb9_2 16000 9 3 voip 72000 vbr 10 20000 voice auto 1 10 0 0 5fc0fb425fef4e36d82eb724cff722de3a931151aa442bb789b4d21a1e933e3d fc62250186d916b622743f5879a4ef1088a3776c29d1b5e6cec5834a4a0a56a0",
            "p9_s16_cvbr amb9_2 48000 9 3 audio 160000 cvbr 10 20000 auto auto 0 0 0 1 a9c12956e4da57708744364a5b7f61fea6a2013180b979346698ece8717853d9 98a022fdb56d9aaeb9cc32b0d9bb5583b349c2a93fdb6b41bf558cac7beeab98",
            "p11_10ms amb11_2 48000 11 3 audio 220000 vbr 10 10000 auto auto 0 0 0 0 e2bf0e3b1cc21e6ec1e380d2bffc75cdcb430fc0eeb3dc9e12bd202cd478a3e3 81757f3efa6f8f686351206ee2caafc57732b4d8b22b49f9a786970411d237e8",
            "p16_256 amb16_2 48000 16 3 audio 256000 vbr 10 20000 auto auto 0 0 0 0 b482ace49a1692e9fe38f7a122a1fa752bb6649e748685f20c657e3ebf1c2039 f1848555f153c934d37094dbac7d7b28ff673025b5d936cf593ed769930a538d",
            "p18_60ms amb18_2 48000 18 3 audio 288000 vbr 10 60000 auto auto 0 0 0 0 792a0ea43f0d90c2dcd16ea76e8b2e97c2914f5cc16a6b58881dc4ceeb911f1d 8ecae2043ef46a3ed48d728ee7c442977de263ea4d50dc276f8379f12a746922",
            "p25_c5 amb25_1 48000 25 3 audio 400000 vbr 5 20000 auto auto 0 0 0 0 670c0bd0a8446e1100fc5f23dbd27ca18f101bd428a8a3c8b406d7d669a4598e 74abb02def514b676a0baafa59285f41ca4098abc3e9a5fa328d85a38b52f572",
            "p36_c3 amb36_1 48000 36 3 audio 512000 vbr 3 20000 auto auto 0 0 0 0 f665ce673735fae2734ccb875db62360a190ee1a37e81c374c875fb0761f6d9d 4b744c8ba709a523309c3a11ceddef63c844fd2ad54299596e11ff0746e37d67",
            "p38_cbr24k amb38_1 24000 38 3 audio 400000 cbr 5 20000 auto auto 0 0 0 0 7309a5840cc2e6a029dc33f70af73c0542e97a37a61433d2ab45bbea1ca50006 57ef771761243faab597775bb98838e7691c4aae160f9e72eb36a0ee58567481",
    };

    /**
     * The demixing gain and the SHA-256 of the demixing matrix libopus reports
     * ({@code OPUS_PROJECTION_GET_DEMIXING_MATRIX_GAIN}, {@code OPUS_PROJECTION_GET_DEMIXING_MATRIX}) per channel
     * count.
     */
    private static final Map<Integer, String> DEMIXING = Map.of(
            4, "0 05f3ed8da003073ae3bd66bc9d5d5e8ad6bbaedca71884bf8c8b38fe763fb350",
            6, "0 59377bceaf6285bce5d285a26558b3dfe0d3aebc9f4374578b77d796752fcfde",
            9, "3050 e983595fa270241b4ac42f01f457d225f3e5f9721708aff12fbfbe873fe570a7",
            11, "3050 c31679115ae64473729481a7f1ceea0bf114f64ea80e6f21fcc865fdf3102e74",
            16, "0 5ce1e8e350f477a3bd58816e665b80ae8349369b3ed44b28f879acf8496819a6",
            18, "0 bcda5e2c93d1cd7252eb84fae6795537aa4e24ed5308f84de3b3b6d729baabc6",
            25, "0 a1f892a93f728289b37af3c73994cdfbd53fe3c0d4462693c6384dd294ee5c15",
            36, "0 421b2fe2ea4d61b7508931d729bf77208163fdaa2e2764fa379a12838dae5c81",
            38, "0 9dd428cb3a2f63295f029b7a3b7d49298a7d2fdecfb4cfd768d5b06e183ccbcf");

    static Stream<String> goldens() {
        return Stream.of(GOLDENS);
    }

    static AudioTrack track(byte[] head, int rate) {
        return AudioTrack.builder().codec(Codec.OPUS).timeBase(Rational.timeBaseOf(48000)).codecConfig(head)
                .sampleRate(rate).build();
    }

    /** Encodes a golden line with the internal encoder, frame by frame, and returns the packets. */
    static List<byte[]> encode(String[] f, int capacityPerStream, ByteArrayOutputStream bitstream) throws IOException {
        var input = OpusMultistreamGoldenTest.input(f[1]);
        var rate = Integer.parseInt(f[2]);
        var channels = Integer.parseInt(f[3]);
        var encoder = new OpusMultistreamEncoder(rate, channels, Integer.parseInt(f[4]), switch (f[5]) {
            case "voip" -> OpusDefines.OPUS_APPLICATION_VOIP;
            case "audio" -> OpusDefines.OPUS_APPLICATION_AUDIO;
            default -> OpusDefines.OPUS_APPLICATION_RESTRICTED_LOWDELAY;
        });
        OpusMultistreamGoldenTest.configure(encoder, f);
        var frame = (int) ((long) rate * Integer.parseInt(f[9]) / 1_000_000);
        var s16 = f[15].equals("1");
        var total = input.length / channels;
        var target = (long) total + encoder.lookahead();
        var floats = new float[frame * channels];
        var shorts = new short[frame * channels];
        var packet = new byte[encoder.streamCount() * capacityPerStream];
        var packets = new ArrayList<byte[]>();
        long coded = 0;
        while (coded < target) {
            for (var i = 0; i < frame * channels; i++) {
                var sample = coded * channels + i;
                var value = sample < (long) total * channels ? input[(int) sample] : 0;
                shorts[i] = value;
                floats[i] = (1.0f / 32768) * value;
            }
            var length = s16 ? encoder.encode(shorts, 0, frame, packet, 0, packet.length)
                    : encoder.encodeFloat(floats, 0, frame, packet, 0, packet.length);
            assertTrue(length > 0, "encode failed at packet " + packets.size() + ": " + length);
            OpusMultistreamGoldenTest.writeInt(bitstream, length);
            OpusMultistreamGoldenTest.writeInt(bitstream, encoder.finalRange());
            bitstream.write(packet, 0, length);
            packets.add(java.util.Arrays.copyOf(packet, length));
            coded += frame;
        }
        return packets;
    }

    static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new AssertionError(exception);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("goldens")
    @DisplayName("encodes the reference packets and decodes them to the reference samples")
    void bitExact(String line) throws IOException, MediaException.Malformed, MediaException {
        var f = line.split(" ");
        var bitstream = new ByteArrayOutputStream();
        var packets = encode(f, 6 * 1275 + 12 + 2, bitstream);
        assertEquals(f[16], sha256(bitstream.toByteArray()), "bitstream of " + f[0]);
        var encoder = new OpusEncoder(OpusMultistreamGoldenTest.options(f));
        var head = OpusHead.parse(encoder.codecConfig().orElseThrow(), MediaLimits.DEFAULT);
        var channels = Integer.parseInt(f[3]);
        assertEquals(3, head.mappingFamily());
        assertEquals((channels + 1) / 2, head.streamCount());
        assertEquals(channels / 2, head.coupledCount());
        var matrix = ByteBuffer.allocate(2 * head.demixing().length).order(ByteOrder.LITTLE_ENDIAN);
        matrix.asShortBuffer().put(head.demixing());
        assertEquals(DEMIXING.get(channels), head.outputGain() + " " + sha256(matrix.array()), "demixing of " + f[0]);
        var rate = Integer.parseInt(f[2]);
        var decoder = new OpusDecoder(track(encoder.codecConfig().orElseThrow(), rate),
                OpusDecoderOptions.builder().sampleRate(rate).build());
        assertEquals(channels, decoder.layout().channels());
        var pcm = new float[5760 * channels];
        var decoded = ByteBuffer.allocate(4 * pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        var digest = sha256Digest();
        for (var p : packets) {
            var samples = decoder.decode(p, 0, p.length, pcm, 0, 5760);
            decoded.clear();
            decoded.asFloatBuffer().put(pcm, 0, samples * channels);
            digest.update(decoded.array(), 0, 4 * samples * channels);
        }
        assertEquals(f[17], HexFormat.of().formatHex(digest.digest()), "libopus projection decode of " + f[0]);
    }

    static Stream<String> variableGoldens() {
        return Stream.of(GOLDENS).filter(line -> !line.split(" ")[7].equals("cbr"));
    }

    // Below one maximal packet per stream the streams are coded one after the other.
    @ParameterizedTest(name = "{0}")
    @MethodSource("variableGoldens")
    @DisplayName("codes the streams one after the other with the same result when the packet space is smaller")
    void sequential(String line) throws IOException {
        var f = line.split(" ");
        var bitstream = new ByteArrayOutputStream();
        encode(f, 6 * 1275 + 12 - 1, bitstream);
        assertEquals(f[16], sha256(bitstream.toByteArray()), "bitstream of " + f[0]);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("goldens")
    @DisplayName("the public encoder emits the reference packets and the track decoder the reference samples")
    void publicApi(String line) throws Exception {
        var f = line.split(" ");
        var input = OpusMultistreamGoldenTest.input(f[1]);
        var channels = Integer.parseInt(f[3]);
        var encoder = new OpusEncoder(OpusMultistreamGoldenTest.options(f));
        assertEquals(OpusChannelMapping.AMBISONIC_PROJECTION, encoder.options().channelMapping());
        assertEquals((channels + 1) / 2, encoder.streamCount());
        var total = input.length / channels;
        var out = new ByteArrayOutputStream();
        var packets = new ArrayList<Packet>();
        if (f[15].equals("1")) {
            var frame = encoder.frameSize();
            var interleaved = new short[frame * channels];
            var packet = new byte[encoder.streamCount() * 1500];
            long coded = 0;
            long target = (long) total + encoder.delay();
            while (coded < target) {
                for (var i = 0; i < frame * channels; i++) {
                    var sample = coded * channels + i;
                    interleaved[i] = sample < (long) total * channels ? input[(int) sample] : 0;
                }
                var length = encoder.encode(interleaved, 0, frame, packet, 0, packet.length);
                OpusMultistreamGoldenTest.writeInt(out, length);
                OpusMultistreamGoldenTest.writeInt(out, encoder.finalRange());
                out.write(packet, 0, length);
                packets.add(new Packet(0, java.util.Arrays.copyOf(packet, length), coded, coded, frame, true));
                coded += frame;
            }
        } else {
            var random = new java.util.Random(total);
            var position = 0;
            Throwing.Consumer<Packet> sink = packet -> {
                packets.add(packet);
                OpusMultistreamGoldenTest.writeInt(out, packet.data().length);
                OpusMultistreamGoldenTest.writeInt(out, encoder.finalRange());
                out.writeBytes(packet.data());
            };
            while (position < total) {
                var count = Math.min(total - position, 1 + random.nextInt(3000));
                var planes = new float[channels][count];
                for (var c = 0; c < channels; c++) {
                    for (var i = 0; i < count; i++) {
                        planes[c][i] = (1.0f / 32768) * input[(position + i) * channels + c];
                    }
                }
                Codecs.encode(encoder, new AudioBuffer(encoder.layout(), encoder.sampleRate(), planes, count), sink);
                position += count;
            }
            Codecs.finish(encoder, sink);
        }
        assertEquals(f[16], sha256(out.toByteArray()), "public bitstream of " + f[0]);
        // The track decoder drops the pre-skip and otherwise equals the reference decode.
        var rate = Integer.parseInt(f[2]);
        var head = encoder.codecConfig().orElseThrow();
        var decoder = new OpusDecoder(track(head, rate), OpusDecoderOptions.builder().sampleRate(rate).build());
        var skip = (long) OpusHead.parse(head, MediaLimits.DEFAULT).preSkip() * rate / 48000;
        assertEquals(encoder.delay(), skip);
        var digest = sha256Digest();
        var reference = new OpusDecoder(track(head, rate), OpusDecoderOptions.builder().sampleRate(rate).build());
        var pcm = new float[5760 * channels];
        var bytes = ByteBuffer.allocate(4 * pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        var expected = sha256Digest();
        long produced = 0;
        for (var packet : packets) {
            var samples = reference.decode(packet.data(), 0, packet.data().length, pcm, 0, 5760);
            var from = (int) Math.max(0, Math.min(samples, skip - produced));
            produced += samples;
            bytes.clear();
            bytes.asFloatBuffer().put(pcm, from * channels, (samples - from) * channels);
            expected.update(bytes.array(), 0, 4 * (samples - from) * channels);
            Codecs.decode(decoder, packet, buffer -> {
                var interleaved = ByteBuffer.allocate(4 * channels * buffer.frames()).order(ByteOrder.LITTLE_ENDIAN);
                for (var i = 0; i < buffer.frames(); i++) {
                    for (var c = 0; c < channels; c++) {
                        interleaved.putFloat(buffer.plane(c)[i]);
                    }
                }
                digest.update(interleaved.array());
            });
        }
        assertTrue(skip > 0);
        assertArrayEquals(expected.digest(), digest.digest(), "track decode of " + f[0]);
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new AssertionError(exception);
        }
    }

    @ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.CsvSource({
            "xiph-opus-slsgjkl-family3.opus, 9, 5, 4, 3050, 13927, 13369920, e304f0fe5984123f9987e3413a95fbd8fa6a93c60830ab14ec568ea93d84977a",
            "xiph-opus-haydn-trio-family3.opus, 4, 2, 2, 0, 46247, 44397120, 19502489fb8b46bc88fb8a7b76354f446f851d4f7342a6f461db7f824f6ccbfb"})
    @DisplayName("decodes real family 3 files, second and first order, to the samples of libopus's projection decoder")
    void realFiles(String name, int channels, int streams, int coupled, int gain, int packetCount, long samples,
                   String sha256) throws IOException, MediaException.Malformed, MediaException {
        // the reference: tools/testdata/opus-oracle msdec with the file's demixing matrix and output gain (proj,
        // 48 kHz, f32) over its packets, untrimmed; every sample of every packet, in coded channel order
        // (projfile_goldens.py prints these lines)
        var stream = OggOpusIO.read(com.github.auties00.smalt.testkit.Fixtures.read(
                com.github.auties00.smalt.testkit.Conformance.vector(name)));
        var head = OpusHead.parse(stream.head(), MediaLimits.DEFAULT);
        assertEquals(3, head.mappingFamily());
        assertEquals(channels, head.channels());
        assertEquals(streams, head.streamCount());
        assertEquals(coupled, head.coupledCount());
        assertEquals(gain, head.outputGain());
        assertEquals(packetCount, stream.packets().size());
        var decoder = new OpusDecoder(track(stream.head(), 48000), OpusDecoderOptions.builder().sampleRate(48000).build());
        assertEquals(channels, decoder.layout().channels());
        var pcm = new float[5760 * channels];
        var decoded = ByteBuffer.allocate(4 * pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        var digest = sha256Digest();
        long total = 0;
        for (var p : stream.packets()) {
            var n = decoder.decode(p, 0, p.length, pcm, 0, 5760);
            decoded.clear();
            decoded.asFloatBuffer().put(pcm, 0, n * channels);
            digest.update(decoded.array(), 0, 4 * n * channels);
            total += n;
        }
        assertEquals(samples, total, "samples per channel");
        assertEquals(sha256, HexFormat.of().formatHex(digest.digest()), "libopus projection decode of " + name);
    }
}
