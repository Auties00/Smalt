package com.github.auties00.smalt.audio.opus;

import com.github.auties00.smalt.testkit.Caches;
import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.opus.internal.OpusDefines;
import com.github.auties00.smalt.audio.opus.internal.OpusStreamEncoder;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.track.Packet;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks that the encoder is bit-exact with the libopus 1.6.1 reference: for each configuration
 * the SHA-256 of the packets and final ranges (in {@code opus_demo} bitstream form) must equal the
 * hash produced by the reference C library (float build without SIMD, {@code opus_encode_float}
 * with the same controls and the same silence padding) on the same input.
 *
 * <p>The inputs are cut from the decoded RFC 8251 test vectors with integer operations only, so
 * they are identical on every machine: speech from {@code testvector03}, music from
 * {@code testvector07} and {@code testvector11}, decimated by sample picking to the lower rates,
 * plus concatenated and alternating speech/music signals that force mode transitions.
 * {@code tools/testdata/opus-oracle/opus_encoder_goldens.py} writes these inputs ({@code gen.py}) and prints the
 * lines below from the {@code msenc.c} harness.
 */
class OpusEncoderGoldenTest {
    /** Name, input, rate, channels, application, bitrate, mode, complexity, frame us, signal, max bandwidth, SHA-256. */
    private static final String[] GOLDENS = {
            "voicenote speech16k 16000 1 voip 16000 vbr 10 20000 auto auto ad0ab7f016d5e0ebdf0b215a85d111c0ac0072814cb13af9c555644be0cb913a",
            "music128 music48k 48000 2 audio 128000 vbr 10 20000 auto auto 8132dac1eb50a25099e372e3dea6a9dd032d2b09bea9bba50ec86ed429d17e94",
            "music96 music48k 48000 2 audio 96000 vbr 10 20000 auto auto dacbd5c2da19978e9e620e6da850dde24682e7ca81af1fd7df68782245b0682b",
            "lowdelay32 music48k_mono 48000 1 lowdelay 32000 vbr 10 20000 auto auto 12890d7c2b806650f52c229afffba922e2722176b6ddbd1217c0ed1ba77f12d7",
            "hybrid32 speech48k 48000 1 voip 32000 vbr 10 20000 auto auto 87c50bdb4361cf7d7e39a564912d0cdb02ea0a10de4ca6602e841ed569c5696a",
            "hybrid_stereo48 music48k 48000 2 audio 48000 vbr 10 20000 auto auto 5e8bcc9a303b8258e5f0a2c6eaf819a6c5ec67bba684c2ccc842a7f57e9fed33",
            "cbr24 speech16k 16000 1 voip 24000 cbr 5 20000 auto auto 47360a2b00ad0f515f2ccb8fb4215a420282fd43f4d3e636e2731b7f15214a2c",
            "cvbr64 music48k 48000 2 audio 64000 cvbr 8 10000 auto auto a003f728c220aa7cafd75e79694af146daf068248b0aea283279062865abbaf9",
            "silk60 speech16k 16000 1 voip 12000 vbr 10 60000 auto auto f3a11d3bc6a49ad6760925a1e909181509fcc39862ac96c41e91e865d93a5b67",
            "celt40 music48k 48000 2 audio 96000 vbr 10 40000 auto auto b1f2c6ad24f7ef17d61722aa820c8c4cbd2d6ca5b890971fe152fc1541e154c8",
            "celt2_5 music48k 48000 2 audio 128000 vbr 10 2500 auto auto 655a605bba591d5ff6ee85c31ecd578613527ec145373083c3202bbe31c784b5",
            "lowdelay5 speech48k 48000 1 lowdelay 64000 cbr 10 5000 auto auto ca8e1559c7e8f60fbd48ec86dd0a6aa6b053b250212439a15f427189ce092fe3",
            "c0 speech24k 24000 1 voip 20000 vbr 0 20000 auto auto 19eb498b215b41c56553f0d3094f6c8a76504dc0892959cc8f7d67ccc5e7c938",
            "c3 speech24k 24000 1 voip 20000 vbr 3 20000 auto auto e1de4f8e08d5c59df42e47acc50ec1ca93810e7213844a8f6cf77e2b201b589f",
            "c6 speech24k 24000 1 voip 20000 vbr 6 20000 auto auto d6385664a5cf19b4130eac6aa1d2b831ecbea5b732e22dc9916bc1b8b854d8c9",
            "nb8k speech8k 8000 1 voip 8000 vbr 10 20000 auto auto a814c6bbbf2bddb31f5f12721031458cf716aaab685b1d8184d30c61aceaa2a5",
            "mb12k speech12k 12000 1 voip 12000 vbr 10 20000 auto auto 954a677b7fa013bc223c49e0486abbe7a7c28c7577f9fd77c149eb7d32b794ca",
            "silk120 speech16k 16000 1 voip 16000 vbr 10 120000 auto auto fae2009f58005abf4cfe1c0584da37ee2f502679452dc74c636c97235e859081",
            "silk100 speech16k 16000 1 voip 16000 vbr 10 100000 auto auto 636676b89390d8c20eda6c0d6283faf1604b9b7fe27b2e1fab80f21016845836",
            "stereo16k speech16k_stereo 16000 2 voip 24000 vbr 10 20000 auto auto 9f94ba866000a99b99a9630bd0441b73aa217761214bc73760f8623577b4ba8a",
            "music_wb music48k 48000 2 audio 64000 vbr 10 20000 music wb c8b01c729991705070ca5c0fb650ad6589976c8d1c7e168e0c40f23b8bc55da4",
            "voice_hint music48k_mono 48000 1 audio 24000 vbr 9 20000 voice auto e9f6ca3b1e2978f30a5680da0b4e0e22fb01b7668cf5546e44c228cbef8d9efa",
            "mixed_audio32 mixed48k 48000 1 audio 32000 vbr 10 20000 auto auto c1181d6bf586cc3804aa69e5b8d4f44dc550cdbebbe0dfcb25f0dedc44cddb69",
            "mixed_voip24 mixed48k 48000 1 voip 24000 vbr 10 20000 auto auto 10d90dbb7e73b4cc6451e99e7afc1aad3d0b230aac56b24ca84ff809179eaa90",
            "mixed_stereo40 mixed48k_stereo 48000 2 audio 40000 vbr 10 20000 auto auto ec2c75437a735fff75ac6ae236f7892c89c041edd3d6d19194d4be4efc49d05a",
            "mixed_audio20_10ms mixed48k 48000 1 audio 20000 vbr 10 10000 auto auto b15ea79b1b5d27b5a2f793ebd1e8690f0eaf8d231966861178a9b2f5695dd5b5",
            "alt_audio32 alt48k 48000 1 audio 32000 vbr 10 20000 auto auto bc531a3412acdb477f644c4c583ab1da2d1578ffe1aec315c675a8a12e079508",
            "alt_voip24_10ms alt48k 48000 1 voip 24000 vbr 10 10000 auto auto 8c78c5f8682f945d846864fc1efd44c4c99038365291c3811866381488fa13d8",
            "alt_voicenote alt16k 16000 1 voip 16000 vbr 10 20000 auto auto 6e5055130b0b69a1d641273614fd530cccbee848e5072ed3d961639907e5f8d9",
            "alt_stereo48 alt48k_stereo 48000 2 audio 48000 vbr 10 20000 auto auto d2677bf845d5f82e36a16bb7e21e61bd7f1aadeffadd731d1f99e797c01617dd",
            "alt_cbr40 alt48k 48000 1 audio 40000 cbr 10 20000 auto auto 9373dbbaf5eceeb5d1ca868d7b5ca04d80d19116b275932d94b3afc5fd4f4a8d",
            "alt_audio32_60ms alt48k 48000 1 audio 32000 vbr 10 60000 auto auto 2ccc7fe29a26b2bd69cb9e4412565fe690a69d270ec1f634dd7a3b98e5486936",
            "silk16 speech16k 16000 1 silk 16000 vbr 10 20000 auto auto bde012fa29d0f03e56fc312b204887f7905b026bcaad1a7468d6e518d674c3d4",
            "silk_mixed_stereo mixed48k_stereo 48000 2 silk 32000 vbr 10 20000 auto auto 6fe233da0e97fcddfd1af61fdc2f0d095a5703ad177080270133aa9a77c6e5f5",
            "silk_alt60 alt48k 48000 1 silk 24000 vbr 10 60000 auto auto c5c94b948915e65725ff3e942c71f70ca552dedd1f7893b2b2bf6b82c850ac01",
            "silk_cbr10 speech24k 24000 1 silk 20000 cbr 8 10000 auto auto 9912df9e2bb1c43977d0559f2c9d7a97dc630d6a675aaecc852a5481a17b64ce",
            "silk_music120 music48k_mono 48000 1 silk 12000 vbr 10 120000 auto auto ccd909c9226f1ff1c0c645614d52fa795c081d10dc1154a431cbe4ba10f06f0d",
            "celt_music music48k 48000 2 celt 96000 vbr 10 20000 auto auto 9390d45eb2fc46ba406cd8f18adcee96fde40955b0c0a098b6de556ba5bd8bd7",
            "celt_cbr5 speech48k 48000 1 celt 48000 cbr 10 5000 auto auto 859e13667149208684bd4e05e59ce50ae1597878923491b91ac26332c9b550b8",
            "celt_alt40 alt48k 48000 1 celt 32000 vbr 10 40000 auto auto d0d5909d4e13a5e27b52f55fa37213d2fa40d960de93fbe6f48434b43708c325",
    };

