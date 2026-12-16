package com.github.auties00.smalt.audio.aac;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.aac.AacTestSupport.Decoded;
import com.github.auties00.smalt.audio.aac.AacTestSupport.Stream;
import com.github.auties00.smalt.audio.aac.internal.AacKernels;
import com.github.auties00.smalt.audio.aac.internal.AudioSpecificConfig;
import com.github.auties00.smalt.audio.aac.internal.EncoderEngine;
import com.github.auties00.smalt.audio.aac.internal.OutputStage;
import com.github.auties00.smalt.audio.aac.internal.ProgramConfig;
import com.github.auties00.smalt.audio.aac.internal.drc.InBandFrames;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.simd.Simd;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.track.Packet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the downmix, MPEG-D DRC and loudness metadata of AAC against the Fraunhofer FDK AAC decoder, run as a black
 * box by {@code tools/testdata/aac-metadata-oracle.py} on streams of the FDK AAC encoder and on the streams of this
 * test, which the hosted test data pins ({@code aacmeta-*}).
 *
 * <p>The FDK streams carry the downmixing levels of the MPEG-4 ancillary data of ETSI TS 101 154 with the extension of
 * ISO/IEC 14496-3 Amd. 4 (levels A and B, global gains, LFE level) over every layout from 3/0 to 7.1, and the
 * {@code dynamic_range_info} and heavy compression value of a stereo program. The pinned streams are Smalt's encodes
 * with loudness, compression and downmix metadata, and stereo AAC LC encodes of the ISO/IEC 23003-4 conformance
 * audio whose fill elements carry the in-band {@code uniDrc()} payloads of the conformance bit streams, frame by frame
 * ({@code -Dsmalt.test.writeAacMetadata=DIR} writes them for the oracle script); Smalt's encodes are pinned once per
 * kernel shape, since a reduction of the 128-bit, 256-bit or scalar kernels may round its last bit otherwise. The FDK decoder decodes at 16 bits,
 * so the comparisons hold the decodes to an SNR the 16-bit rounding of the quiet passages bounds; a wrong mix level
 * or gain costs 20 dB or more. FDK AAC 2.0.3 does not apply the matrix mixdown of a program configuration element,
 * so that downmix is checked against the equations of ISO/IEC 14496-3 subclause 4.5.1.2.2 over this decoder's
 * multichannel output.
 */
@DisplayName("AAC downmix, MPEG-D DRC and loudness metadata")
class AacMetadataTest {
    static final int RATE = 48000;

    /**
     * The SNR in dB that a decode matching the FDK decoder's 16-bit decode reaches at least.
     */
    static final double ORACLE_SNR = 50;

    /**
     * The signal of tools/testdata/aac-metadata-oracle.py: one tone per channel at a level that steps every half
     * second through loud and quiet passages.
     */
    static float[][] signal(int channels, int seconds) {
        double[] levels = {0.4, 0.02, 0.15, 0.004, 0.3, 0.05};
        int[] frequencies = {440, 660, 880, 110, 1320, 1760, 2200, 2640};
        var planes = new float[channels][RATE * seconds];
        for (var channel = 0; channel < channels; channel++) {
            for (var n = 0; n < planes[channel].length; n++) {
                var level = levels[(int) ((n * 2L / RATE + channel) % levels.length)];
                planes[channel][n] = (float) (level * Math.sin(2 * Math.PI * frequencies[channel] * n / RATE));
            }
        }
        return planes;
    }

    record Encoded(byte[] config, List<byte[]> units) {
        Stream stream() {
            return new Stream(config, units, RATE, 0);
        }

        byte[] raw() {
            var out = new ByteArrayOutputStream();
            out.writeBytes(config);
            for (var element : units) {
                out.writeBytes(element);
            }
            return out.toByteArray();
        }

