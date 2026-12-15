package com.github.auties00.smalt.audio.opus;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Caches;
import com.github.auties00.smalt.audio.opus.internal.OpusStreamEncoder;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the neural extensions of libopus 1.6.1 end to end against the build with {@code --enable-dred
 * --enable-osce} (generic C networks): the packets of encoders with Deep REDundancy must equal libopus's byte for
 * byte, and decoders of complexity 5 to 10 must reproduce, sample for sample, libopus's output over lossy traces
 * whose lost packets are concealed with the deep PLC, rebuilt from in-band FEC, or rebuilt from the DRED of the next
 * packet as {@code opus_demo} does, with LACE and NoLACE enhancing SILK speech at complexity 6 and from 7. A trace
 * below complexity 5 must reproduce the build without the extensions. With the OSCE bandwidth extension enabled,
 * decoders from complexity 4 at 48 kHz must reproduce that build with {@code OPUS_SET_OSCE_BWE(1)} and the two
 * later libopus fixes {@code build.py} applies (commits 228a0f8 and a186a19). The hashes come from
 * {@code tools/testdata/opus-oracle/dnn_goldens.py}, which drives {@code dnn.c} and {@code msdec.c}.
 */
class OpusDnnGoldenTest {
    /**
     * Name, input, rate, channels, application, bitrate, mode, complexity, frame duration, signal, maximum
     * bandwidth, FEC, expected loss, DTX, DRED duration in 10 ms frames, SHA-256 of the libopus bitstream.
     */
    static final String[] ENCODERS = {
            "e_dred48 speech48k 48000 1 voip 32000 cvbr 10 20000 auto auto 0 20 0 100 e6d29abeff251aaf9e0bb65f2725988fe902888322ba70377b0cd3589781bf92",
            "e_dred16_fec speech16k 16000 1 voip 40000 vbr 10 20000 auto auto 1 15 0 50 760c5360d0ec1d212b772e3c93b5a43a3b17b21c1410344c294b3b7983152727",
            "e_dred48_cbr40 speech48k 48000 1 voip 24000 cbr 10 40000 auto auto 0 25 0 100 907fb287f0003aee69d20528cba53e43693c4f73963b9efe86ba8aec4f4f6052",
            "e_dred16_st60 speech16k_stereo 16000 2 voip 32000 vbr 9 60000 voice auto 0 30 0 60 7fe12a023454b13760d670d1f23402fbf9e24a2534ab01a2fd5ceeecc7d5a475",
            "e_dred48_dtx speech48k 48000 1 voip 20000 vbr 10 20000 auto auto 0 20 1 100 b9d65aa3552db8d422d3e88bc4a890cd8b6fb0b508ed922c97d58357783faa07",
            "e_dred48_hyb40 speech48k 48000 1 audio 48000 cvbr 10 40000 auto auto 0 20 0 30 79bea243c9b139626069ef1fb39a253e9833e7d05957fce8048ae9a9cdf90b62",
            "e_dred12 speech12k 12000 1 voip 32000 vbr 10 20000 auto auto 0 20 0 40 daade0d952be70f8e76ab236ec2fa741f46d7c73305ef50c24b8c9c93edfe442",
            "e_dred8 speech8k 8000 1 voip 28000 vbr 10 10000 auto auto 0 25 0 104 5c01e99747693592b0189eb745311e2253332f3a174e71ed4a1ee0cefae52f74",
            "e_dred24 speech24k 24000 1 voip 40000 vbr 10 20000 auto auto 0 15 0 20 d9c080b94ae3a2e7663b938f26bbe72bd5af2f0627a68350a8708f056bb0861d",
            "e_plain16 speech16k 16000 1 voip 20000 vbr 10 20000 auto auto 1 15 0 0 d03c9d35ec9e5403f288dfd4435f85566fb16cd1ef57aa1b265ef0ba63e93758",
            "e_celt48 music48k_mono 48000 1 audio 48000 vbr 10 20000 auto auto 0 0 0 0 a4a04dbb8853fa94859332de0954f479475398c20c84c3b496754073432b2349",
            "e_celt48st music48k 48000 2 audio 96000 vbr 10 20000 auto auto 0 0 0 0 dacbd5c2da19978e9e620e6da850dde24682e7ca81af1fd7df68782245b0682b",
            "e_altwb alt48k 48000 1 audio 24000 vbr 10 20000 auto wb 0 0 0 0 191222879e65c9c4aef743be0c18dd6dfe5228fb6716048f57c5a091e03a306f",
            "e_altswb alt48k 48000 1 audio 20000 vbr 10 20000 auto swb 0 0 0 0 dd821ee471564d57bcacb4aac17087fb52850cc200779051db8a88f4a8d04465",
    };