    private static final Map<String, short[]> INPUTS = new ConcurrentHashMap<>();

    static Stream<String> goldens() {
        return Stream.of(GOLDENS);
    }

    /** Parses a golden line into an encoder configuration. */
    static OpusEncoderOptions config(String[] f) {
        var application = switch (f[4]) {
            case "voip" -> OpusApplication.VOIP;
            case "audio" -> OpusApplication.AUDIO;
            case "silk" -> OpusApplication.RESTRICTED_SILK;
            case "celt" -> OpusApplication.RESTRICTED_CELT;
            default -> OpusApplication.RESTRICTED_LOWDELAY;
        };
        var mode = switch (f[6]) {
            case "vbr" -> OpusBitrateMode.VBR;
            case "cvbr" -> OpusBitrateMode.CONSTRAINED_VBR;
            default -> OpusBitrateMode.CBR;
        };
        var signal = switch (f[9]) {
            case "voice" -> OpusSignal.VOICE;
            case "music" -> OpusSignal.MUSIC;
            default -> OpusSignal.AUTO;
        };
        var bandwidth = switch (f[10]) {
            case "nb" -> OpusBandwidth.NARROWBAND;
            case "mb" -> OpusBandwidth.MEDIUMBAND;
            case "wb" -> OpusBandwidth.WIDEBAND;
            case "swb" -> OpusBandwidth.SUPERWIDEBAND;
            // "fb" and no restriction configure the encoder identically
            default -> OpusBandwidth.FULLBAND;
        };
        return OpusEncoderOptions.builder()
                .format(Integer.parseInt(f[2]), Integer.parseInt(f[3]))
                .application(application)
                .bitrate(Integer.parseInt(f[5]))
                .bitrateMode(mode)
                .complexity(Integer.parseInt(f[7]))
                .frameDurationMicros(Integer.parseInt(f[8]))
                .signal(signal)
                .maxBandwidth(bandwidth)
                .build();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("goldens")
    @DisplayName("produces the same packets and final ranges as the libopus reference")
    void bitExact(String line) throws Exception {
        var f = line.split(" ");
        var config = config(f);
        var input = input(f[1]);
        var encoder = new OpusStreamEncoder(config.sampleRate(), config.channels(), config.application().code());
        configure(encoder, config);
        var channels = config.channels();
        var frame = config.frameSize();
        var total = input.length / channels;
        var target = (long) total + encoder.lookahead();
        var buffer = new float[frame * channels];
        var packet = new byte[1275 * 6 + 7];
        var out = new ByteArrayOutputStream();
        var publicPackets = encodePublic(config, input);
        var index = 0;
        long coded = 0;
        long position = 0;
        while (coded < target && total > 0) {
            for (var i = 0; i < frame * channels; i++) {
                var sample = position * channels + i;
                buffer[i] = sample < (long) total * channels ? (1.0f / 32768) * input[(int) sample] : 0;
            }
            position += frame;
            var length = encoder.encodeFloat(buffer, 0, frame, packet, 0, packet.length);
            assertTrue(length > 0, "encode failed at packet " + index + ": " + length);
            writeInt(out, length);
            writeInt(out, encoder.finalRange());
            out.write(packet, 0, length);
            assertArrayEquals(java.util.Arrays.copyOf(packet, length), publicPackets.get(index).data(),
                    "public encoder packet " + index);
            coded += frame;
            index++;
        }
        assertEquals(index, publicPackets.size(), "packet count of the public encoder");
        var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(out.toByteArray()));
        assertEquals(f[11], digest, "bitstream of " + f[0]);
    }

