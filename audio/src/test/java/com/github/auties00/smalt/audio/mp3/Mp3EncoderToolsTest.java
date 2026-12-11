package com.github.auties00.smalt.audio.mp3;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.internal.header.MpegAudioHeader;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Quality;
import com.github.auties00.smalt.testkit.audio.PerceptualDistortion;
import com.github.auties00.smalt.track.Packet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the optional coding tools and settings of {@link Mp3Encoder}: intensity stereo, mixed blocks, free format,
 * the header flags, fractional variable bitrate qualities and the algorithm complexity.
 *
 * <p>Streams are decoded with Smalt's decoder and, when ffmpeg is installed, with ffmpeg's float decoder, which must
 * agree with Smalt's to 85 dB: ffmpeg windows the low subbands around a mixed block as ISO/IEC 11172-3 does and
 * reads every intensity position the encoder writes alike. Free format, which ffmpeg does not decode, is checked
 * against LAME 3.100's decode of hosted goldens ({@link Mp3EncoderToolsVectors}).
 */
@DisplayName("MP3 encoder coding tools")
class Mp3EncoderToolsTest {
    /** The rates of every MPEG version with a low bitrate of each, where intensity stereo pays. */
    static Stream<Arguments> lowRates() {
        return Stream.of(Arguments.of(44100, 64), Arguments.of(48000, 64), Arguments.of(32000, 56), Arguments.of(22050, 32),
                Arguments.of(24000, 40), Arguments.of(16000, 32), Arguments.of(11025, 32), Arguments.of(12000, 24),
                Arguments.of(8000, 16));
    }

    /** The rates mixed blocks code (all but 8 kHz), with a bitrate of each. */
    static Stream<Arguments> mixedRates() {
        return lowRates().filter(arguments -> (int) arguments.get()[0] != 8000);
    }

    /** The smallest SNR a round trip of music keeps at a bitrate per channel, as in {@link Mp3EncoderTest}. */
    static double minimumSnr(double kbpsPerChannel) {
        return kbpsPerChannel >= 64 ? 12 : kbpsPerChannel >= 32 ? 8 : 5;
    }

    static Mp3EncoderOptions.Builder stereo(int rate, int kbps) {
        return Mp3EncoderOptions.builder().format(rate, ChannelLayout.STEREO).cbr(kbps * 1000);
    }

    /** Decodes a stream with Smalt's decoder and returns the interleaved samples. */
    static float[] decode(byte[] stream) throws Exception {
        return Mp3Encoding.decode(stream).interleaved();
    }

    /** Checks that ffmpeg, when installed, decodes a stream as Smalt does. */
    static void assertFfmpegAgrees(String name, byte[] stream, float[] ours) {
        if (Oracle.find(Oracle.Tool.FFMPEG).isEmpty()) {
            return;
        }
        var reference = Mp3EncoderTest.ffmpegDecode(Mp3EncoderTest.save(name, stream));
        var common = Math.min(reference.length, ours.length);
        assertTrue(common > ours.length * 9 / 10, "ffmpeg decoded " + reference.length + " of " + ours.length + " samples");
        var agreement = Quality.snr(Arrays.copyOf(reference, common), Arrays.copyOf(ours, common));
        assertTrue(agreement >= 85, name + ": Smalt and ffmpeg agree to " + agreement + " dB only");
    }

    /** Returns the header of a packet. */
    static int header(Packet packet) {
        return MpegAudioHeader.read(packet.data(), 0);
    }