        String meta() {
            var meta = new StringBuilder("-dec_info_init:" + config.length + "\n-g_track_count:1\n-ia_mp4_stsz_entries:"
                    + units.size() + "\n-media_time_scale:" + RATE + "\n");
            units.forEach(unit -> meta.append("-ia_mp4_stsz_size:").append(unit.length).append('\n'));
            return meta.toString();
        }
    }

    static Encoded encode(AacEncoderOptions options, float[][] planes) throws Exception {
        var units = new ArrayList<byte[]>();
        try (var encoder = new AacEncoder(options)) {
            var buffer = new AudioBuffer(options.layout(), options.sampleRate(), planes, planes[0].length);
            Codecs.encode(encoder, buffer, packet -> units.add(packet.data()));
            Codecs.finish(encoder, packet -> units.add(packet.data()));
            return new Encoded(encoder.codecConfig().orElseThrow(), units);
        }
    }

    /**
     * Encodes stereo AAC LC whose frames carry one {@code uniDrc()} payload each, in a fill element after the channel
     * pair.
     */
    static Encoded encodeWithUniDrc(float[][] planes, List<InBandFrames.Payload> payloads) {
        return encodeWithUniDrc(planes, payloads, OutputStage.EXT_UNI_DRC);
    }

    /**
     * Encodes stereo AAC LC whose frames carry one payload each, under an extension type, in a fill element after the
     * channel pair; payloads of the same size under any type leave the coded channels the same.
     */
    static Encoded encodeWithUniDrc(float[][] planes, List<InBandFrames.Payload> payloads, int type) {
        var bitrate = 128000;
        var options = AacEncoderOptions.builder().format(RATE, ChannelLayout.STEREO).bitrate(bitrate).build();
        var engine = new EncoderEngine(RATE, 1024, options.coding(), bitrate, false, options.effectiveBandwidth(),
                AacKernels.INSTANCE);
        var units = new ArrayList<byte[]>();
        var length = planes[0].length;
        var needed = (length + 1024 + 1023) / 1024;
        var position = 0;
        while (engine.frames() < needed) {
            if (!engine.frameReady()) {
                var count = Math.min(engine.capacity(), length - position);
                if (count > 0) {
                    engine.push(planes, position, count);
                    position += count;
                } else {
                    engine.pad(engine.capacity());
                }
                continue;
            }
            var frame = (int) engine.frames();
            if (frame < payloads.size()) {
                var payload = payloads.get(frame);
                var extension = uniDrcExtension(payload.data(), payload.bits());
                extension[0] = (byte) (type << 4 | extension[0] & 0x0F);
                engine.setExtension(0, extension, 4 + payload.bits());
            }
            units.add(engine.encodeFrame());
        }
        return new Encoded(AudioSpecificConfig.lowComplexity(RATE, 2, 1024, null), units);
    }

    /**
     * Returns an {@code extension_payload} of type {@code EXT_UNI_DRC} around {@code uniDrc()} bits.
     */
    static byte[] uniDrcExtension(byte[] payload, int bits) {
        var data = new byte[(bits + 4 + 7) >> 3];
        data[0] = (byte) (OutputStage.EXT_UNI_DRC << 4);
        for (var i = 0; i < bits; i++) {
            if ((payload[i >> 3] & (0x80 >>> (i & 7))) != 0) {
                data[(i + 4) >> 3] |= (byte) (0x80 >>> ((i + 4) & 7));
            }
        }
        return data;
    }

    /**
     * The streams this test pins: Smalt's encodes with metadata and the MPEG-D DRC streams.
     */
    static Map<String, Encoded> pinnedStreams() throws Exception {
        var streams = new LinkedHashMap<String, Encoded>();
        streams.put("aacmeta-smalt-51-metadata", encode(AacEncoderOptions.builder()
                .format(RATE, ChannelLayout.SURROUND_5_1).bitrate(320000).programLoudness(-20)
                .dynamicRangeProfile(AacDynamicRangeProfile.FILM_STANDARD)
                .heavyCompressionProfile(AacDynamicRangeProfile.SPEECH)
                .downmixLevels(AacMixLevel.MINUS_6_DB, AacMixLevel.MINUS_1_5_DB).build(), signal(6, 3)));
        streams.put("aacmeta-smalt-he-loudness", encode(AacEncoderOptions.builder()
                .format(RATE, ChannelLayout.STEREO).bitrate(64000).profile(AacProfile.HE).programLoudness(-16)
                .samplePeak(-7.5).build(), signal(2, 3)));
        return streams;
    }

