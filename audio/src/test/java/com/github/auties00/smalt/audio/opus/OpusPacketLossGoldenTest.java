package com.github.auties00.smalt.audio.opus;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.header.VorbisChannelOrder;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the per-packet decoding of multistream and projection streams against libopus 1.6.1 over lossy packet
 * traces: packets dropped by a fixed rule are concealed, or rebuilt from the in-band FEC of the next packet, and
 * the interleaved output (float, or 16-bit soft-clipped) must equal, sample for sample, that of
 * {@code opus_multistream_decode(_float)} or {@code opus_projection_decode(_float)} driven the same way by
 * {@code tools/testdata/opus-oracle/msdec.c}. The reference hashes come from
 * {@code tools/testdata/opus-oracle/traces.py}; the packets are re-encoded by Smalt and checked against the
 * reference bitstream first.
 */
class OpusPacketLossGoldenTest {
    /**
     * The encoder configurations of the traces, in the fields of {@link OpusMultistreamGoldenTest#GOLDENS}.
     */
    private static final Map<String, String> CONFIGS = Map.of(
            "s51_256", "surround6_4 48000 6 1 audio 256000 vbr 10 20000 auto auto 0 0 0 0",
            "s51_voip32_fec", "surround6_4 48000 6 1 voip 32000 vbr 9 20000 voice auto 1 10 1 0",
            "d6", "surround6_4 48000 6 255 audio 192000 vbr 10 20000 auto auto 0 0 0 0",
            "d4_wb_voip_fec", "surround4_4 16000 4 255 voip 48000 vbr 10 20000 voice wb 1 15 0 0",
            "amb6", "surround6_4_nolfe 48000 6 2 audio 160000 vbr 10 20000 auto auto 0 0 0 0",
            "p4_128", "amb4_4 48000 4 3 audio 128000 vbr 10 20000 auto auto 0 0 0 0",
            "p4_voip_dtx", "amb4_4 48000 4 3 voip 32000 vbr 10 20000 auto auto 1 20 1 0",
            "p9_voip_fec", "amb9_2 16000 9 3 voip 72000 vbr 10 20000 voice auto 1 10 0 0",
            "p6_40ms_fec", "amb6_4 48000 6 3 voip 64000 vbr 10 40000 voice auto 1 15 0 0");

    /**
     * Name, configuration, decoding rate, FEC, loss percent, loss seed, output format, SHA-256 of the libopus
     * bitstream, SHA-256 of the libopus decoder output in coded channel order.
     */
    static final String[] TRACES = {
            "t_s51_fec_f32 s51_voip32_fec 48000 1 20 3 f32 61eb53335757c184076df5168ff315d2df8036470f470d7f2650fa46349b35e5 2e647b9d5b50392950fb132be61cbf7fc5fb04d9a3f5583076c843645dd045b1",
            "t_s51_fec_s16 s51_voip32_fec 48000 1 20 3 s16 61eb53335757c184076df5168ff315d2df8036470f470d7f2650fa46349b35e5 8c2a4f1b49a56af6fbac6c2cd59c5c9c79940d50ecace32c5715e7bed920af44",
            "t_s51_fec_16k s51_voip32_fec 16000 1 20 3 f32 61eb53335757c184076df5168ff315d2df8036470f470d7f2650fa46349b35e5 bd500db9966538e7a8bc0b2baeea69f7eb4f36fb0e570c9b833c5d232c7a8893",
            "t_s51_plc_f32 s51_256 48000 0 15 11 f32 196ac67f284843d3bb6fdd64839ee46f2a38c213c5acd0909a4d44a3ab7c6319 436fa8c14e9358c929ceccdd5e2ef19809f2e0299a78e29ee160d4a44de1c506",
            "t_s51_s16 s51_256 48000 0 0 0 s16 196ac67f284843d3bb6fdd64839ee46f2a38c213c5acd0909a4d44a3ab7c6319 29cc5c2fc81c6e36f0172f7a75255c6459fda30ff4131d60d0c42174c222215f",
            "t_d6_plc_s16 d6 48000 0 25 7 s16 48cffc39774befa79aed4365905aab186f893497ba0c19157587275df4add631 3c1c1cd9e2fdfbdd28d30a032d482e6c3a97edb9f4b371671511b30ab630c6a2",
            "t_d4_fec_f32 d4_wb_voip_fec 16000 1 25 1 f32 acbfc76f60f1735aca5dc0caa8bf284a76a6e5764781eb005e2883289f2f51ba 63f128b73b0eb884e1ebe91b466750d130e42f44224daf3710baf273f55f02da",
            "t_amb6_plc_f32 amb6 24000 0 10 4 f32 64569378b1873027c8338e5b66f61f19abd957e7d81e1efad210271872fc86b3 87e33c620aa1d77f32d01c3e7feff35ad30dd5a9b82379a7ebeb334d38bf58fb",
            "t_p4_plc_f32 p4_128 48000 0 15 2 f32 51872e564b2adbdffb4f65738342735b2964d68d441b9d2a045e111cb4ad969d 4dd9fd376d084ff2a7f25982fb36f76f8f7cbd39e8cb4d411aa48f6f6b96e837",
            "t_p4_s16 p4_128 48000 0 0 0 s16 51872e564b2adbdffb4f65738342735b2964d68d441b9d2a045e111cb4ad969d 564dabc35b3308d9bc8370eb98b683299666b9611489b1918fe11305e7a3222e",
            "t_p4dtx_fec_s16 p4_voip_dtx 48000 1 20 9 s16 f7c2e0fe4f91bf88bcd35d9b1a769f8447fe48fda67ec04faa496da943d1f7f9 ab140adc6c002d22e37bd8f67b7f17928605651c07b9b1f285b8394f4c7a49b0",
            "t_p9_fec_f32 p9_voip_fec 16000 1 20 5 f32 5fc0fb425fef4e36d82eb724cff722de3a931151aa442bb789b4d21a1e933e3d 52694105a51c3a4e1aa38d4fba889724b5945898f68dc4483e53aa30f60113f2",
            "t_p9_fec_s16 p9_voip_fec 16000 1 20 5 s16 5fc0fb425fef4e36d82eb724cff722de3a931151aa442bb789b4d21a1e933e3d 411b4246da102715d4d50c5c531ab1d85dcf387f0f146214e8ec4e2a6a59281c",
            "t_p9_fec_8k p9_voip_fec 8000 1 30 6 f32 5fc0fb425fef4e36d82eb724cff722de3a931151aa442bb789b4d21a1e933e3d b5890ab8c6f5cc0a3345b28377b8faa12ed7edc8bdce12546375125d5860233c",
            "t_p6_fec_f32 p6_40ms_fec 48000 1 25 8 f32 bf5ecc54f9c1af76fd9bfcad1389d2a4ef4fbc95e9a76c97dec538941387b095 e2e6cb45836b50c25d9591637b7b903b3f46b05e0bc2923704eb0e65e289498d",
    };