    /**
     * Name, encoder configuration, decoding rate, complexity, loss percent, loss seed, mode, output format, SHA-256 of
     * the libopus decoder output, number of packets rebuilt from DRED.
     */
    static final String[] DECODERS = {
            "d_dred48_c5 e_dred48 48000 5 20 3 dred f32 31319da518179f14e61f0e0f4d4e67f136519c181d247e3ad9eaf2a5882f1232 99",
            "d_dred48_c7_s16 e_dred48 48000 7 20 3 dred s16 514bc45f1f50e00e5a884f27a21f8c4aaa6276820fb5d33d2522c268f7263636 99",
            "d_dred48_at16k e_dred48 16000 6 25 5 dred f32 4767189372dc9ff8c9f59f61132fa07734c9ce2b7fe7c3ad741684fed67c6832 124",
            "d_dred16_fec e_dred16_fec 16000 10 15 2 fec f32 970e6bcc5d3eaffb9d78609ca24b871f152211da6085b3b44052ef6431b40b87 0",
            "d_dred16_dred e_dred16_fec 16000 5 30 9 dred f32 74751c05695e47c78c7aee238779de3ca16097609979803cf46f0b7a3feba2c1 142",
            "d_dred48_cbr40 e_dred48_cbr40 48000 5 25 1 dred f32 14a4d6ebe67a9316fdaf60db2a3df6e62085b1d867f8f4e838a4d827cd487002 63",
            "d_dred16_st60 e_dred16_st60 16000 7 30 2 dred f32 f35c18feae0e7698bf20b828ab05927a1f7e6223ddb2ccf8df0bf08eefbf0bef 49",
            "d_dred48_dtx e_dred48_dtx 48000 5 20 6 dred f32 8bbf09b19d65c5cf91a0249b3edd8e424270c57ebb007a9dac93104e648c7aea 97",
            "d_dred48_hyb40 e_dred48_hyb40 48000 5 20 4 dred f32 f647796078b9431df930a0a9ee958272f24206668ed45db0eb07b781ecde344b 50",
            "d_dred12 e_dred12 12000 6 20 8 dred f32 7a464c890025aabffde384b8c46ce7ec41bb9d0daab3de94257b302e83777549 98",
            "d_dred8 e_dred8 8000 5 35 3 dred f32 5de57ae5911c8fec388080aea18af9726f2ab63bfd2653ed1a388e5e34205b0e 289",
            "d_dred24 e_dred24 24000 9 20 4 dred s16 03e98e328bc6597d79bb707e4ba064e2c48b710f62ac5c340cb25ee2c29bbbd7 99",
            "d_plc16 e_plain16 16000 5 15 2 plc f32 d54cb359306910d1b7a5b9daa97017b799cf4208b94ed74116d203ae5a15530d 0",
            "d_lace16 e_plain16 16000 6 0 0 plc f32 268792330f9d0bfb6d7200309a621404d7e6985ab3c30fa8519ba8a72ba376a1 0",
            "d_nolace16 e_plain16 16000 7 0 0 plc f32 3e0be0d82027dd4227ed683a6e7d7d50bb1311299e04eff3dbfaf1ef1519decf 0",
            "d_nolace16_loss e_plain16 16000 10 15 2 plc s16 590145e1760bf557f0a929f92c34e5cec693bd959fe5d626cc511b1499f0ca85 0",
            "d_nolace48 e_dred48 48000 8 0 0 plc f32 7e3393c24896e93f8cd77ba0cc282a4139191d003e845b70e50722f54c9b4104 0",
            "d_celt48 e_celt48 48000 5 15 4 plc f32 283df9e07cfdf2582a45dca3af80decca85f3bbe82fb95759ae18e622a419e1a 0",
            "d_celt48st e_celt48st 48000 5 15 7 plc f32 d6c001ef6f12eb805a0e3d9c4901e4cbb550516b594cb0765cabfe597222e577 0",
            "d_celt48st_c4 e_celt48st 48000 4 15 7 plc f32 b9f646fb757bf12b8cd15c96259fe944745bfcd7bde736094269f1dfbc93c21c 0",
    };