    /**
     * Returns the in-band payloads of an ISO/IEC 23003-4 conformance bit stream of the 2-channel 48 kHz noise.
     */
    static List<InBandFrames.Payload> conformancePayloads(String item) throws IOException, MediaException.Malformed {
        var bits = Fixtures.read(drcMember("bs-v1-" + item + "-uniDrc.bs"));
        return InBandFrames.split(bits, RATE, 2, 1024);
    }

    /**
     * Returns the 2-channel 48 kHz noise of the ISO/IEC 23003-4 conformance.
     */
    static float[][] conformanceAudio() throws IOException {
        return AacTestSupport.readWav(Fixtures.read(drcMember("audio-2ch-48000fs-16bit-noise.wav")));
    }

    /** Returns the path of a member of the DRC archive set, by file name. */
    static Path drcMember(String fileName) throws IOException {
        var archive = Conformance.archive("iso-23003-4-drc");
        for (var member : archive.members()) {
            if (member.substring(member.lastIndexOf('/') + 1).equals(fileName)) {
                return archive.member(member);
            }
        }
        return archive.member(fileName);
    }

    static Decoded decode(Stream stream, AacDecoderOptions options) throws Exception {
        try (var decoder = new AacDecoder(stream.track(), options)) {
            return AacTestSupport.decodeAll(decoder, stream.frames());
        }
    }

    static Stream vectorStream(String name) throws IOException {
        return AacTestSupport.parseRaw(Files.readAllBytes(Conformance.vector(name + ".raw")),
                Files.readString(Conformance.vector(name + ".meta"), StandardCharsets.US_ASCII));
    }

    static float[][] vectorWav(String name) throws IOException {
        return AacTestSupport.readWav(Files.readAllBytes(Conformance.vector(name)));
    }

    /**
     * Returns this decoder's settings that match a decoder variant of the oracle script.
     */
    static AacDecoderOptions variant(String variant) {
        var builder = AacDecoderOptions.builder();
        return switch (variant) {
            case "plain", "effect0" -> builder.build();
            case "stereo" -> builder.downmix(AacDownmix.STEREO).build();
            case "mono" -> builder.downmix(AacDownmix.MONO).build();
            case "light" -> builder.compression(AacCompression.LIGHT).targetLevel(80).build();
            case "heavy" -> builder.compression(AacCompression.HEAVY).targetLevel(80).build();
            case "norm96" -> builder.targetLevel(96).build();
            case "effect1" -> builder.drcEffect(AacDrcEffect.NIGHT).build();
            case "effect6" -> builder.drcEffect(AacDrcEffect.GENERAL_COMPRESSION).build();
            case "effect6norm96" -> builder.drcEffect(AacDrcEffect.GENERAL_COMPRESSION).targetLevel(96).build();
            default -> throw new IllegalArgumentException(variant);
        };
    }

    static void assertMatchesOracle(String stream, String variant) throws Exception {
        assertMatchesOracle(stream, variant, Double.NaN);
    }