    /** Encodes through the public API, feeding random chunk sizes to exercise the FIFO. */
    static List<Packet> encodePublic(OpusEncoderOptions config, short[] input) throws Exception {
        var encoder = new OpusEncoder(config);
        var channels = config.channels();
        var total = input.length / channels;
        var packets = new ArrayList<Packet>();
        var random = new Random(total);
        var position = 0;
        while (position < total) {
            var count = Math.min(total - position, 1 + random.nextInt(3000));
            var planes = new float[channels][count];
            for (var c = 0; c < channels; c++) {
                for (var i = 0; i < count; i++) {
                    planes[c][i] = (1.0f / 32768) * input[(position + i) * channels + c];
                }
            }
            Codecs.encode(encoder, new AudioBuffer(encoder.layout(), config.sampleRate(), planes, count), packets::add);
            position += count;
        }
        Codecs.finish(encoder, packets::add);
        return packets;
    }

    static void configure(OpusStreamEncoder encoder, OpusEncoderOptions config) {
        encoder.setBitrate(config.bitrate().getAsInt());
        encoder.setVbr(config.bitrateMode() != OpusBitrateMode.CBR);
        encoder.setVbrConstraint(config.bitrateMode() == OpusBitrateMode.CONSTRAINED_VBR);
        encoder.setComplexity(config.complexity());
        encoder.setSignal(switch (config.signal()) {
            case AUTO -> OpusDefines.OPUS_AUTO;
            case VOICE -> OpusDefines.OPUS_SIGNAL_VOICE;
            case MUSIC -> OpusDefines.OPUS_SIGNAL_MUSIC;
        });
        if (config.maxBandwidth() != OpusBandwidth.FULLBAND) {
            encoder.setMaxBandwidth(OpusDefines.OPUS_BANDWIDTH_NARROWBAND + config.maxBandwidth().ordinal());
        }
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        out.write(value >>> 24);
        out.write(value >>> 16);
        out.write(value >>> 8);
        out.write(value);
    }