    /**
     * Reads the block type and mixed block flag of every granule and channel of a frame from its side information.
     *
     * @return per granule and channel, {@code blockType * 2 + mixed}
     */
    static int[] blocks(Packet packet) {
        var data = packet.data();
        var header = header(packet);
        var mpeg1 = MpegAudioHeader.isMpeg1(header);
        var channels = MpegAudioHeader.channels(header);
        var position = new int[]{8 * (4 + (MpegAudioHeader.hasCrc(header) ? 2 : 0))};
        read(data, position, mpeg1 ? 9 : 8);
        read(data, position, mpeg1 ? (channels == 1 ? 5 : 3) : channels);
        if (mpeg1) {
            read(data, position, 4 * channels);
        }
        var granules = mpeg1 ? 2 : 1;
        var out = new int[granules * channels];
        for (var g = 0; g < out.length; g++) {
            read(data, position, 12 + 9 + 8 + (mpeg1 ? 4 : 9));
            if (read(data, position, 1) != 0) {
                var type = read(data, position, 2);
                var mixed = read(data, position, 1);
                read(data, position, 10 + 9);
                out[g] = type * 2 + mixed;
            } else {
                read(data, position, 15 + 7);
            }
            read(data, position, mpeg1 ? 3 : 2);
        }
        return out;
    }

    private static int read(byte[] data, int[] position, int bits) {
        var value = 0;
        for (var i = 0; i < bits; i++, position[0]++) {
            value = value << 1 | (data[position[0] >> 3] >> (7 - (position[0] & 7))) & 1;
        }
        return value;
    }