    /**
     * Compares a decode with the FDK decoder's.
     *
     * @param programLoudness the program loudness the stream declares in its {@code uniDrc()} payloads and its
     * program reference level, or {@code NaN}: the FDK decoder ignores the former and normalizes with the latter, by
     * steps of {@code 2^(1/24)} (ISO/IEC 14496-3 subclause 4.5.2.7), where the MPEG-D DRC decoder normalizes by exact
     * decibels (ISO/IEC 23003-4), so the reference is rescaled by the difference; the FDK decoder also applies a
     * program reference level from the frame after the one that carries it, so its first block is not normalized, and
     * the comparison starts after the first two blocks the transform overlaps join
     */
    static void assertMatchesOracle(String stream, String variant, double programLoudness) throws Exception {
        var reference = vectorWav(stream + "." + variant + ".wav");
        var options = variant(variant);
        if (!Double.isNaN(programLoudness) && options.targetLevel().isPresent()) {
            var steps = options.targetLevel().getAsInt() + programLoudness * 4;
            var scale = (float) (Math.pow(10, -steps / 4 / 20) / Math.pow(2, -steps / 24));
            for (var plane : reference) {
                for (var i = 0; i < plane.length; i++) {
                    plane[i] = i < 2048 ? 0 : plane[i] * scale;
                }
            }
        }
        var decoded = decode(vectorStream(stream), options);
        if (!Double.isNaN(programLoudness) && options.targetLevel().isPresent()) {
            for (var plane : decoded.planes()) {
                Arrays.fill(plane, 0, Math.min(2048, plane.length), 0);
            }
        }
        assertEquals(reference.length, decoded.planes().length, stream + " " + variant + " channels");
        var snr = AacTestSupport.snr(reference, decoded.planes());
        assertTrue(snr >= ORACLE_SNR, stream + " " + variant + ": SNR " + snr + " dB against the FDK AAC decoder");
    }

    @Nested
    @DisplayName("downmix")
    class Downmix {
        @ParameterizedTest(name = "{0} {1}")
        @CsvSource({"aacmeta-fdk-51-default, stereo", "aacmeta-fdk-51-default, mono", "aacmeta-fdk-51-dvb, stereo",
                "aacmeta-fdk-51-dvb, mono", "aacmeta-fdk-51-dvbext, stereo", "aacmeta-fdk-51-dvbext, mono",
                "aacmeta-fdk-50-dvb, stereo", "aacmeta-fdk-30-dvb, stereo", "aacmeta-fdk-31-dvb, stereo",
                "aacmeta-fdk-61-dvbext, stereo", "aacmeta-fdk-71back-dvbext, stereo",
                "aacmeta-fdk-71back-dvbext, mono", "aacmeta-fdk-71front-dvbext, stereo",
                "aacmeta-fdk-71front, stereo"})
        @DisplayName("follows the ETSI TS 101 154 downmixing levels and their extension as the FDK AAC decoder does")
        void levels(String stream, String variant) throws Exception {
            assertMatchesOracle(stream, variant);
        }

        @ParameterizedTest(name = "matrix_mixdown_idx {0}, pseudo surround {1}")
        @CsvSource({"0, 0", "1, 0", "2, 0", "3, 0", "0, 1", "1, 1", "2, 1", "3, 1"})
        @DisplayName("applies the matrix mixdown of a program configuration element (ISO/IEC 14496-3 4.5.1.2.2)")
        void matrixMixdown(int index, int pseudo) throws Exception {
            var withProgram = withProgram(vectorStream("aacmeta-fdk-51-default"), index * 2 + pseudo);
            var multichannel = decode(withProgram, AacDecoderOptions.defaults());
            assertEquals(ChannelLayout.SURROUND_5_1, multichannel.layout());
            var stereo = decode(withProgram, AacDecoderOptions.builder().downmix(AacDownmix.STEREO).build());
            var mono = decode(withProgram, AacDecoderOptions.builder().downmix(AacDownmix.MONO).build());
            var a = new double[]{1 / Math.sqrt(2), 0.5, 1 / (2 * Math.sqrt(2)), 0}[index];
            var norm = 1 / (1 + 1 / Math.sqrt(2) + (pseudo == 1 ? 2 * a : a));
            var p = multichannel.planes();
            for (var i = 0; i < multichannel.frames(); i++) {
                double l = p[0][i];
                double r = p[1][i];
                var c = p[2][i] / Math.sqrt(2);
                double ls = p[4][i];
                double rs = p[5][i];
                var left = pseudo == 1 ? norm * (l + c - a * (ls + rs)) : norm * (l + c + a * ls);
                var right = pseudo == 1 ? norm * (r + c + a * (ls + rs)) : norm * (r + c + a * rs);
                assertEquals(left, stereo.planes()[0][i], 1e-5, "left at " + i);
                assertEquals(right, stereo.planes()[1][i], 1e-5, "right at " + i);
                assertEquals(left + right, mono.planes()[0][i], 2e-5, "mono at " + i);
            }
        }

