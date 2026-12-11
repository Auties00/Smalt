package com.github.auties00.smalt.audio.ac3;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks what {@link Ac3Decoder} reads from the bit stream information besides the audio: the metadata it exports
 * ({@link Ac3Decoder#metadata()}), against the encoders that wrote it and against ffmpeg's downmix side data, the
 * E-AC-3 program scale factors of ETSI TS 102 366 clause E.1.3.1.13, and the karaoke reproduction of A/52 Annex C
 * (ETSI TS 102 366 Annex C), whose coefficients the tests take from tables C.2.2 and C.2.3.
 *
 * <p>No decoder available here reproduces karaoke streams (ffmpeg and Dolby's decoders decode them as plain
 * multichannel programs), so the karaoke output is checked against the plain decode of the same stream mixed with the
 * coefficients of the tables, and the karaoke-aware 2/0 reproduction against ffmpeg's Lo/Ro downmix, which Annex C
 * section C.2.3.1 says it is.
 */
class Ac3DecoderMetadataTest {
    private static final ChannelLayout SURROUND_5_0 = new ChannelLayout(List.of(Speaker.FRONT_LEFT,
            Speaker.FRONT_RIGHT, Speaker.FRONT_CENTER, Speaker.SIDE_LEFT, Speaker.SIDE_RIGHT));

    private static final ChannelLayout SURROUND_5_1 = new ChannelLayout(List.of(Speaker.FRONT_LEFT,
            Speaker.FRONT_RIGHT, Speaker.FRONT_CENTER, Speaker.LOW_FREQUENCY, Speaker.SIDE_LEFT, Speaker.SIDE_RIGHT));

    private static final ChannelLayout QUAD = new ChannelLayout(List.of(Speaker.FRONT_LEFT, Speaker.FRONT_RIGHT,
            Speaker.SIDE_LEFT, Speaker.SIDE_RIGHT));

    private static final ChannelLayout THREE_ONE = new ChannelLayout(List.of(Speaker.FRONT_LEFT, Speaker.FRONT_RIGHT,
            Speaker.FRONT_CENTER, Speaker.BACK_CENTER));

    private static final ChannelLayout TWO_ONE = new ChannelLayout(List.of(Speaker.FRONT_LEFT, Speaker.FRONT_RIGHT,
            Speaker.BACK_CENTER));

    private static final ChannelLayout THREE_ZERO = new ChannelLayout(List.of(Speaker.FRONT_LEFT, Speaker.FRONT_RIGHT,
            Speaker.FRONT_CENTER));

    /**
     * -3 dB, the "0,7" of the Annex C tables.
     */
    private static final double MINUS_3_DB = Math.sqrt(0.5);

    @TempDir
    Path directory;

    /**
     * Returns the linear level A/52 gives a mix level: {@code 2^((2 - code) / 4)} for the 3-bit codes of Annex D
     * tables D2.3 to D2.6 (-3 dB is 0.707, -4.5 dB 0.595 and -6 dB 0.5, as cmixlev and surmixlev of table 5.9 and
     * 5.10 give them), zero for silence.
     */
    private static double level(Ac3MixLevel level) {
        return level == Ac3MixLevel.SILENT ? 0 : Math.pow(2, (2 - level.ordinal()) / 4.0);
    }

    private static Ac3Metadata full() {
        return Ac3Metadata.builder()
                .serviceType(Ac3ServiceType.COMMENTARY)
                .centerMixLevel(Ac3MixLevel.MINUS_6_DB)
                .surroundMixLevel(Ac3MixLevel.SILENT)
                .preferredDownmix(Ac3PreferredDownmix.LO_RO)
                .ltrtCenterMixLevel(Ac3MixLevel.MINUS_3_DB)
                .ltrtSurroundMixLevel(Ac3MixLevel.MINUS_4_5_DB)
                .loroCenterMixLevel(Ac3MixLevel.ZERO_DB)
                .loroSurroundMixLevel(Ac3MixLevel.MINUS_1_5_DB)
                .surroundExMode(Ac3SurroundExMode.SURROUND_EX)
                .converterType(Ac3ConverterType.HDCD)
                .mixingLevel(105)
                .roomType(Ac3RoomType.SMALL)
                .copyright(true)
                .original(false)
                .lfeMixLevel(-3)
                .programScale(-6)
                .externalProgramScale(4)
                .doubleRateSource(true)
                .build();
    }

    private static Ac3Metadata decodedMetadata(byte[] stream) throws Exception {
        var units = Ac3TestSupport.units(stream);
        var codec = ((stream[5] & 0xFF) >> 3) > 10 ? com.github.auties00.smalt.track.Codec.EAC3
                : com.github.auties00.smalt.track.Codec.AC3;
        try (var decoder = new Ac3Decoder(Ac3TestSupport.track(codec))) {
            assertTrue(decoder.metadata().isEmpty());
            Codecs.decode(decoder, new com.github.auties00.smalt.track.Packet(0, units.get(1), 0, 0,
                    Ac3TestSupport.samples(units.get(1)), true), buffer -> {
            });
            return decoder.metadata().orElseThrow();
        }
    }

    private static byte[] encodeAc3(ChannelLayout layout, Ac3Metadata metadata) throws Exception {
        var options = Ac3EncoderOptions.of(48000, layout).toBuilder().metadata(metadata).build();
        return Ac3EncoderTest.concatenate(Ac3EncoderTest.encode(options, Ac3EncoderTest.signal(layout, 48000, 0.5)));
    }

    private static byte[] encodeEac3(ChannelLayout layout, Ac3Metadata metadata) throws Exception {
        var options = Eac3EncoderOptions.of(48000, layout).toBuilder().metadata(metadata).build();
        return Ac3EncoderTest.concatenate(Eac3EncoderTest.encode(options, Ac3EncoderTest.signal(layout, 48000, 0.5)));
    }

    private Path write(String name, byte[] data) {
        try {
            return Files.write(directory.resolve(name), data);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    @Nested
    @DisplayName("metadata export")
    class Export {
        @Test
        @DisplayName("report the metadata an AC-3 encoder wrote with the alternate syntax of Annex D")
        void ac3() throws Exception {
            // AC-3 has no LFE mix level, program scale factors or source rate flag
            var expected = full().toBuilder().noLfeMixLevel().noProgramScale().noExternalProgramScale()
                    .doubleRateSource(false).build();
            assertEquals(expected, decodedMetadata(encodeAc3(SURROUND_5_1, full())));
            var stereo = full().toBuilder().surroundMode(Ac3Indication.ENCODED).headphoneMode(Ac3Indication.ENCODED)
                    .build();
            // 2/0 carries the Dolby Surround and Headphone modes, but no center or surround levels, no preferred
            // downmix and no surround EX mode
            var stereoExpected = stereo.toBuilder().noLfeMixLevel().noProgramScale().noExternalProgramScale()
                    .doubleRateSource(false).centerMixLevel(Ac3MixLevel.MINUS_4_5_DB)
                    .surroundMixLevel(Ac3MixLevel.MINUS_6_DB).surroundExMode(Ac3SurroundExMode.NOT_INDICATED)
                    .build();
            var decoded = decodedMetadata(encodeAc3(ChannelLayout.STEREO, stereo));
            assertEquals(Ac3Indication.ENCODED, decoded.surroundMode());
            assertEquals(Ac3Indication.ENCODED, decoded.headphoneMode());
            assertEquals(stereoExpected.serviceType(), decoded.serviceType());
            assertEquals(stereoExpected.mixingLevel(), decoded.mixingLevel());
            assertEquals(stereoExpected.roomType(), decoded.roomType());
            assertEquals(stereoExpected.converterType(), decoded.converterType());
            // the extra bit stream information #2 of Annex D carries dsurexmod whatever the mode
            assertEquals(Ac3SurroundExMode.SURROUND_EX, decoded.surroundExMode());
        }

        @Test
        @DisplayName("report the defaults for a stream written with the default metadata")
        void defaults() throws Exception {
            assertEquals(Ac3Metadata.defaults(), decodedMetadata(encodeAc3(SURROUND_5_1, Ac3Metadata.defaults())));
            assertEquals(Ac3Metadata.defaults(), decodedMetadata(encodeEac3(SURROUND_5_1, Ac3Metadata.defaults())));
        }

        @Test
        @DisplayName("report the mixing and informational metadata an E-AC-3 encoder wrote")
        void eac3() throws Exception {
            // E-AC-3 has no cmixlev and surmixlev: the 5.1 frames carry the Lt/Rt and Lo/Ro levels instead
            var expected = full().toBuilder().centerMixLevel(Ac3MixLevel.MINUS_4_5_DB)
                    .surroundMixLevel(Ac3MixLevel.MINUS_6_DB).build();
            assertEquals(expected, decodedMetadata(encodeEac3(SURROUND_5_1, full())));
            var muted = full().toBuilder().programScale(-51).build();
            assertEquals(-51, decodedMetadata(encodeEac3(SURROUND_5_1, muted)).programScale().getAsInt());
        }

        @Test
        @DisplayName("report the service types of every bsmod, karaoke and voice over by channel count")
        void serviceTypes() throws Exception {
            for (var type : Ac3ServiceType.values()) {
                var layout = type == Ac3ServiceType.VOICE_OVER ? ChannelLayout.MONO : ChannelLayout.STEREO;
                var metadata = Ac3Metadata.builder().serviceType(type).build();
                assertEquals(type, decodedMetadata(encodeAc3(layout, metadata)).serviceType(), type.name());
                assertEquals(type, decodedMetadata(encodeEac3(layout, metadata)).serviceType(), type.name());
            }
        }

        /**
         * ffmpeg's decoder exports the downmix levels of each frame as side data, which its {@code ashowinfo}
         * filter prints: the preferred downmix type, the Lo/Ro center and surround levels (cmixlev and surmixlev
         * without Lo/Ro levels), the Lt/Rt ones, and the LFE mix level.
         */
        @ParameterizedTest
        @ValueSource(strings = {"ac3-monsters_inc_5.1_448_small.ac3", "eac3-csi_miami_5.1_256_spx_small.eac3",
                "ac3-millers_crossing_4.0.ac3", "eac3-serenity_english_5.1_1536_small.eac3", "smalt-ac3", "smalt-eac3",
                "smalt-ac3-ltrt", "smalt-eac3-ltrt"})
        @DisplayName("match ffmpeg's downmix side data")
        void ffmpegDownmixInfo(String name) throws Exception {
            Oracle.assume(Oracle.Tool.FFMPEG);
            var ltrt = full().toBuilder().preferredDownmix(Ac3PreferredDownmix.LT_RT)
                    .loroCenterMixLevel(Ac3MixLevel.MINUS_4_5_DB).loroSurroundMixLevel(Ac3MixLevel.MINUS_6_DB)
                    .ltrtCenterMixLevel(Ac3MixLevel.PLUS_1_5_DB).ltrtSurroundMixLevel(Ac3MixLevel.SILENT)
                    .lfeMixLevel(-21).build();
            var stream = switch (name) {
                case "smalt-ac3" -> encodeAc3(SURROUND_5_1, full());
                case "smalt-eac3" -> encodeEac3(SURROUND_5_1, full());
                case "smalt-ac3-ltrt" -> encodeAc3(SURROUND_5_1, ltrt);
                case "smalt-eac3-ltrt" -> encodeEac3(SURROUND_5_1, ltrt);
                default -> Ac3TestSupport.read(Conformance.vector(name));
            };
            var enhanced = ((stream[5] & 0xFF) >> 3) > 10;
            var path = write("stream." + (enhanced ? "ec3" : "ac3"), stream);
            var log = Oracle.runMerged(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-hide_banner", "-v", "info",
                    "-i", path.toString(), "-frames:a", "2", "-af", "ashowinfo", "-f", "null", "-"));
            var matcher = Pattern.compile("preferred downmix type - ([^M]+?) Mix levels: center ([0-9.]+) \\(([0-9.]+) "
                    + "ltrt\\) - surround ([0-9.]+) \\(([0-9.]+) ltrt\\) - lfe ([0-9.]+)").matcher(log);
            assertTrue(matcher.find(), log);
            var metadata = decodedMetadata(stream);
            var type = switch (metadata.preferredDownmix()) {
                case NOT_INDICATED -> "unknown";
                case LT_RT -> "Lt/Rt";
                case LO_RO -> "Lo/Ro";
            };
            // ffmpeg 8 reports the preferred downmix and the Lt/Rt levels of E-AC-3 mixing metadata only, not those
            // of the AC-3 alternate syntax
            // ffmpeg reads the dmixmod code 3 as Dolby Pro Logic II; ETSI TS 102 366 V1.4.1 table D.1.1 reserves it,
            // to be read as not indicated, which the decoder reports
            if (enhanced) {
                var reported = matcher.group(1).trim();
                assertEquals(type, reported.equals("Dolby Pro Logic II") ? "unknown" : reported);
            }
            var center = metadata.loroCenterMixLevel().or(() -> enhanced ? java.util.Optional.empty()
                    : java.util.Optional.of(metadata.centerMixLevel()));
            center.ifPresent(level -> assertEquals(level(level), Double.parseDouble(matcher.group(2)), 1e-5, "center"));
            var surround = metadata.loroSurroundMixLevel().or(() -> enhanced ? java.util.Optional.empty()
                    : java.util.Optional.of(metadata.surroundMixLevel()));
            surround.ifPresent(level -> assertEquals(level(level), Double.parseDouble(matcher.group(4)), 1e-5,
                    "surround"));
            metadata.ltrtCenterMixLevel().filter(level -> enhanced).ifPresent(level -> assertEquals(level(level),
                    Double.parseDouble(matcher.group(3)), 1e-5, "Lt/Rt center"));
            metadata.ltrtSurroundMixLevel().filter(level -> enhanced).ifPresent(level -> assertEquals(level(level),
                    Double.parseDouble(matcher.group(5)), 1e-5, "Lt/Rt surround"));
            metadata.lfeMixLevel().ifPresent(level -> assertEquals(Math.pow(10, level / 20.0),
                    Double.parseDouble(matcher.group(6)), 1e-5, "LFE"));
        }
    }

    @Nested
    @DisplayName("program scale factors")
    class ProgramScale {
        private static float[] decode(byte[] stream, boolean scale) throws Exception {
            return Ac3TestSupport.decode(stream, Ac3DecoderOptions.fullRange().toBuilder().programScale(scale).build())
                    .interleaved();
        }

        @ParameterizedTest
        @ValueSource(ints = {-50, -6, 0, 5, 12})
        @DisplayName("scale every channel by pgmscl when asked to, and by nothing by default")
        void scaled(int decibels) throws Exception {
            var stream = encodeEac3(SURROUND_5_1, Ac3Metadata.builder().programScale(decibels).build());
            var plain = decode(stream, false);
            var scaled = decode(stream, true);
            assertEquals(plain.length, scaled.length);
            var gain = Math.pow(10, decibels / 20.0);
            var energy = 0.0;
            for (var i = 0; i < plain.length; i++) {
                assertEquals(gain * plain[i], scaled[i], 1e-5 * Math.max(1, gain), "sample " + i);
                energy += plain[i] * plain[i];
            }
            assertTrue(energy > 1, "the stream is not silent");
            var defaults = Ac3TestSupport.decode(stream, Ac3DecoderOptions.fullRange()).interleaved();
            for (var i = 0; i < plain.length; i++) {
                assertEquals(plain[i], defaults[i], "sample " + i);
            }
        }

        @Test
        @DisplayName("mute the program for pgmscl 0")
        void muted() throws Exception {
            var stream = encodeEac3(SURROUND_5_1, Ac3Metadata.builder().programScale(-51).build());
            for (var sample : decode(stream, true)) {
                assertEquals(0, sample, 0);
            }
        }

        @Test
        @DisplayName("leave AC-3 programs and E-AC-3 programs without pgmscl unscaled")
        void unscaled() throws Exception {
            for (var stream : List.of(encodeAc3(SURROUND_5_1, Ac3Metadata.defaults()),
                    encodeEac3(SURROUND_5_1, Ac3Metadata.builder().externalProgramScale(-20).build()))) {
                var plain = decode(stream, false);
                var scaled = decode(stream, true);
                for (var i = 0; i < plain.length; i++) {
                    assertEquals(plain[i], scaled[i], "sample " + i);
                }
            }
        }
    }

    @Nested
    @DisplayName("karaoke reproduction")
    class Karaoke {
        private static byte[] karaoke(ChannelLayout layout, Ac3MixLevel center, Ac3MixLevel surround) throws Exception {
            return encodeAc3(layout, Ac3Metadata.builder().serviceType(Ac3ServiceType.KARAOKE).centerMixLevel(center)
                    .surroundMixLevel(surround).build());
        }

        private static Ac3TestSupport.Decoded decode(byte[] stream, Ac3Karaoke karaoke, Ac3Downmix downmix)
                throws Exception {
            return Ac3TestSupport.decode(stream, Ac3DecoderOptions.fullRange().toBuilder().karaoke(karaoke)
                    .downmix(downmix).build());
        }

        /**
         * Returns the coefficients a to i of the Annex C tables as rows Lk, Rk, Ck over the columns V1, V2, M.
         */
        private static double[][] table(Ac3Karaoke karaoke, boolean threeChannels, boolean twoVocals, double clev,
                                        double slev) {
            var t = MINUS_3_DB;
            if (karaoke == Ac3Karaoke.AWARE) {
                if (!threeChannels) {
                    return twoVocals ? new double[][]{{slev, 0, clev}, {0, slev, clev}, {0, 0, 0}}
                            : new double[][]{{t * slev, 0, clev}, {t * slev, 0, clev}, {0, 0, 0}};
                }
                return twoVocals ? new double[][]{{slev, 0, 0}, {0, slev, 0}, {0, 0, 1}}
                        : new double[][]{{0, 0, 0}, {0, 0, 0}, {slev, 0, 1}};
            }
            var selection = karaoke;
            if (!twoVocals && selection == Ac3Karaoke.VOCAL_2) {
                selection = Ac3Karaoke.NO_VOCALS;
            } else if (!twoVocals && selection == Ac3Karaoke.BOTH_VOCALS) {
                selection = Ac3Karaoke.VOCAL_1;
            }
            if (!threeChannels) {
                return switch (selection) {
                    case NO_VOCALS -> new double[][]{{0, 0, clev}, {0, 0, clev}, {0, 0, 0}};
                    case VOCAL_1 -> new double[][]{{t, 0, clev}, {t, 0, clev}, {0, 0, 0}};
                    case VOCAL_2 -> new double[][]{{0, t, clev}, {0, t, clev}, {0, 0, 0}};
                    default -> new double[][]{{1, 0, clev}, {0, 1, clev}, {0, 0, 0}};
                };
            }
            return switch (selection) {
                case NO_VOCALS -> new double[][]{{0, 0, 0}, {0, 0, 0}, {0, 0, 1}};
                case VOCAL_1 -> new double[][]{{0, 0, 0}, {0, 0, 0}, {1, 0, 1}};
                case VOCAL_2 -> new double[][]{{0, 0, 0}, {0, 0, 0}, {0, 1, 1}};
                default -> new double[][]{{1, 0, 0}, {0, 1, 0}, {0, 0, 1}};
            };
        }

        @ParameterizedTest
        @EnumSource(value = Ac3Karaoke.class, names = "OFF", mode = EnumSource.Mode.EXCLUDE)
        @DisplayName("mix the music, guide melody and vocals with the coefficients of tables C.2.2 and C.2.3")
        void coefficients(Ac3Karaoke karaoke) throws Exception {
            var clev = Ac3MixLevel.MINUS_6_DB;
            var slev = Ac3MixLevel.MINUS_3_DB;
            for (var layout : List.of(SURROUND_5_0, SURROUND_5_1, QUAD, THREE_ONE, TWO_ONE, THREE_ZERO,
                    ChannelLayout.STEREO)) {
                var stream = karaoke(layout, clev, slev);
                var plain = decode(stream, Ac3Karaoke.OFF, Ac3Downmix.NONE);
                var speakers = plain.layout().speakers();
                var left = plain.planes().get(speakers.indexOf(Speaker.FRONT_LEFT));
                var right = plain.planes().get(speakers.indexOf(Speaker.FRONT_RIGHT));
                var center = speakers.indexOf(Speaker.FRONT_CENTER);
                float[] melody = center >= 0 ? plain.planes().get(center) : null;
                float[] vocal1 = null;
                float[] vocal2 = null;
                for (var ch = 0; ch < speakers.size(); ch++) {
                    var speaker = speakers.get(ch);
                    if (speaker == Speaker.FRONT_LEFT || speaker == Speaker.FRONT_RIGHT
                            || speaker == Speaker.FRONT_CENTER || speaker == Speaker.LOW_FREQUENCY) {
                        continue;
                    }
                    if (vocal1 == null) {
                        vocal1 = plain.planes().get(ch);
                    } else {
                        vocal2 = plain.planes().get(ch);
                    }
                }
                for (var downmix : List.of(Ac3Downmix.NONE, Ac3Downmix.STEREO, Ac3Downmix.MONO)) {
                    var outputs = downmix == Ac3Downmix.NONE ? 3 : downmix == Ac3Downmix.MONO ? 1 : 2;
                    var table = table(karaoke, outputs == 3, vocal2 != null, level(clev), level(slev));
                    var sources = new float[][]{vocal1, vocal2, melody};
                    // rows L, R, C of Lk = L + ..., Rk = R + ..., Ck = ...
                    var rows = new double[3][5];
                    for (var row = 0; row < 3; row++) {
                        for (var k = 0; k < 3; k++) {
                            rows[row][k] = sources[k] != null ? table[row][k] : 0;
                        }
                    }
                    rows[0][3] = 1;
                    rows[1][4] = 1;
                    if (outputs == 1) {
                        for (var k = 0; k < 5; k++) {
                            rows[0][k] += rows[1][k];
                        }
                    }
                    // A/52 Annex C: the coefficients are scaled down so that full-scale inputs cannot overflow
                    var largest = 0.0;
                    for (var row = 0; row < outputs; row++) {
                        var sum = 0.0;
                        for (var k = 0; k < 5; k++) {
                            sum += Math.abs(rows[row][k]);
                        }
                        largest = Math.max(largest, sum);
                    }
                    var norm = largest > 1 ? 1 / largest : 1;
                    var decoded = decode(stream, karaoke, downmix);
                    var expectedLayout = outputs == 3 ? THREE_ZERO : outputs == 2 ? ChannelLayout.STEREO
                            : ChannelLayout.MONO;
                    var context = layout.speakers() + " " + karaoke + " " + downmix;
                    assertEquals(expectedLayout, decoded.layout(), context);
                    assertEquals(plain.frames(), decoded.frames(), context);
                    var inputs = new float[][]{vocal1, vocal2, melody, left, right};
                    var energy = 0.0;
                    for (var out = 0; out < outputs; out++) {
                        var plane = decoded.planes().get(out);
                        for (var i = 0; i < decoded.frames(); i++) {
                            var expected = 0.0;
                            for (var k = 0; k < 5; k++) {
                                if (inputs[k] != null) {
                                    expected += norm * rows[out][k] * inputs[k][i];
                                }
                            }
                            assertEquals(expected, plane[i], 1e-5, context + " output " + out + " sample " + i);
                            energy += plane[i] * plane[i];
                        }
                    }
                    assertTrue(energy > 1, context);
                }
            }
        }

        @ParameterizedTest
        @ValueSource(strings = {"5.0", "quad", "3.1", "2.1"})
        @DisplayName("reproduce a karaoke-aware 2/0 output that is ffmpeg's Lo/Ro downmix")
        void awareIsLoRo(String name) throws Exception {
            Oracle.assume(Oracle.Tool.FFMPEG);
            var layout = switch (name) {
                case "5.0" -> SURROUND_5_0;
                case "quad" -> QUAD;
                case "3.1" -> THREE_ONE;
                default -> TWO_ONE;
            };
            var stream = karaoke(layout, Ac3MixLevel.MINUS_4_5_DB, Ac3MixLevel.MINUS_3_DB);
            var aware = decode(stream, Ac3Karaoke.AWARE, Ac3Downmix.STEREO).interleaved();
            var plain = decode(stream, Ac3Karaoke.OFF, Ac3Downmix.STEREO).interleaved();
            assertEquals(plain.length, aware.length);
            for (var i = 0; i < plain.length; i++) {
                assertEquals(plain[i], aware[i], 1e-6f, "sample " + i);
            }
            var cleared = write("karaoke.ac3", com.github.auties00.smalt.audio.ac3.internal.DitherClearing.clear(stream));
            var smalt = decode(read(cleared), Ac3Karaoke.AWARE, Ac3Downmix.STEREO).interleaved();
            var ffmpeg = Ac3TestSupport.ffmpeg(cleared, "-drc_scale", "0", "-downmix", "stereo");
            var length = Math.min(smalt.length, ffmpeg.length);
            assertTrue(length > 40000, "decoded " + length);
            for (var i = 0; i < length; i++) {
                assertEquals(ffmpeg[i], smalt[i], 1e-4, "sample " + i);
            }
        }

        @Test
        @DisplayName("decode programs that are not karaoke as the plain decoder does")
        void plainPrograms() throws Exception {
            var stream = encodeAc3(SURROUND_5_1, Ac3Metadata.defaults());
            var plain = decode(stream, Ac3Karaoke.OFF, Ac3Downmix.NONE).interleaved();
            var karaoke = decode(stream, Ac3Karaoke.BOTH_VOCALS, Ac3Downmix.NONE);
            assertEquals(SURROUND_5_1.channels(), karaoke.layout().channels());
            var samples = karaoke.interleaved();
            for (var i = 0; i < plain.length; i++) {
                assertEquals(plain[i], samples[i], "sample " + i);
            }
        }

        @Test
        @DisplayName("reject karaoke reproduction with object audio")
        void validation() {
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> Ac3DecoderOptions
                    .builder().karaoke(Ac3Karaoke.AWARE).objectAudio(Ac3ObjectAudio.OBJECTS).build());
        }

        private static byte[] read(Path path) {
            return Ac3TestSupport.read(path);
        }
    }
}