    /**
     * Name, encoder configurations joined by {@code +} whose packets are spliced in chunks, chunk length in packets
     * (0 for a single stream), decoding rate, complexity, loss percent, loss seed, mode, output format, SHA-256 of the
     * output of the libopus neural build with {@code OPUS_SET_OSCE_BWE(1)}, number of packets rebuilt from DRED. The
     * wideband SILK and CELT stream {@code e_altwb} switches between the two every two seconds, the splices add hybrid
     * and narrowband SILK neighbours, and {@code b_at24k} checks that the extension stays off below 48 kHz.
     */
    static final String[] BWE_DECODERS = {
            "b_wb_c4 e_altwb 0 48000 4 0 0 plc f32 579be56a325c2d9ec8e4be7bb7f416b38adccc8af88326a3c86d2d2c56e14ce9 0",
            "b_wb_c7_loss e_altwb 0 48000 7 15 3 plc f32 82710266f198d90b16a3ce36d53dcc03df56082f45003739b4c65a13a177ebda 0",
            "b_wb_c5_s16 e_altwb 0 48000 5 10 8 plc s16 b98279a26b6738922b8032615f0230ede250aba86e00451dca9b098475964eed 0",
            "b_splice e_altwb+e_altswb+e_dred8 7 48000 5 10 1 plc f32 e34e1ec1d86c870cdfa03dd81589dbf1db80844b6eb75f120dd7e76c16a07c2d 0",
            "b_splice_c4 e_altswb+e_altwb 5 48000 4 0 0 plc s16 662a0ea16145ffbc181f49368d1231ba2b7137c373ae7dda91344e325a46776b 0",
            "b_fec e_dred16_fec 0 48000 6 15 2 fec f32 07e70d0c1a893c5bc5b21ecb737d1be8e9665b1b16efe8339ae685e7990f6321 0",
            "b_dred e_dred16_fec 0 48000 5 30 9 dred f32 3374a135023dee95fc5228bf3ccebcd467fbf2ded49f5b83869a138a082676dd 142",
            "b_st60 e_dred16_st60 0 48000 7 20 2 plc f32 8afb0c590870c64f3b1fd7d282ba99c6df7eec9143f3496479895ea846146160 0",
            "b_at24k e_altwb 0 24000 7 10 3 plc f32 213ad9a3cb0fae29d8209a9717234fdd30073f78e3d4ea04bcca777d1022d467 0",
    };

    private static final Map<String, List<byte[]>> PACKETS = new ConcurrentHashMap<>();

    static Stream<String> encoders() {
        return Stream.of(ENCODERS);
    }

    static Stream<String> decoders() {
        return Stream.of(DECODERS);
    }

    static Stream<String> bweDecoders() {
        return Stream.of(BWE_DECODERS);
    }

    static String[] encoder(String name) {
        for (var line : ENCODERS) {
            if (line.startsWith(name + " ")) {
                return line.split(" ");
            }
        }
        throw new IllegalArgumentException(name);
    }

    static OpusEncoderOptions options(String[] f) {
        return OpusEncoderGoldenTest.config(f).toBuilder()
                .inbandFec(f[11].equals("1"))
                .packetLossPercent(Integer.parseInt(f[12]))
                .dtx(f[13].equals("1"))
                .dredDurationMillis(10 * Integer.parseInt(f[14]))
                .build();
    }