        @Test
        @DisplayName("prefers the downmixing levels of the ancillary data to the matrix mixdown")
        void levelsBeforeMatrix() throws Exception {
            var withProgram = withProgram(vectorStream("aacmeta-fdk-51-dvb"), 2);
            var reference = vectorWav("aacmeta-fdk-51-dvb.stereo.wav");
            var decoded = decode(withProgram, AacDecoderOptions.builder().downmix(AacDownmix.STEREO).build());
            var snr = AacTestSupport.snr(reference, decoded.planes());
            assertTrue(snr >= ORACLE_SNR, "SNR " + snr + " dB against the FDK AAC decoder");
        }

        @Test
        @DisplayName("leaves a layout with no more channels than the downmix as it is, and reports the downmix layout")
        void layouts() throws Exception {
            var stereoStream = vectorStream("aacmeta-fdk-20-drc");
            var plain = decode(stereoStream, AacDecoderOptions.defaults());
            var stereo = decode(stereoStream, AacDecoderOptions.builder().downmix(AacDownmix.STEREO).build());
            assertEquals(ChannelLayout.STEREO, stereo.layout());
            for (var c = 0; c < 2; c++) {
                assertArrayEquals(plain.planes()[c], stereo.planes()[c]);
            }
            var mono = decode(stereoStream, AacDecoderOptions.builder().downmix(AacDownmix.MONO).build());
            assertEquals(ChannelLayout.MONO, mono.layout());
            for (var i = 0; i < plain.frames(); i++) {
                assertEquals(plain.planes()[0][i] + plain.planes()[1][i], mono.planes()[0][i], 1e-6);
            }
            var stream = vectorStream("aacmeta-fdk-51-default");
            try (var decoder = new AacDecoder(stream.track(),
                    AacDecoderOptions.builder().downmix(AacDownmix.STEREO).build())) {
                assertEquals(ChannelLayout.STEREO, decoder.layout());
                assertArrayEquals(new int[]{0, 1}, decoder.codedChannelOrder());
            }
        }

        /**
         * Returns a 5.1 stream of the FDK encoder (channel configuration 6) under an {@code AudioSpecificConfig} whose
         * program configuration element describes the same elements and signals a matrix mixdown.
         */
        static Stream withProgram(Stream stream, int matrixMixdown) {
            var program = new ProgramConfig(0, 1, 3,
                    List.of(new ProgramConfig.Element(false, 0), new ProgramConfig.Element(true, 0)), List.of(),
                    List.of(new ProgramConfig.Element(true, 1)), List.of(0), List.of(), 6, matrixMixdown);
            return new Stream(AudioSpecificConfig.lowComplexity(RATE, 0, 1024, program), stream.frames(), RATE, 0);
        }
    }