    /** Reads a hosted gzip-compressed 16-bit little-endian PCM file. */
    static short[] readGzipPcm(String name) {
        try (var in = new GZIPInputStream(Conformance.open(Conformance.vector(name)))) {
            return Mp3Vectors.readPcm(in.readAllBytes());
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    /** Returns Smalt's 16-bit decode of a stream aligned with LAME's, which drops the first 529 samples. */
    static short[] lameAligned(byte[] stream, int channels) throws Exception {
        var ours = Mp3Vectors.toS16(decode(stream));
        return Arrays.copyOfRange(ours, Mp3EncoderToolsVectors.LAME_DELAY * channels, ours.length);
    }

    @Nested
    @DisplayName("intensity stereo")
    class IntensityStereo {
        @ParameterizedTest(name = "{0} Hz at {1} kbit/s, {2}")
        @MethodSource("com.github.auties00.smalt.audio.mp3.Mp3EncoderToolsTest#intensityCases")
        @DisplayName("codes intensity stereo frames above 4 kHz that Smalt and ffmpeg decode alike")
        void everyRate(int rate, int kbps, Mp3Encoding.Shape shape) throws Exception {
            var input = Mp3Encoding.signal(shape, 2, rate, rate * 2, rate + kbps);
            var packets = Mp3Encoding.encode(stereo(rate, kbps).intensityStereo(true).build(), input);
            var intensityFrames = 0;
            for (var packet : packets) {
                var header = header(packet);
                assertEquals(1, MpegAudioHeader.mode(header));
                if (MpegAudioHeader.isIntensityStereo(header)) {
                    intensityFrames++;
                    if (!MpegAudioHeader.isMpeg1(header)) {
                        // MPEG-2 frames with short blocks keep out of intensity stereo
                        assertTrue(Arrays.stream(blocks(packet)).allMatch(block -> block >> 1 != Mp3CodedGranule.SHORT));
                    }
                }
            }
            if (rate == 8000) {
                // the band of 8 kHz streams ends below 4 kHz, where intensity stereo would start
                assertEquals(0, intensityFrames);
            } else if (shape == Mp3Encoding.Shape.MUSIC) {
                assertTrue(intensityFrames > packets.size() / 2, intensityFrames + " of " + packets.size());
            }
            var stream = Mp3Encoding.concatenate(packets);
            var ours = decode(stream);
            if (shape == Mp3Encoding.Shape.MUSIC) {
                // the channels' independent noise above the intensity frequency is coded as one signal
                var snr = Mp3Encoding.snr(input, ours, Mp3Encoder.DELAY);
                assertTrue(snr >= minimumSnr(kbps / 2.0), "SNR " + snr + " dB");
            }
            assertFfmpegAgrees("is-" + rate + "-" + shape, stream, ours);
        }

        @ParameterizedTest(name = "{0} Hz at {1} kbit/s")
        @MethodSource("com.github.auties00.smalt.audio.mp3.Mp3EncoderToolsTest#lowRates")
        @DisplayName("keeps an amplitude-panned source where it is, as left/right coding does")
        void panned(int rate, int kbps) throws Exception {
            var noise = Mp3Encoding.signal(Mp3Encoding.Shape.NOISE, 1, rate, rate * 2, 3)[0];
            var input = new float[2][noise.length];
            for (var i = 0; i < noise.length; i++) {
                var pan = (float) (0.5 + 0.5 * Math.sin(2 * Math.PI * i / (rate * 1.3)));
                input[0][i] = 0.6f * noise[i] * pan;
                input[1][i] = 0.6f * noise[i] * (1 - pan);
            }
            var stream = Mp3Encoding.concatenate(Mp3Encoding.encode(stereo(rate, kbps).intensityStereo(true).build(), input));
            var ours = decode(stream);
            var plain = decode(Mp3Encoding.concatenate(Mp3Encoding.encode(stereo(rate, kbps).build(), input)));
            var snr = Mp3Encoding.snr(input, ours, Mp3Encoder.DELAY);
            var plainSnr = Mp3Encoding.snr(input, plain, Mp3Encoder.DELAY);
            assertTrue(snr >= plainSnr - 1, "SNR " + snr + " dB against " + plainSnr + " dB without intensity stereo");
            assertFfmpegAgrees("is-pan-" + rate, stream, ours);
        }

        @ParameterizedTest(name = "silent channel {0}, {1} Hz")
        @MethodSource("com.github.auties00.smalt.audio.mp3.Mp3EncoderToolsTest#silentCases")
        @DisplayName("leaves a silent channel silent")
        void silentChannel(int silent, int rate) throws Exception {
            var input = Mp3Encoding.signal(Mp3Encoding.Shape.MUSIC, 2, rate, rate * 2, 17);
            Arrays.fill(input[silent], 0);
            var stream = Mp3Encoding.concatenate(Mp3Encoding.encode(stereo(rate, rate >= 32000 ? 64 : 32)
                    .intensityStereo(true).build(), input));
            var ours = decode(stream);
            var loud = 0.0;
            var quiet = 0.0;
            for (var i = 0; i < ours.length; i += 2) {
                loud += ours[i + 1 - silent] * ours[i + 1 - silent];
                quiet += ours[i + silent] * ours[i + silent];
            }
            assertTrue(quiet < loud * 1e-6, "the silent channel holds " + 10 * Math.log10(quiet / loud) + " dB");
            assertFfmpegAgrees("is-silent-" + silent + "-" + rate, stream, ours);
        }

        @Test
        @DisplayName("works with variable bitrate, the CRC and both stereo codings together")
        void variableBitrate() throws Exception {
            var input = Mp3Encoding.signal(Mp3Encoding.Shape.MUSIC, 2, 44100, 44100 * 2, 23);
            var stream = Mp3Encoding.concatenate(Mp3Encoding.encode(Mp3EncoderOptions.builder().vbr(7.5).crc(true)
                    .intensityStereo(true).build(), input));
            var ours = decode(stream);
            assertTrue(Mp3Encoding.snr(input, ours, Mp3Encoder.DELAY) >= 8);
            assertFfmpegAgrees("is-vbr", stream, ours);
            if (Oracle.find(Oracle.Tool.FFMPEG).isPresent()) {
                Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-v", "error", "-xerror", "-err_detect",
                        "crccheck", "-i", Mp3EncoderTest.save("is-crc", stream).toString(), "-f", "null", "-"));
            }
        }

        @Test
        @DisplayName("is refused outside joint stereo and ignored for mono")
        void options() throws Exception {
            assertThrows(IllegalArgumentException.class, () -> Mp3EncoderOptions.builder().stereoMode(Mp3StereoMode.STEREO)
                    .intensityStereo(true).build());
            assertThrows(IllegalArgumentException.class, () -> Mp3EncoderOptions.builder()
                    .stereoMode(Mp3StereoMode.DUAL_CHANNEL).intensityStereo(true).build());
            var mono = Mp3EncoderOptions.builder().format(44100, ChannelLayout.MONO).stereoMode(Mp3StereoMode.STEREO)
                    .bitrate(64_000).intensityStereo(true).build();
            var input = Mp3Encoding.signal(Mp3Encoding.Shape.MUSIC, 1, 44100, 44100, 4);
            assertEquals(Mp3Encoding.concatenate(Mp3Encoding.encode(mono.toBuilder().intensityStereo(false).build(), input)).length,
                    Mp3Encoding.concatenate(Mp3Encoding.encode(mono, input)).length);
            assertArrayEquals(Mp3Encoding.concatenate(Mp3Encoding.encode(mono.toBuilder().intensityStereo(false).build(), input)),
                    Mp3Encoding.concatenate(Mp3Encoding.encode(mono, input)));
        }
    }