    /** Returns one of the deterministic inputs, as interleaved 16-bit samples. */
    static short[] input(String name) throws IOException {
        return Caches.get(INPUTS, name, OpusEncoderGoldenTest::build);
    }

    private static short[] vector(int n) throws IOException {
        return OpusVectors.readPcm16(OpusVectors.directory().resolve(String.format("testvector%02d.dec", n)));
    }

    private static short[] take(short[] a, int div, int channels, int seconds) {
        var frames = a.length / 2;
        var n = Math.min(frames / div, seconds * 48000 / div);
        var out = new short[n * channels];
        for (var i = 0; i < n; i++) {
            var j = i * div;
            if (channels == 1) {
                out[i] = a[2 * j];
            } else {
                out[2 * i] = a[2 * j];
                out[2 * i + 1] = a[2 * j + 1];
            }
        }
        return out;
    }

    private static short[] concat(short[] a, short[] b) {
        var out = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static short[] build(String name) throws IOException {
        return switch (name) {
            case "speech16k" -> take(vector(3), 3, 1, 10);
            case "speech8k" -> take(vector(3), 6, 1, 10);
            case "speech12k" -> take(vector(3), 4, 1, 10);
            case "speech24k" -> take(vector(3), 2, 1, 10);
            case "speech48k" -> take(vector(3), 1, 1, 10);
            case "speech16k_stereo" -> take(vector(3), 3, 2, 10);
            case "music48k" -> take(vector(7), 1, 2, 10);
            case "music48k_mono" -> take(vector(7), 1, 1, 10);
            case "mixed48k" -> concat(input("speech48k"), input("music48k_mono"));
            case "mixed48k_stereo" -> {
                var speech = input("speech48k");
                var doubled = new short[speech.length * 2];
                for (var i = 0; i < speech.length; i++) {
                    doubled[2 * i] = speech[i];
                    doubled[2 * i + 1] = speech[i];
                }
                yield concat(doubled, input("music48k"));
            }
            case "alt48k" -> {
                var speech = vector(3);
                var music = vector(11);
                var chunk = 48000 * 2;
                var out = new short[5 * chunk];
                for (var k = 0; k < 5; k++) {
                    var source = k % 2 == 0 ? speech : music;
                    for (var i = 0; i < chunk; i++) {
                        var j = (k * chunk + i) % (source.length / 2);
                        out[k * chunk + i] = source[2 * j];
                    }
                }
                yield out;
            }
            case "alt16k" -> {
                var alt = input("alt48k");
                var out = new short[(alt.length + 2) / 3];
                for (var i = 0; i < out.length; i++) {
                    out[i] = alt[3 * i];
                }
                yield out;
            }
            case "alt48k_stereo" -> {
                var alt = input("alt48k");
                var out = new short[alt.length * 2];
                for (var i = 0; i < alt.length; i++) {
                    out[2 * i] = alt[i];
                    out[2 * i + 1] = (short) Math.floorDiv(-alt[i], 2);
                }
                yield out;
            }
            default -> throw new IllegalArgumentException(name);
        };
    }
}