    @Nested
    @DisplayName("MPEG-D DRC")
    class MpegDrc {
        /**
         * The FDK AAC decoder (2.0.3) applies no MPEG-D DRC of an AAC stream, and no other decoder at hand does, so the
         * decode is checked against the MPEG-D DRC decoder that the ISO/IEC 23003-4 conformance verifies, run over
         * the blocks of a twin stream whose payloads of the same size are fill data, which leaves its channel elements
         * bit for bit the same: the output must be that decoder's processing of each block with the payload of its
         * frame, its delay taken out of the first block and emitted by the flush.
         */
        @ParameterizedTest(name = "bs-v1-{0}, {1}, target {2}")
        @CsvSource({"11, NONE, -1", "11, NIGHT, -1", "11, GENERAL_COMPRESSION, -1", "11, NONE, 96",
                "11, GENERAL_COMPRESSION, 96", "15, NIGHT, -1", "15, GENERAL_COMPRESSION, 124", "15, LIMITED, 64"})
        @DisplayName("applies the uniDrc() payloads of the fill elements as the conformance-verified DRC decoder does")
        void matchesDrcDecoder(String item, AacDrcEffect effect, int target) throws Exception {
            var payloads = conformancePayloads(item);
            var audio = conformanceAudio();
            var stream = encodeWithUniDrc(audio, payloads).stream();
            var twin = encodeWithUniDrc(audio, payloads, 1).stream();
            var builder = AacDecoderOptions.builder().drcEffect(effect).cutScale(0.75f).boostScale(0.5f);
            if (target >= 0) {
                builder.targetLevel(target);
            }
            var actual = decode(stream, builder.build());
            var plain = decode(twin, AacDecoderOptions.defaults());
            var drc = com.github.auties00.smalt.audio.aac.internal.drc.MpegDrcDecoder.aacInBand(RATE, 2, 1024,
                    target >= 0 ? -target / 4.0f : Float.NaN, AacDecoder.effectRequest(effect), 0.5f, 0.75f);
            var expected = new float[2][plain.frames() + 1024];
            var work = new float[2][1024];
            var blocks = plain.frames() / 1024;
            for (var block = 0; block <= blocks; block++) {
                for (var c = 0; c < 2; c++) {
                    if (block < blocks) {
                        System.arraycopy(plain.planes()[c], block * 1024, work[c], 0, 1024);
                    } else {
                        Arrays.fill(work[c], 0);
                    }
                }
                var payload = block < payloads.size() ? payloads.get(block) : null;
                drc.processInBand(work, block < blocks && payload != null ? payload.data() : null,
                        payload == null ? 0 : payload.bits());
                for (var c = 0; c < 2; c++) {
                    System.arraycopy(work[c], 0, expected[c], block * 1024, 1024);
                }
            }
            var delay = drc.delay();
            assertEquals(plain.frames(), actual.frames(), "every sample is emitted");
            for (var c = 0; c < 2; c++) {
                for (var i = 0; i < actual.frames(); i++) {
                    assertEquals(expected[c][i + delay], actual.planes()[c][i], 1e-6f, "channel " + c + " at " + i);
                }
            }
            var gain = 20 * Math.log10(rms(actual.planes()) / rms(plain.planes()));
            assertTrue(effect == AacDrcEffect.NONE && target < 0 || Math.abs(gain) > 0.1,
                    "the DRC changes the program: " + gain + " dB");
        }

        @Test
        @DisplayName("emits every sample: the block the DRC starts with is shorter by its delay, flush emits the rest")
        void delay() throws Exception {
            var stream = encodeWithUniDrc(conformanceAudio(), conformancePayloads("11")).stream();
            var lengths = new ArrayList<Integer>();
            try (var decoder = new AacDecoder(stream.track(), AacDecoderOptions.defaults())) {
                for (var frame : stream.frames()) {
                    Codecs.decode(decoder, new Packet(1, frame, Packet.NO_TIMESTAMP, Packet.NO_TIMESTAMP, 0, true),
                            buffer -> lengths.add(buffer.frames()));
                }
                var flushed = new int[1];
                Codecs.finish(decoder, buffer -> flushed[0] += buffer.frames());
                var delay = 1024 - lengths.getFirst();
                assertTrue(delay > 0, "the peak limiter delays the output");
                assertEquals(delay, flushed[0]);
                var total = lengths.stream().mapToInt(Integer::intValue).sum() + flushed[0];
                assertEquals(1024 * stream.frames().size(), total);
            }
        }