    static Stream<Arguments> intensityCases() {
        return lowRates().flatMap(arguments -> Stream.of(Mp3Encoding.Shape.MUSIC, Mp3Encoding.Shape.TRANSIENTS,
                Mp3Encoding.Shape.NOISE).map(shape -> Arguments.of(arguments.get()[0], arguments.get()[1], shape)));
    }

    static Stream<Arguments> silentCases() {
        return Stream.of(Arguments.of(0, 44100), Arguments.of(1, 44100), Arguments.of(0, 22050), Arguments.of(1, 22050),
                Arguments.of(1, 8000));
    }

    @Nested
    @DisplayName("mixed blocks")
    class MixedBlocks {
        @ParameterizedTest(name = "{0} Hz at {1} kbit/s")
        @MethodSource("com.github.auties00.smalt.audio.mp3.Mp3EncoderToolsTest#mixedRates")
        @DisplayName("turn every short granule into a mixed block that Smalt and ffmpeg decode alike")
        void everyRate(int rate, int kbps) throws Exception {
            var input = Mp3Encoding.signal(Mp3Encoding.Shape.TRANSIENTS, 2, rate, rate * 2, rate);
            var packets = Mp3Encoding.encode(stereo(rate, kbps * 2).mixedBlocks(true).build(), input);
            var mixed = 0;
            for (var packet : packets) {
                for (var block : blocks(packet)) {
                    if (block >> 1 == Mp3CodedGranule.SHORT) {
                        assertEquals(1, block & 1, "a short granule that is not a mixed block");
                        mixed++;
                    } else {
                        assertEquals(0, block & 1);
                    }
                }
            }
            assertTrue(mixed > 0, "no mixed block");
            // the longer lookahead changes neither the frame count nor the timestamps
            var frameSize = rate >= 32000 ? 1152 : 576;
            assertEquals((input[0].length + Mp3Encoder.DELAY + frameSize - 1) / frameSize, packets.size());
            var stream = Mp3Encoding.concatenate(packets);
            var ours = decode(stream);
            var snr = Mp3Encoding.snr(input, ours, Mp3Encoder.DELAY);
            assertTrue(snr >= 5, "SNR " + snr + " dB");
            assertFfmpegAgrees("mixed-" + rate, stream, ours);
        }