    /** Encodes a configuration with the stream encoder, as dnn.c "enc" does, into opus_demo form. */
    static List<byte[]> encode(String[] f, ByteArrayOutputStream bitstream) throws IOException {
        var config = options(f);
        var input = OpusEncoderGoldenTest.input(f[1]);
        var encoder = new OpusStreamEncoder(config.sampleRate(), config.channels(), config.application().code());
        OpusEncoderGoldenTest.configure(encoder, config);
        if (config.inbandFec()) {
            encoder.setInbandFec(1);
        }
        if (config.packetLossPercent() != 0) {
            encoder.setPacketLossPerc(config.packetLossPercent());
        }
        if (config.dtx()) {
            encoder.setDtx(true);
        }
        encoder.setDredDuration(config.dredDurationMillis() / 10);
        var channels = config.channels();
        var frame = config.frameSize();
        var total = input.length / channels;
        var target = (long) total + encoder.lookahead();
        var buffer = new float[frame * channels];
        var packet = new byte[1276 * 6];
        var packets = new ArrayList<byte[]>();
        long position = 0;
        while (position < target) {
            for (var i = 0; i < frame * channels; i++) {
                var sample = position * channels + i;
                buffer[i] = sample < (long) total * channels ? (1.0f / 32768) * input[(int) sample] : 0;
            }
            position += frame;
            var length = encoder.encodeFloat(buffer, 0, frame, packet, 0, packet.length);
            assertTrue(length > 0, "encode failed at packet " + packets.size() + ": " + length);
            if (bitstream != null) {
                writeInt(bitstream, length);
                writeInt(bitstream, encoder.finalRange());
                bitstream.write(packet, 0, length);
            }
            packets.add(java.util.Arrays.copyOf(packet, length));
        }
        return packets;
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        out.write(value >>> 24);
        out.write(value >>> 16);
        out.write(value >>> 8);
        out.write(value);
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new AssertionError(exception);
        }
    }

    static List<byte[]> packets(String name) throws IOException {
        return Caches.get(PACKETS, name, key -> encode(encoder(key), null));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("encoders")
    @DisplayName("codes Deep REDundancy into the same packets as libopus")
    void encoderBitExact(String line) throws Exception {
        var f = line.split(" ");
        var bitstream = new ByteArrayOutputStream();
        var packets = encode(f, bitstream);
        PACKETS.putIfAbsent(f[0], packets);
        assertEquals(f[15], HexFormat.of().formatHex(sha256().digest(bitstream.toByteArray())), "bitstream of " + f[0]);
        var dred = Integer.parseInt(f[14]) > 0;
        var carrying = 0;
        for (var p : packets) {
            if (OpusPackets.hasDred(p, 0, p.length)) {
                carrying++;
            }
        }
        // Below 16 kHz libopus runs no tonality analysis; since 1.6 the SILK voice activity then marks the active
        // frames, so DRED is sent at every rate.
        assertEquals(dred, carrying > 0, "packets carrying DRED: " + carrying);
        var publicPackets = OpusEncoderGoldenTest.encodePublic(options(f), OpusEncoderGoldenTest.input(f[1]));
        assertEquals(packets.size(), publicPackets.size(), "packet count of the public encoder");
        for (var i = 0; i < packets.size(); i++) {
            assertArrayEquals(packets.get(i), publicPackets.get(i).data(), "public encoder packet " + i);
        }
    }

    static boolean lost(int index, int percent, int seed) {
        return index > 0 && (index * 37 + seed) % 100 < percent;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("decoders")
    @DisplayName("conceals, enhances and rebuilds from DRED like the libopus neural build")
    void decoderBitExact(String line) throws IOException, MediaException, InterruptedException {
        var t = line.split(" ");
        var channels = Integer.parseInt(encoder(t[1])[3]);
        var options = OpusDecoderOptions.builder().sampleRate(Integer.parseInt(t[2])).channels(channels)
                .complexity(Integer.parseInt(t[3])).build();
        decode(t[0], packets(t[1]), options, Integer.parseInt(t[4]), Integer.parseInt(t[5]), t[6], t[7], t[8],
                Integer.parseInt(t[9]));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("bweDecoders")
    @DisplayName("extends wideband SILK speech to fullband like the libopus neural build with OPUS_SET_OSCE_BWE")
    void bandwidthExtensionBitExact(String line) throws IOException, MediaException, InterruptedException {
        var t = line.split(" ");
        var names = t[1].split("\\+");
        var streams = new ArrayList<List<byte[]>>();
        for (var name : names) {
            streams.add(packets(name));
        }
        var chunk = Integer.parseInt(t[2]);
        var packets = streams.getFirst();
        if (chunk != 0) {
            var count = streams.stream().mapToInt(List::size).min().orElseThrow();
            packets = new ArrayList<>();
            for (var i = 0; i < count; i++) {
                packets.add(streams.get((i / chunk) % streams.size()).get(i));
            }
        }
        var channels = Integer.parseInt(encoder(names[0])[3]);
        var options = OpusDecoderOptions.builder().sampleRate(Integer.parseInt(t[3])).channels(channels)
                .complexity(Integer.parseInt(t[4])).bandwidthExtension(true).build();
        decode(t[0], packets, options, Integer.parseInt(t[5]), Integer.parseInt(t[6]), t[7], t[8], t[9],
                Integer.parseInt(t[10]));
    }

    /**
     * Decodes a packet sequence as dnn.c "dec" does and checks the SHA-256 of the output and the number of packets
     * rebuilt from DRED.
     */
    private static void decode(String name, List<byte[]> packets, OpusDecoderOptions options, int percent, int seed,
                               String mode, String format, String sha256, int expectedRebuilt) throws MediaException, InterruptedException {
        var rate = options.sampleRate();
        var channels = options.channels().orElseThrow();
        var decoder = new OpusDecoder(options);
        var s16 = format.equals("s16");
        var max = rate / 1000 * 120 * 10;
        var floats = new float[max * channels];
        var shorts = new short[max * channels];
        var out = ByteBuffer.allocate(4 * max * channels).order(ByteOrder.LITTLE_ENDIAN);
        var digest = sha256();
        var dred = new OpusDred();
        var rebuilt = 0;
        var lostCount = 0;
        for (var i = 0; i < packets.size(); i++) {
            var packet = packets.get(i);
            if (lost(i, percent, seed)) {
                if (mode.equals("plc")) {
                    var span = OpusPackets.samples(packet, 0, packet.length, rate);
                    write(out, digest, s16, floats, shorts, channels,
                            s16 ? decoder.conceal(shorts, 0, span) : decoder.conceal(floats, 0, span));
                } else {
                    lostCount++;
                }
                continue;
            }
            if (lostCount > 0) {
                var duration = decoder.lastPacketDuration();
                var available = 0;
                if (mode.equals("dred")) {
                    available = dred.parse(packet, 0, packet.length, Math.min(48000, lostCount * duration), rate);
                }
                for (var fr = 0; fr < lostCount; fr++) {
                    int n;
                    if (mode.equals("fec") && fr == lostCount - 1 && OpusPackets.hasInbandFec(packet, 0, packet.length)) {
                        n = s16 ? decoder.recover(packet, 0, packet.length, shorts, 0, duration)
                                : decoder.recover(packet, 0, packet.length, floats, 0, duration);
                    } else if (available > 0) {
                        n = s16 ? decoder.recover(dred, (lostCount - fr) * duration, shorts, 0, duration)
                                : decoder.recover(dred, (lostCount - fr) * duration, floats, 0, duration);
                        rebuilt++;
                    } else {
                        n = s16 ? decoder.conceal(shorts, 0, duration) : decoder.conceal(floats, 0, duration);
                    }
                    write(out, digest, s16, floats, shorts, channels, n);
                }
                lostCount = 0;
            }
            write(out, digest, s16, floats, shorts, channels, s16 ? decoder.decode(packet, 0, packet.length, shorts, 0,
                    max) : decoder.decode(packet, 0, packet.length, floats, 0, max));
        }
        for (; lostCount > 0; lostCount--) {
            var duration = decoder.lastPacketDuration();
            write(out, digest, s16, floats, shorts, channels,
                    s16 ? decoder.conceal(shorts, 0, duration) : decoder.conceal(floats, 0, duration));
        }
        assertEquals(expectedRebuilt, rebuilt, "packets rebuilt from DRED in " + name);
        assertEquals(sha256, HexFormat.of().formatHex(digest.digest()), "decode of " + name);
    }

    private static void write(ByteBuffer out, MessageDigest digest, boolean s16, float[] floats, short[] shorts,
                              int channels, int samples) {
        out.clear();
        for (var i = 0; i < samples * channels; i++) {
            if (s16) {
                out.putShort(shorts[i]);
            } else {
                out.putFloat(floats[i]);
            }
        }
        digest.update(out.array(), 0, out.position());
    }

    /** One OSCE test bitstream decoded at one complexity, with libopus's result. */
    record OsceCase(String bitstream, int complexity, String sha256, int samples) {
        @Override
        public String toString() {
            return bitstream.substring(bitstream.lastIndexOf('/') + 1) + " at complexity " + complexity;
        }
    }

    static Stream<OsceCase> osce() throws IOException {
        return osceCases("osce-goldens.tsv");
    }

    static Stream<OsceCase> osceBwe() throws IOException {
        return osceCases("osce-bwe-goldens.tsv");
    }

    private static Stream<OsceCase> osceCases(String resource) throws IOException {
        try (var in = OpusDnnGoldenTest.class.getResourceAsStream(resource)) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).lines()
                    .filter(line -> !line.isBlank() && !line.startsWith("#"))
                    .map(line -> line.split("\t"))
                    .map(f -> new OsceCase(f[0], Integer.parseInt(f[1]), f[2], Integer.parseInt(f[3])))
                    .toList().stream();
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("osce")
    @DisplayName("decodes the OSCE test bitstreams of real speech as the libopus neural build does, LACE at 6 and NoLACE at 10")
    void osceBitExact(OsceCase test) throws IOException, MediaException, InterruptedException {
        decodeOsce(test, OpusDecoderOptions.builder().sampleRate(16000).channels(1).complexity(test.complexity())
                .build());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("osceBwe")
    @DisplayName("extends the OSCE test bitstreams of real speech to 48 kHz fullband as the libopus neural build does")
    void osceBandwidthExtensionBitExact(OsceCase test) throws IOException, MediaException, InterruptedException {
        decodeOsce(test, OpusDecoderOptions.builder().sampleRate(48000).channels(1).complexity(test.complexity())
                .bandwidthExtension(true).build());
    }

    private static void decodeOsce(OsceCase test, OpusDecoderOptions options) throws IOException, MediaException, InterruptedException {
        // the SILK wideband bitstreams of osce_testvectors_v0 (6, 12 and 24 kbit/s and switching, encoder
        // complexity 0 and 10) carry the encoder's final range of every packet, which the decoder must reproduce
        var file = com.github.auties00.smalt.testkit.Conformance.archive("opus-osce-v0-en-subset")
                .member("osce_testvectors_v0/" + test.bitstream());
        var packets = OpusVectors.readBit(file);
        var decoder = new OpusDecoder(options);
        var max = options.sampleRate() / 1000 * 120;
        var floats = new float[max];
        var out = ByteBuffer.allocate(4 * max).order(ByteOrder.LITTLE_ENDIAN);
        var digest = sha256();
        var samples = 0;
        for (var i = 0; i < packets.size(); i++) {
            var packet = packets.get(i);
            var n = decoder.decode(packet.data(), 0, packet.data().length, floats, 0, max);
            assertEquals(packet.finalRange(), decoder.finalRange(), "final range of packet " + i);
            write(out, digest, false, floats, null, 1, n);
            samples += n;
        }
        assertEquals(test.samples(), samples, "samples");
        assertEquals(test.sha256(), HexFormat.of().formatHex(digest.digest()), "decode of " + test);
    }
}