        @ParameterizedTest(name = "seed {0}")
        @ValueSource(longs = {1, 2, 3, 4, 5, 6, 7, 8})
        @DisplayName("decodes corrupt uniDrc() payloads or rejects them as malformed")
        void corruptPayloads(long seed) throws Exception {
            var random = new Random(seed);
            var payloads = new ArrayList<InBandFrames.Payload>();
            for (var i = 0; i < 40; i++) {
                var data = new byte[1 + random.nextInt(40)];
                random.nextBytes(data);
                payloads.add(new InBandFrames.Payload(data, 8 * data.length));
            }
            var stream = encodeWithUniDrc(signal(2, 1), payloads).stream();
            try {
                decode(stream, AacDecoderOptions.builder().drcEffect(AacDrcEffect.NIGHT).targetLevel(96)
                        .downmix(AacDownmix.MONO).build());
            } catch (MediaException.Malformed expected) {
                // a payload the decoder cannot parse
            }
        }
    }

    @Nested
    @DisplayName("encoder metadata")
    class Encoder {
        @Test
        @DisplayName("writes the pinned streams bit for bit")
        void pinned() throws Exception {
            var target = System.getProperty("smalt.test.writeAacMetadata");
            for (var entry : pinnedStreams().entrySet()) {
                var name = entry.getKey() + kernelShape();
                var encoded = entry.getValue();
                if (target != null) {
                    Files.createDirectories(Path.of(target));
                    Files.write(Path.of(target, name + ".raw"), encoded.raw());
                    Files.writeString(Path.of(target, name + ".meta"), encoded.meta(), StandardCharsets.US_ASCII);
                    continue;
                }
                var hint = " (-Dsmalt.test.writeAacMetadata=DIR rewrites the streams for the oracle script)";
                assertArrayEquals(Files.readAllBytes(Conformance.vector(name + ".raw")), encoded.raw(), name + hint);
                assertEquals(Files.readString(Conformance.vector(name + ".meta"), StandardCharsets.US_ASCII),
                        encoded.meta(), name + hint);
            }
        }

        /**
         * Returns the suffix of the pinned streams of the kernels this JVM runs: none for the 128-bit Vector API
         * kernels, whose encodes the FDK decodes of {@code aac-metadata-oracle.py} were made from, {@code .vector256}
         * for the 256-bit ones and {@code .scalar} for the scalar twins. Their reductions (the band energies and
         * quantization distortions) add their partial sums in an order that depends on the lane count, which may
         * change a coding decision, so each shape has its own pinned encode.
         */
        private static String kernelShape() {
            if (!Simd.ENABLED) {
                return ".scalar";
            }
            return Simd.WIDE ? ".vector256" : "";
        }

        @ParameterizedTest(name = "{0} {1}")
        @CsvSource({"aacmeta-smalt-51-metadata, plain, -20", "aacmeta-smalt-51-metadata, stereo, -20",
                "aacmeta-smalt-51-metadata, light, -20", "aacmeta-smalt-51-metadata, heavy, -20",
                "aacmeta-smalt-51-metadata, norm96, -20", "aacmeta-smalt-he-loudness, plain, -16",
                "aacmeta-smalt-he-loudness, norm96, -16"})
        @DisplayName("writes metadata the FDK AAC decoder applies as this decoder does")
        void matchesFdk(String stream, String variant, double programLoudness) throws Exception {
            assertMatchesOracle(stream, variant, programLoudness);
        }

        @ParameterizedTest(name = "{0} {1}")
        @CsvSource({"aacmeta-fdk-20-drc, plain", "aacmeta-fdk-20-drc, light", "aacmeta-fdk-20-drc, heavy",
                "aacmeta-fdk-20-drc, norm96"})
        @DisplayName("reads the dynamic_range_info and heavy compression the FDK AAC encoder writes as the FDK decoder")
        void readsFdkMetadata(String stream, String variant) throws Exception {
            assertMatchesOracle(stream, variant);
        }