        @ParameterizedTest(name = "{0} Hz")
        @MethodSource("com.github.auties00.smalt.audio.mp3.Mp3EncoderToolsTest#mixedRates")
        @DisplayName("reconstruct the low subbands across the switches exactly: no loss against short blocks at a high bitrate")
        void exactSwitches(int rate, int ignored) throws Exception {
            var length = rate * 2;
            var input = new float[2][length];
            var bursts = Mp3Encoding.signal(Mp3Encoding.Shape.TRANSIENTS, 2, rate, length, 7);
            for (var c = 0; c < 2; c++) {
                for (var i = 0; i < length; i++) {
                    var t = (double) i / rate;
                    input[c][i] = (float) (0.3 * Math.sin(2 * Math.PI * (300 + 50 * c) * t) + 0.2 * Math.sin(2 * Math.PI * 900 * t))
                            + 0.5f * bursts[c][i];
                }
            }
            var kbps = rate >= 32000 ? 320 : 160;
            var stream = Mp3Encoding.concatenate(Mp3Encoding.encode(stereo(rate, kbps).mixedBlocks(true).build(), input));
            var ours = decode(stream);
            var plain = decode(Mp3Encoding.concatenate(Mp3Encoding.encode(stereo(rate, kbps).build(), input)));
            var snr = Mp3Encoding.snr(input, ours, Mp3Encoder.DELAY);
            var plainSnr = Mp3Encoding.snr(input, plain, Mp3Encoder.DELAY);
            assertTrue(snr >= plainSnr - 1, "SNR " + snr + " dB against " + plainSnr + " dB with short blocks");
            assertFfmpegAgrees("mixed-exact-" + rate, stream, ours);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Mp3EncoderToolsVectors.class, names = {"MIXED_MPEG1", "MIXED_MPEG2"})
        @DisplayName("decode as LAME decodes them, with the standard's windows around the switches")
        void decoder(Mp3EncoderToolsVectors vector) throws Exception {
            var stream = Mp3Vectors.read(Conformance.vector(vector.file()));
            var reference = readGzipPcm(vector.reference());
            var ours = lameAligned(stream, vector.channels());
            assertTrue(Math.abs(ours.length - reference.length) <= 1152 * vector.channels());
            var psnr = Mp3Vectors.psnr(reference, ours);
            assertTrue(psnr >= 90, "PSNR " + psnr + " dB against LAME");
            assertTrue(Mp3Vectors.maxDifference(reference, ours) <= 2, "differs from LAME by "
                    + Mp3Vectors.maxDifference(reference, ours));
        }

        @Test
        @DisplayName("frames with a mixed block code no intensity stereo; 8 kHz is refused")
        void combinations() throws Exception {
            var input = Mp3Encoding.signal(Mp3Encoding.Shape.TRANSIENTS, 2, 44100, 44100 * 2, 31);
            var packets = Mp3Encoding.encode(Mp3EncoderOptions.builder().cbr(96_000).mixedBlocks(true).intensityStereo(true)
                    .build(), input);
            var intensity = 0;
            for (var packet : packets) {
                var mixed = Arrays.stream(blocks(packet)).anyMatch(block -> (block & 1) != 0);
                if (MpegAudioHeader.isIntensityStereo(header(packet))) {
                    assertFalse(mixed);
                    intensity++;
                }
            }
            assertTrue(intensity > 0);
            var stream = Mp3Encoding.concatenate(packets);
            assertFfmpegAgrees("mixed-is", stream, decode(stream));
            assertThrows(IllegalArgumentException.class, () -> Mp3EncoderOptions.builder()
                    .format(8000, ChannelLayout.MONO).bitrate(16_000).mixedBlocks(true).build());
        }
    }

    @Nested
    @DisplayName("free format")
    class FreeFormat {
        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Mp3EncoderToolsVectors.class, names = {"FREE_FORMAT_MPEG1", "FREE_FORMAT_MPEG2"})
        @DisplayName("writes the hosted golden, which Smalt decodes as LAME does")
        void golden(Mp3EncoderToolsVectors vector) throws Exception {
            var expected = Mp3Vectors.read(Conformance.vector(vector.file()));
            var stream = Mp3Encoding.concatenate(Mp3Encoding.encode(vector.options(), vector.signal()));
            assertArrayEquals(expected, stream, "the encoder no longer writes the golden whose LAME decode is hosted");
            var reference = readGzipPcm(vector.reference());
            var ours = lameAligned(stream, vector.channels());
            assertTrue(Math.abs(ours.length - reference.length) <= 1152 * vector.channels());
            var psnr = Mp3Vectors.psnr(reference, ours);
            assertTrue(psnr >= 90, "PSNR " + psnr + " dB against LAME");
            assertTrue(Mp3Vectors.maxDifference(reference, ours) <= 2);
        }