    static Stream<String> traces() {
        return Stream.of(TRACES);
    }

    static boolean lost(int index, int percent, int seed) {
        return index > 0 && (index * 37 + seed) % 100 < percent;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("traces")
    @DisplayName("conceals and rebuilds lost packets like the libopus multistream and projection decoders")
    void lossTrace(String line) throws IOException, MediaException, InterruptedException {
        var t = line.split(" ");
        var f = (t[1] + " " + CONFIGS.get(t[1])).split(" ");
        var bitstream = new ByteArrayOutputStream();
        List<byte[]> packets = OpusProjectionGoldenTest.encode(f, 6 * 1275 + 12 + 2, bitstream);
        assertEquals(t[7], OpusProjectionGoldenTest.sha256(bitstream.toByteArray()), "bitstream of " + t[1]);
        var head = new OpusEncoder(OpusMultistreamGoldenTest.options(f)).codecConfig().orElseThrow();
        var rate = Integer.parseInt(t[2]);
        var decoder = new OpusDecoder(OpusProjectionGoldenTest.track(head, rate),
                OpusDecoderOptions.builder().sampleRate(rate).build());
        var channels = decoder.layout().channels();
        var family = Integer.parseInt(f[4]);
        var position = new int[channels];
        for (var v = 0; v < channels; v++) {
            position[v] = family == 1 ? VorbisChannelOrder.waveIndex(channels, v) : v;
        }
        var fec = t[3].equals("1");
        var percent = Integer.parseInt(t[4]);
        var seed = Integer.parseInt(t[5]);
        var s16 = t[6].equals("s16");
        var floats = new float[5760 * channels];
        var shorts = new short[5760 * channels];
        var out = ByteBuffer.allocate(4 * 5760 * channels).order(ByteOrder.LITTLE_ENDIAN);
        var digest = sha256();
        var recovered = 0;
        for (var i = 0; i < packets.size(); i++) {
            var packet = packets.get(i);
            int samples;
            if (lost(i, percent, seed)) {
                var span = OpusPackets.samples(packet, 0, packet.length, rate);
                if (fec && i + 1 < packets.size() && !lost(i + 1, percent, seed)) {
                    var next = packets.get(i + 1);
                    samples = s16 ? decoder.recover(next, 0, next.length, shorts, 0, span)
                            : decoder.recover(next, 0, next.length, floats, 0, span);
                    recovered++;
                } else {
                    samples = s16 ? decoder.conceal(shorts, 0, span) : decoder.conceal(floats, 0, span);
                }
                assertEquals(span, samples, "span of lost packet " + i);
            } else {
                samples = s16 ? decoder.decode(packet, 0, packet.length, shorts, 0, 5760)
                        : decoder.decode(packet, 0, packet.length, floats, 0, 5760);
            }
            out.clear();
            for (var n = 0; n < samples; n++) {
                for (var v = 0; v < channels; v++) {
                    var index = n * channels + position[v];
                    if (s16) {
                        out.putShort(shorts[index]);
                    } else {
                        out.putFloat(floats[index]);
                    }
                }
            }
            digest.update(out.array(), 0, out.position());
        }
        assertEquals(fec && percent > 0, recovered > 0, "packets rebuilt from FEC");
        assertEquals(t[8], java.util.HexFormat.of().formatHex(digest.digest()), "decode of " + t[0]);
    }

    @Test
    @DisplayName("produces spans longer than 120 ms and rebuilds from a packet longer than the span")
    void longSpans() throws IOException, MediaException, InterruptedException {
        var f = ("p9_voip_fec " + CONFIGS.get("p9_voip_fec")).split(" ");
        var packets = OpusProjectionGoldenTest.encode(f, 6 * 1275 + 12 + 2, new ByteArrayOutputStream());
        var head = new OpusEncoder(OpusMultistreamGoldenTest.options(f)).codecConfig().orElseThrow();
        var decoder = new OpusDecoder(OpusProjectionGoldenTest.track(head, 16000),
                OpusDecoderOptions.builder().sampleRate(16000).build());
        var pcm = new float[16000 * 9];
        for (var i = 0; i < 10; i++) {
            decoder.decode(packets.get(i), 0, packets.get(i).length, pcm, 0, 1920);
        }
        assertEquals(4000, decoder.conceal(pcm, 0, 4000));
        assertEquals(4000, decoder.lastPacketDuration());
        assertEquals(3200, decoder.recover(packets.get(10), 0, packets.get(10).length, pcm, 0, 3200));
        assertEquals(3200, decoder.lastPacketDuration());
        // A 10 ms span cannot hold the 20 ms copy: the span is concealed whole.
        var rebuilt = new OpusDecoder(OpusProjectionGoldenTest.track(head, 16000),
                OpusDecoderOptions.builder().sampleRate(16000).build());
        var concealed = new OpusDecoder(OpusProjectionGoldenTest.track(head, 16000),
                OpusDecoderOptions.builder().sampleRate(16000).build());
        var expected = new float[160 * 9];
        var actual = new float[160 * 9];
        for (var i = 0; i < 10; i++) {
            rebuilt.decode(packets.get(i), 0, packets.get(i).length, pcm, 0, 1920);
            concealed.decode(packets.get(i), 0, packets.get(i).length, pcm, 0, 1920);
        }
        assertEquals(160, rebuilt.recover(packets.get(10), 0, packets.get(10).length, actual, 0, 160));
        assertEquals(160, concealed.conceal(expected, 0, 160));
        assertArrayEquals(expected, actual);
        assertThrows(IllegalArgumentException.class, () -> decoder.conceal(pcm, 0, 100));
        assertThrows(IllegalArgumentException.class, () -> decoder.decode(packets.get(11), 0, packets.get(11).length,
                pcm, 0, 160));
        assertThrows(IndexOutOfBoundsException.class, () -> decoder.conceal(new float[320 * 9 - 1], 0, 320));
    }

    @Test
    @DisplayName("routes the channels of a single stream through a mapping table that is not the identity")
    void singleStreamMapping() throws Exception {
        var encoder = new OpusEncoder(OpusEncoderOptions.builder().format(48000, 2).bitrate(128000).build());
        var planes = OpusMultistreamApiTest.tones(com.github.auties00.smalt.audio.ChannelLayout.STEREO, 48000, 9600);
        var packets = OpusMultistreamApiTest.encode(encoder, planes);
        var plain = new OpusDecoder(OpusProjectionGoldenTest.track(encoder.codecConfig().orElseThrow(), 48000));
        var swapped = new OpusDecoder(OpusProjectionGoldenTest.track(
                new OpusHead(1, 2, 312, 48000, 0, 1, 1, 1, new int[]{1, 0}).toBytes(), 48000));
        var muted = new OpusDecoder(OpusProjectionGoldenTest.track(
                new OpusHead(1, 3, 312, 48000, 0, 255, 1, 1, new int[]{0, 255, 1}).toBytes(), 48000));
        var reference = new float[960 * 2];
        var actual = new float[960 * 2];
        var three = new short[960 * 3];
        var shorts = new short[960 * 2];
        var plainShorts = new OpusDecoder(OpusProjectionGoldenTest.track(encoder.codecConfig().orElseThrow(), 48000));
        for (var packet : packets) {
            var data = packet.data();
            assertEquals(960, plain.decode(data, 0, data.length, reference, 0, 960));
            assertEquals(960, swapped.decode(data, 0, data.length, actual, 0, 960));
            assertEquals(960, muted.decode(data, 0, data.length, three, 0, 960));
            plainShorts.decode(data, 0, data.length, shorts, 0, 960);
            for (var i = 0; i < 960; i++) {
                assertEquals(reference[2 * i], actual[2 * i + 1]);
                assertEquals(reference[2 * i + 1], actual[2 * i]);
                assertEquals(shorts[2 * i], three[3 * i]);
                assertEquals(0, three[3 * i + 1]);
                assertEquals(shorts[2 * i + 1], three[3 * i + 2]);
            }
        }
    }

    private static java.security.MessageDigest sha256() {
        try {
            return java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new AssertionError(exception);
        }
    }
}