        @Test
        @DisplayName("declares the program loudness that normalizes the program to the decoder's target")
        void loudness() throws Exception {
            var options = AacEncoderOptions.builder().format(RATE, ChannelLayout.STEREO).bitrate(128000)
                    .programLoudness(-18).build();
            var stream = encode(options, signal(2, 2)).stream();
            var plain = decode(stream, AacDecoderOptions.defaults());
            var normalized = decode(stream, AacDecoderOptions.builder().targetLevel(96).build());
            var ratio = 20 * Math.log10(rms(normalized.planes()) / rms(plain.planes()));
            assertEquals(-6, ratio, 0.05, "-18 LKFS normalized to -24 LKFS");
        }

        @Test
        @DisplayName("compresses quiet passages up and loud ones down with the light compression profile")
        void compression() throws Exception {
            var options = AacEncoderOptions.builder().format(RATE, ChannelLayout.MONO).bitrate(96000)
                    .dynamicRangeProfile(AacDynamicRangeProfile.FILM_STANDARD).build();
            // a second at -8 dBFS, then four at -48 dBFS, for a program at the -31 LKFS the profile assumes
            var planes = new float[1][5 * RATE];
            for (var n = 0; n < planes[0].length; n++) {
                planes[0][n] = (float) ((n < RATE ? 0.4 : 0.004) * Math.sin(2 * Math.PI * 440 * n / RATE));
            }
            var stream = encode(options, planes).stream();
            var plain = decode(stream, AacDecoderOptions.defaults());
            var compressed = decode(stream, AacDecoderOptions.builder().compression(AacCompression.LIGHT).build());
            // the film standard curve cuts -8 dB by 5 dB of early cut and 7.6 dB of cut, and boosts -48 dB by 6 dB,
            // the boost returning with a time constant of a second after the loud passage
            var loud = gain(plain, compressed, RATE / 2, RATE * 3 / 4);
            var quiet = gain(plain, compressed, RATE * 9 / 2, RATE * 19 / 4);
            assertEquals(-12.6, loud, 0.5, "cut of the loud passage");
            assertEquals(6, quiet, 0.5, "boost of the quiet passage");
        }

        @Test
        @DisplayName("rejects values out of range")
        void validation() {
            assertThrows(IllegalArgumentException.class, () -> AacEncoderOptions.builder().programLoudness(-60)
                    .build());
            assertThrows(IllegalArgumentException.class, () -> AacEncoderOptions.builder().samplePeak(-3).build());
            var options = AacEncoderOptions.builder().programLoudness(-23).samplePeak(-1)
                    .dynamicRangeProfile(AacDynamicRangeProfile.SPEECH)
                    .downmixLevels(AacMixLevel.MINUS_3_DB, AacMixLevel.SILENT).build();
            assertEquals(options, options.toBuilder().build());
            assertEquals(-23, options.programLoudness().orElseThrow());
            assertEquals(AacMixLevel.SILENT, options.surroundMixLevel().orElseThrow());
        }
    }

    static double rms(float[][] planes) {
        var sum = 0.0;
        var count = 0L;
        for (var plane : planes) {
            for (var value : plane) {
                sum += value * value;
            }
            count += plane.length;
        }
        return Math.sqrt(sum / count);
    }

    /**
     * Returns the gain in dB of a decode over another, between two samples of channel 0.
     */
    static double gain(Decoded reference, Decoded actual, int start, int end) {
        var a = Arrays.copyOfRange(reference.planes()[0], start, end);
        var b = Arrays.copyOfRange(actual.planes()[0], start, end);
        return 20 * Math.log10(rms(new float[][]{b}) / rms(new float[][]{a}));
    }
}