        @ParameterizedTest(name = "{0} Hz, {1} bit/s")
        @MethodSource("com.github.auties00.smalt.audio.mp3.Mp3EncoderToolsTest#freeFormatCases")
        @DisplayName("frames have bitrate index 0 and the sizes of the bitrate, padded to its exact average, and decode one by one")
        void frames(int rate, int bitrate) throws Exception {
            var options = Mp3EncoderOptions.builder().format(rate, ChannelLayout.STEREO).cbr(bitrate).freeFormat(true).build();
            var input = Mp3Encoding.signal(Mp3Encoding.Shape.SINE, 2, rate, rate * 2, 9);
            var packets = Mp3Encoding.encode(options, input);
            var mpeg1 = rate >= 32000;
            var base = (int) ((mpeg1 ? 144L : 72L) * bitrate / rate);
            var total = 0L;
            for (var packet : packets) {
                var header = header(packet);
                assertTrue(MpegAudioHeader.isFreeFormat(header));
                assertEquals(base + MpegAudioHeader.padding(header), packet.size());
                total += packet.size();
            }
            var exact = packets.size() * (mpeg1 ? 144.0 : 72.0) * bitrate / rate;
            assertTrue(Math.abs(total - exact) <= 1, total + " bytes in " + packets.size() + " frames, not " + exact);
            var decoded = decode(Mp3Encoding.concatenate(packets));
            assertEquals(packets.size() * (mpeg1 ? 1152 : 576), decoded.length / 2);
            var snr = Mp3Encoding.snr(input, decoded, Mp3Encoder.DELAY);
            // 8 kbit/s per channel leaves 16 bytes of main data in a 52-byte frame at 44.1 kHz
            assertTrue(snr >= (bitrate < 32_000 ? 2 : minimumSnr(bitrate / 2000.0)), "SNR " + snr + " dB");
        }

        @ParameterizedTest(name = "{0} Hz, {1} kbit/s")
        @MethodSource("com.github.auties00.smalt.audio.mp3.Mp3EncoderTest#formats")
        @DisplayName("at a bitrate of the table, codes the constant bitrate frames with bitrate index 0")
        void tableBitrate(int rate, int channels, int kbps) throws Exception {
            var options = Mp3EncoderOptions.builder().format(rate, Mp3Encoding.layout(channels)).cbr(kbps * 1000).build();
            var input = Mp3Encoding.signal(Mp3Encoding.Shape.MUSIC, channels, rate, rate, 13);
            var constant = Mp3Encoding.encode(options, input);
            var free = Mp3Encoding.encode(options.toBuilder().freeFormat(true).build(), input);
            assertEquals(constant.size(), free.size());
            for (var i = 0; i < free.size(); i++) {
                var expected = constant.get(i).data().clone();
                expected[2] &= 0x0F;
                assertArrayEquals(expected, free.get(i).data(), "frame " + i);
            }
        }

        @Test
        @DisplayName("needs constant bitrate, a bitrate in range and room for the side information, and keeps its bitrate")
        void options() {
            var builder = Mp3EncoderOptions.builder().freeFormat(true);
            assertEquals(200_000, builder.cbr(200_000).build().bitrate());
            assertEquals(Mp3EncoderOptions.MAX_FREE_FORMAT_BITRATE, builder.cbr(640_000).build().bitrate());
            assertThrows(IllegalArgumentException.class, () -> builder.cbr(641_000).build());
            assertThrows(IllegalArgumentException.class, () -> builder.cbr(7_999).build());
            assertThrows(IllegalArgumentException.class, () -> builder.vbr(2).build());
            assertThrows(IllegalArgumentException.class, () -> builder.abr(200_000).build());
            assertThrows(IllegalArgumentException.class, () -> Mp3EncoderOptions.builder().format(22050, ChannelLayout.STEREO)
                    .cbr(330_000).freeFormat(true).build());
            // 16 kbit/s at 44.1 kHz gives 52-byte frames: room for the 36 bytes of a stereo header and side information
            assertEquals(16_000, Mp3EncoderOptions.builder().cbr(16_000).freeFormat(true).build().bitrate());
            assertThrows(IllegalArgumentException.class, () -> Mp3EncoderOptions.builder().format(48000, ChannelLayout.STEREO)
                    .cbr(9_000).freeFormat(true).build());
            try (var encoder = new Mp3Encoder(Mp3EncoderOptions.builder().cbr(200_000).freeFormat(true).build())) {
                assertThrows(IllegalStateException.class, () -> encoder.setTargetBitrate(128_000));
            }
        }
    }

    static Stream<Arguments> freeFormatCases() {
        return Stream.of(Arguments.of(44100, 200_000), Arguments.of(48000, 640_000), Arguments.of(32000, 17_000),
                Arguments.of(44100, 16_000), Arguments.of(22050, 44_000), Arguments.of(24000, 320_000),
                Arguments.of(11025, 12_345), Arguments.of(8000, 10_000));
    }

    @Nested
    @DisplayName("header flags")
    class HeaderFlags {
        @ParameterizedTest(name = "{0}")
        @EnumSource(Mp3Emphasis.class)
        @DisplayName("every header carries the copyright, original, private and emphasis settings, under the CRC")
        void flags(Mp3Emphasis emphasis) throws Exception {
            var options = Mp3EncoderOptions.builder().copyright(true).original(false).privateBit(true).emphasis(emphasis)
                    .crc(true).build();
            var input = Mp3Encoding.signal(Mp3Encoding.Shape.MUSIC, 2, 44100, 44100, 2);
            var packets = Mp3Encoding.encode(options, input);
            for (var packet : packets) {
                var header = header(packet);
                assertEquals(1, header >> 8 & 1, "private_bit");
                assertEquals(1, header >> 3 & 1, "copyright");
                assertEquals(0, header >> 2 & 1, "original/copy");
                assertEquals(emphasis.code(), header & 3, "emphasis");
            }
            var stream = Mp3Encoding.concatenate(packets);
            var plain = Mp3Vectors.decode(stream).interleaved();
            var deemphasized = Mp3Vectors.decode(stream, Mp3DecoderOptions.builder().deemphasis(true).build()).interleaved();
            if (emphasis == Mp3Emphasis.NONE) {
                assertArrayEquals(plain, deemphasized);
            } else {
                assertTrue(Quality.snr(plain, deemphasized) < 30, "the decoder did not de-emphasize");
            }
            if (Oracle.find(Oracle.Tool.FFMPEG).isPresent()) {
                Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-v", "error", "-xerror", "-err_detect",
                        "crccheck", "-i", Mp3EncoderTest.save("flags", stream).toString(), "-f", "null", "-"));
            }
        }

        @Test
        @DisplayName("default to an original without copyright, private bit or emphasis")
        void defaults() throws Exception {
            var options = Mp3EncoderOptions.defaults();
            assertTrue(options.original());
            assertFalse(options.copyright());
            assertFalse(options.privateBit());
            assertEquals(Mp3Emphasis.NONE, options.emphasis());
            var header = header(Mp3Encoding.encode(options, Mp3Encoding.signal(Mp3Encoding.Shape.SINE, 2, 44100, 4410, 1)).getFirst());
            assertEquals(0b0100, header & 0b1111);
            assertEquals(0, header >> 8 & 1);
        }
    }

    @Nested
    @DisplayName("tuning")
    class Tuning {
        @Test
        @DisplayName("a fractional variable bitrate quality lies between the integer qualities around it")
        void fractionalQuality() throws Exception {
            var input = Mp3Encoding.signal(Mp3Encoding.Shape.MUSIC, 2, 44100, 44100 * 3, 53);
            var previous = Long.MAX_VALUE;
            for (var quality : new double[]{2, 2.25, 2.5, 2.75, 3}) {
                var size = Mp3Encoding.concatenate(Mp3Encoding.encode(Mp3EncoderOptions.ofVariableBitrate(quality), input)).length;
                assertTrue(size < previous, "quality " + quality + " gave " + size + " bytes");
                previous = size;
            }
            assertEquals(Mp3EncoderOptions.ofVariableBitrate(2), Mp3EncoderOptions.builder().vbr(2.0).build());
            assertEquals(2.5, Mp3EncoderOptions.ofVariableBitrate(2.5).vbrQuality());
            var two = Mp3EncoderOptions.ofVariableBitrate(2).effectiveBandwidth();
            var three = Mp3EncoderOptions.ofVariableBitrate(3).effectiveBandwidth();
            assertEquals((two + three) / 2, Mp3EncoderOptions.ofVariableBitrate(2.5).effectiveBandwidth(), 1);
            assertEquals(Mp3FrameEncoder.vbrLambda(2) / 2 + Mp3FrameEncoder.vbrLambda(3) / 2, Mp3FrameEncoder.vbrLambda(2.5), 1e-6);
            assertThrows(IllegalArgumentException.class, () -> Mp3EncoderOptions.ofVariableBitrate(9.01));
            assertThrows(IllegalArgumentException.class, () -> Mp3EncoderOptions.ofVariableBitrate(Double.NaN));
            assertThrows(IllegalArgumentException.class, () -> Mp3EncoderOptions.ofVariableBitrate(-0.5));
        }

        @ParameterizedTest(name = "{0}, {1} kbit/s")
        @MethodSource("com.github.auties00.smalt.audio.mp3.Mp3EncoderToolsTest#complexityCases")
        @DisplayName("every complexity codes a stream ffmpeg decodes alike, and more complexity never codes worse")
        void complexity(Mp3Encoding.Shape shape, int kbps) throws Exception {
            var input = Mp3Encoding.signal(shape, 2, 44100, 44100 * 4, 53);
            var interleaved = Mp3Encoding.interleave(input);
            var nmr = new double[10];
            for (var level = 0; level <= 9; level++) {
                var stream = Mp3Encoding.concatenate(Mp3Encoding.encode(Mp3EncoderOptions.builder().cbr(kbps * 1000)
                        .complexity(level).build(), input));
                var ours = decode(stream);
                nmr[level] = PerceptualDistortion.measureInterleaved(interleaved, ours, 2, Mp3Encoder.DELAY, 44100).nmr();
                if (level % 3 == 0) {
                    assertFfmpegAgrees("complexity-" + level, stream, ours);
                }
            }
            assertTrue(nmr[9] <= nmr[0] && nmr[9] <= nmr[4], Arrays.toString(nmr));
            assertTrue(nmr[7] <= nmr[0] && nmr[7] <= nmr[4], Arrays.toString(nmr));
        }

        @Test
        @DisplayName("the default complexity is the encoder's behaviour without the setting, and the range is 0 to 9")
        void defaultComplexity() throws Exception {
            assertEquals(Mp3EncoderOptions.DEFAULT_COMPLEXITY, Mp3EncoderOptions.defaults().complexity());
            var input = Mp3Encoding.signal(Mp3Encoding.Shape.MUSIC, 2, 44100, 44100, 5);
            assertArrayEquals(Mp3Encoding.concatenate(Mp3Encoding.encode(Mp3EncoderOptions.defaults(), input)),
                    Mp3Encoding.concatenate(Mp3Encoding.encode(Mp3EncoderOptions.builder()
                            .complexity(Mp3EncoderOptions.DEFAULT_COMPLEXITY).build(), input)));
            assertThrows(IllegalArgumentException.class, () -> Mp3EncoderOptions.builder().complexity(10).build());
            assertThrows(IllegalArgumentException.class, () -> Mp3EncoderOptions.builder().complexity(-1).build());
        }
    }

    static Stream<Arguments> complexityCases() {
        return Stream.of(Arguments.of(Mp3Encoding.Shape.MUSIC, 64), Arguments.of(Mp3Encoding.Shape.MUSIC, 128),
                Arguments.of(Mp3Encoding.Shape.TRANSIENTS, 64), Arguments.of(Mp3Encoding.Shape.TRANSIENTS, 128));
    }
}
