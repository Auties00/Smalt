package com.github.auties00.smalt.audio.aac;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.audio.aac.internal.usac.UsacConfig;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the encoder's USAC (xHE-AAC) profile: the {@code UsacConfig} it declares, that ffmpeg's USAC decoder decodes
 * its M4A files cleanly and as this module's USAC decoder does within the 16-bit criterion, the independent frames, the
 * exact constant bitrate, a coding quality at least that of AAC Low Complexity at the same bitrate, and the noise
 * filling.
 */
class UsacEncoderTest {
    @TempDir
    Path directory;

    static AacEncoderOptions options(int rate, ChannelLayout layout, int bitrate, boolean noiseFilling) {
        return AacEncoderOptions.builder().profile(AacProfile.USAC).format(rate, layout).bitrate(bitrate)
                .noiseSubstitution(noiseFilling).build();
    }

    /**
     * Returns the layout of a channel configuration with {@code channels} channels: mono, stereo, 3.0, 4.0 (with a
     * back center), 5.0 or 5.1.
     */
    static ChannelLayout layout(int channels) {
        return switch (channels) {
            case 3 -> new ChannelLayout(List.of(Speaker.FRONT_LEFT, Speaker.FRONT_RIGHT, Speaker.FRONT_CENTER));
            case 4 -> new ChannelLayout(List.of(Speaker.FRONT_LEFT, Speaker.FRONT_RIGHT, Speaker.FRONT_CENTER,
                    Speaker.BACK_CENTER));
            default -> ChannelLayout.defaultFor(channels);
        };
    }

    @ParameterizedTest(name = "{0} channels, noise filling {1}")
    @CsvSource({"1, false", "2, true", "3, false", "4, true", "5, true", "6, false"})
    @DisplayName("the AudioSpecificConfig declares a 1024-sample USAC stream of the layout's elements and a fill element")
    void configuration(int channels, boolean noiseFilling) throws MediaException.Malformed {
        var encoder = new AacEncoder(options(48000, layout(channels), 64000 * channels,
                noiseFilling));
        var config = UsacConfig.parseAudioSpecificConfig(encoder.codecConfig().orElseThrow());
        assertEquals(48000, config.samplingFrequency());
        assertEquals(1, config.coreSbrFrameLengthIndex());
        assertEquals(channels, config.channelConfigurationIndex());
        assertEquals(channels, config.outputChannels());
        var elements = config.elements();
        var last = elements.getLast();
        assertEquals(UsacConfig.EXT, last.type());
        assertEquals(UsacConfig.EXT_FILL, last.extensionType());
        var coded = 0;
        for (var element : elements.subList(0, elements.size() - 1)) {
            assertFalse(element.timeWarping());
            assertEquals(noiseFilling && element.type() != UsacConfig.LFE, element.noiseFilling());
            coded += element.outputChannels();
        }
        assertEquals(channels, coded);
        assertEquals(1024, encoder.frameSize());
        assertEquals(1024, encoder.delay());
    }

    @ParameterizedTest(name = "{0} Hz, {1} channels, {2} bit/s, {3}")
    @CsvSource({"48000, 2, 96000, MUSIC", "44100, 1, 48000, SPEECH", "32000, 2, 64000, TRANSIENTS",
            "48000, 5, 240000, MUSIC", "48000, 4, 192000, TRANSIENTS", "96000, 2, 192000, NOISE",
            "8000, 1, 12000, SPEECH", "22050, 2, 32000, MUSIC"})
    @DisplayName("ffmpeg decodes the M4A file cleanly and as this decoder does, within the 16-bit criterion")
    void ffmpeg(int rate, int channels, int bitrate, TestSignals.Kind kind) throws Exception {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var options = options(rate, layout(channels), bitrate, false);
        var encoded = HeAacEncoderTest.encode(options, TestSignals.generate(kind, rate, channels, 3));
        var reference = ffmpegDecode("usac-" + rate + "-" + channels + "-" + kind, encoded, options);
        var mine = HeAacEncoderTest.decode(encoded, rate);
        for (var c = 0; c < channels; c++) {
            var length = Math.min(reference[c].length, mine.planes()[c].length);
            assertTrue(length >= mine.planes()[c].length - 1024, "ffmpeg decodes every frame");
            var error = HeAacConformanceTest.difference(Arrays.copyOf(reference[c], length),
                    Arrays.copyOf(mine.planes()[c], length));
            assertTrue(error[0] <= AacConformanceTest.RMS_LIMIT, "channel " + c + ": RMS " + error[0]);
            assertTrue(error[1] <= AacConformanceTest.PEAK_LIMIT, "channel " + c + ": peak " + error[1]);
        }
    }

    /**
     * Noise filling draws its noise from each decoder's random generator, so the two decodes differ in waveform
     * where it fills; they must agree in the energy of every third-octave band.
     */
    @ParameterizedTest(name = "{0} Hz, {1} channels, {2} bit/s, {3}")
    @CsvSource({"24000, 1, 24000, MUSIC", "48000, 2, 48000, TRANSIENTS", "16000, 1, 16000, SPEECH",
            "44100, 2, 40000, NOISE"})
    @DisplayName("with noise filling, ffmpeg decodes the M4A file cleanly and to this decoder's band energies")
    void ffmpegNoiseFilling(int rate, int channels, int bitrate, TestSignals.Kind kind) throws Exception {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var options = options(rate, layout(channels), bitrate, true);
        var encoded = HeAacEncoderTest.encode(options, TestSignals.generate(kind, rate, channels, 3));
        var reference = ffmpegDecode("usac-nf-" + rate + "-" + channels + "-" + kind, encoded, options);
        var mine = HeAacEncoderTest.decode(encoded, rate);
        var top = options.effectiveBandwidth();
        for (var c = 0; c < channels; c++) {
            var length = Math.min(reference[c].length, mine.planes()[c].length) - rate / 2;
            for (var low = 200.0; low * 1.26 <= top; low *= 1.26) {
                var theirs = HeAacEncoderTest.bandEnergy(reference[c], rate / 2, length, low, low * 1.26, rate);
                var ours = HeAacEncoderTest.bandEnergy(mine.planes()[c], rate / 2, length, low, low * 1.26, rate);
                if (ours > 1e-6) {
                    var difference = Math.abs(10 * Math.log10((theirs + 1e-12) / ours));
                    assertTrue(difference <= 0.5, "channel " + c + ", " + Math.round(low) + " Hz: " + difference
                            + " dB apart");
                }
            }
        }
    }

    @Test
    @DisplayName("ffmpeg decodes variable bitrate, retargeted and loudness-declaring streams as this decoder does")
    void ffmpegModes() throws Exception {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var input = TestSignals.generate(TestSignals.Kind.MUSIC, 48000, 2, 4);
        var variable = AacEncoderOptions.builder().profile(AacProfile.USAC).format(48000, ChannelLayout.STEREO)
                .bitrate(64000).bitrateMode(AacBitrateMode.VBR).programLoudness(-20).build();
        var encoder = new AacEncoder(options(48000, ChannelLayout.STEREO, 128000, false));
        var packets = new ArrayList<Packet>();
        var half = input[0].length / 2;
        for (var part = 0; part < 2; part++) {
            var planes = new float[2][];
            for (var c = 0; c < 2; c++) {
                planes[c] = Arrays.copyOfRange(input[c], part * half, (part + 1) * half);
            }
            Codecs.encode(encoder, new AudioBuffer(ChannelLayout.STEREO, 48000, planes, half),
                    packets::add);
            encoder.setTargetBitrate(32000);
        }
        Codecs.finish(encoder, packets::add);
        var retargeted = new HeAacEncoderTest.Encoded(encoder, packets, encoder.codecConfig().orElseThrow());
        var cases = List.of(HeAacEncoderTest.encode(variable, input), retargeted);
        for (var i = 0; i < cases.size(); i++) {
            var encoded = cases.get(i);
            var reference = ffmpegDecode("usac-mode-" + i, encoded, encoded.encoder().options());
            var mine = HeAacEncoderTest.decode(encoded, 48000).planes();
            for (var c = 0; c < 2; c++) {
                var length = Math.min(reference[c].length, mine[c].length);
                var error = HeAacConformanceTest.difference(Arrays.copyOf(reference[c], length),
                        Arrays.copyOf(mine[c], length));
                assertTrue(error[0] <= AacConformanceTest.RMS_LIMIT, "case " + i + ", channel " + c + ": RMS "
                        + error[0]);
                assertTrue(error[1] <= AacConformanceTest.PEAK_LIMIT, "case " + i + ", channel " + c + ": peak "
                        + error[1]);
            }
        }
    }

    /** Writes an M4A file, checks that ffmpeg decodes it cleanly and returns ffmpeg's decode. */
    private float[][] ffmpegDecode(String name, HeAacEncoderTest.Encoded encoded, AacEncoderOptions options)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded, InterruptedException {
        var test = new HeAacEncoderTest();
        test.directory = directory;
        var file = test.mp4(name, encoded, options);
        Oracle.assertDecodesCleanly(file);
        return AacTestSupport.deinterleave(Oracle.decodeAudio(file), options.layout().channels());
    }

    /**
     * Checks the layouts that ffmpeg 8.0's USAC decoder does not decode with this decoder: every channel comes back
     * on its own loudspeaker. ffmpeg does not implement the LFE element of 5.1 (it stops with "Not yet implemented in
     * FFmpeg"), and it outputs an uncorrelated signal as the front center of channel configuration 3 (correlation 0.1
     * with every input channel), while it decodes the same single channel element as this decoder does in
     * configurations 1, 4 and 5, whose element syntax is the same.
     */
    @ParameterizedTest(name = "{0} channels")
    @CsvSource({"3", "6"})
    @DisplayName("3.0 and 5.1 streams decode every channel on its own loudspeaker")
    void surround(int channels) throws Exception {
        var input = TestSignals.generate(TestSignals.Kind.MUSIC, 48000, channels, 3);
        if (channels == 6) {
            for (var i = 0; i < input[3].length; i++) {
                input[3][i] = (float) (0.4 * Math.sin(2 * Math.PI * 60 * i / 48000.0));
            }
        }
        var encoded = HeAacEncoderTest.encode(options(48000, layout(channels), 64000 * channels, false), input);
        var decoded = aligned(HeAacEncoderTest.decode(encoded, 48000).planes(), input);
        for (var c = 0; c < channels; c++) {
            var snr = TestSignals.segmentalSnr(new float[][]{input[c]}, new float[][]{decoded[c]});
            assertTrue(snr >= 12, "channel " + c + ": segmental SNR " + snr + " dB");
            for (var other = 0; other < channels; other++) {
                if (other != c) {
                    var crossed = TestSignals.segmentalSnr(new float[][]{input[other]}, new float[][]{decoded[c]});
                    assertTrue(crossed < snr - 6, "channel " + c + " resembles input " + other);
                }
            }
        }
    }

    @Test
    @DisplayName("an independent frame starts each second; a decoder started there joins the full decode")
    void randomAccess() throws Exception {
        var input = TestSignals.generate(TestSignals.Kind.MUSIC, 48000, 2, 4);
        var encoded = HeAacEncoderTest.encode(options(48000, ChannelLayout.STEREO, 96000, false), input);
        var packets = encoded.packets();
        for (var i = 0; i < packets.size(); i++) {
            var key = i % 47 == 0;
            assertEquals(key, packets.get(i).keyframe(), "packet " + i);
            assertEquals(key, (packets.get(i).data()[0] & 0x80) != 0, "usacIndependencyFlag of frame " + i);
        }
        var full = HeAacEncoderTest.decode(encoded, 48000).planes();
        var tail = new HeAacEncoderTest.Encoded(encoded.encoder(), packets.subList(94, packets.size()),
                encoded.config());
        var joined = HeAacEncoderTest.decode(tail, 48000).planes();
        var offset = 94 * 1024;
        for (var c = 0; c < 2; c++) {
            var error = HeAacConformanceTest.difference(Arrays.copyOfRange(full[c], offset + 1024, full[c].length),
                    Arrays.copyOfRange(joined[c], 1024, full[c].length - offset));
            assertTrue(error[0] <= AacConformanceTest.RMS_LIMIT, "channel " + c + ": RMS " + error[0]);
            assertTrue(error[1] <= AacConformanceTest.PEAK_LIMIT, "channel " + c + ": peak " + error[1]);
        }
    }

    @ParameterizedTest(name = "{0} at {1} bit/s")
    @CsvSource({"MUSIC, 32000", "MUSIC, 64000", "MUSIC, 128000", "SPEECH, 48000", "TRANSIENTS, 96000"})
    @DisplayName("codes at least as well as AAC Low Complexity at the same bitrate")
    void quality(TestSignals.Kind kind, int bitrate) throws Exception {
        var input = TestSignals.generate(kind, 48000, 2, 4);
        var usac = HeAacEncoderTest.encode(options(48000, ChannelLayout.STEREO, bitrate, false), input);
        var plain = HeAacEncoderTest.encode(AacEncoderOptions.builder().format(48000, ChannelLayout.STEREO)
                .bitrate(bitrate).build(), input);
        var snr = TestSignals.segmentalSnr(input, aligned(
                HeAacEncoderTest.decode(usac, 48000).planes(), input));
        var reference = TestSignals.segmentalSnr(input, aligned(
                HeAacEncoderTest.decode(plain, 48000).planes(), input));
        assertTrue(snr >= reference, "USAC: segmental SNR " + snr + " dB, LC " + reference + " dB");
    }

    @ParameterizedTest(name = "{0} bit/s")
    @CsvSource({"24000", "64000", "160000"})
    @DisplayName("constant bitrate frames average the bitrate exactly")
    void constantBitrate(int bitrate) throws Exception {
        var input = TestSignals.generate(TestSignals.Kind.MUSIC, 48000, 2, 6);
        var encoded = HeAacEncoderTest.encode(options(48000, ChannelLayout.STEREO, bitrate, false), input);
        var seconds = encoded.packets().size() * 1024.0 / 48000;
        var actual = encoded.bytes() * 8 / seconds;
        var reservoir = 2 * 6144 / seconds;
        assertEquals(bitrate, actual, reservoir, "bitrate " + actual);
        for (var packet : encoded.packets()) {
            assertTrue(packet.size() * 8 <= 2 * 6144, "a frame of " + packet.size() + " bytes");
        }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"MUSIC", "NOISE", "SPEECH"})
    @DisplayName("noise filling leaves fewer spectral holes at a low bitrate, without raising the band energies")
    void noiseFilling(TestSignals.Kind kind) throws Exception {
        var input = TestSignals.generate(kind, 48000, 1, 4);
        var plain = HeAacEncoderTest.encode(options(48000, ChannelLayout.MONO, 24000, false), input);
        var filled = HeAacEncoderTest.encode(options(48000, ChannelLayout.MONO, 24000, true), input);
        var top = plain.encoder().options().effectiveBandwidth();
        var withoutNoise = HeAacEncoderTest.decode(plain, 48000).planes()[0];
        var withNoise = HeAacEncoderTest.decode(filled, 48000).planes()[0];
        var holesWithout = holes(input[0], withoutNoise, 3750, top);
        var holesWith = holes(input[0], withNoise, 3750, top);
        assertTrue(holesWithout >= 20 && holesWith < holesWithout / 2, holesWith + " holes with noise filling, "
                + holesWithout + " without");
        for (var low = 3750.0; low * 1.26 <= top; low *= 1.26) {
            var reference = HeAacEncoderTest.bandEnergy(input[0], 24000, input[0].length - 48000, low, low * 1.26,
                    48000);
            var decoded = HeAacEncoderTest.bandEnergy(Arrays.copyOfRange(withNoise, 1024, withNoise.length), 24000,
                    input[0].length - 48000, low, low * 1.26, 48000);
            var excess = 10 * Math.log10(decoded / reference);
            assertTrue(excess <= 3, Math.round(low) + " Hz: " + excess + " dB above the input");
        }
    }

    /**
     * Counts the spectral holes of a decode: the 250 Hz bands from {@code low} to {@code top} of the 2048-sample blocks
     * after the first half second whose energy falls more than 6 dB below the input's.
     */
    private static int holes(float[] input, float[] decoded, double low, double top) {
        var holes = 0;
        var aligned = Arrays.copyOfRange(decoded, 1024, decoded.length);
        for (var start = 24000; start + 2048 <= input.length - 2048; start += 2048) {
            for (var band = low; band + 250 <= top; band += 250) {
                var reference = HeAacEncoderTest.bandEnergy(input, start, 2048, band, band + 250, 48000);
                var test = HeAacEncoderTest.bandEnergy(aligned, start, 2048, band, band + 250, 48000);
                if (reference > 1e-6 && test < reference / 4) {
                    holes++;
                }
            }
        }
        return holes;
    }

    /**
     * Codes frames that change abruptly between silence, full-scale noise, sparse tones far apart in level and
     * clicks, where the scalefactors of the bands noise filling fills span the widest range their 60-step differences
     * allow, and checks that every frame decodes.
     */
    @ParameterizedTest(name = "{0} channels at {1} bit/s, noise filling {2}")
    @CsvSource({"1, 12000, true", "2, 32000, true", "2, 256000, true", "1, 64000, false", "2, 12000, false"})
    @DisplayName("abrupt and extreme content codes into frames that decode")
    void robustness(int channels, int bitrate, boolean noiseFilling) throws Exception {
        var random = new Random(bitrate + channels);
        var input = new float[channels][48000 * 3];
        for (var start = 0; start < input[0].length; start += 1024) {
            var kind = random.nextInt(5);
            var frequency = 50 + random.nextInt(23000);
            var level = Math.pow(10, -random.nextInt(10));
            for (var c = 0; c < channels; c++) {
                for (var i = start; i < Math.min(start + 1024, input[c].length); i++) {
                    input[c][i] = (float) switch (kind) {
                        case 0 -> 0;
                        case 1 -> random.nextGaussian() * 0.5;
                        case 2 -> Math.sin(2 * Math.PI * frequency * i / 48000.0)
                                + level * Math.sin(2 * Math.PI * (frequency / 3.0) * i / 48000.0);
                        case 3 -> i == start + 500 ? 1 : 0;
                        default -> level * random.nextGaussian();
                    };
                }
            }
        }
        var encoded = HeAacEncoderTest.encode(options(48000, layout(channels), bitrate, noiseFilling), input);
        var decoded = HeAacEncoderTest.decode(encoded, 48000).planes();
        for (var plane : decoded) {
            assertTrue(plane.length >= input[0].length, "every frame decodes");
            for (var value : plane) {
                assertTrue(Float.isFinite(value), "finite samples");
            }
        }
    }

    @Test
    @DisplayName("the program loudness goes into the configuration, and a decoder normalizes the program with it")
    void programLoudness() throws Exception {
        var input = TestSignals.generate(TestSignals.Kind.MUSIC, 48000, 2, 3);
        for (var plane : input) {
            for (var i = 0; i < plane.length; i++) {
                plane[i] *= 0.25f;
            }
        }
        var options = AacEncoderOptions.builder().profile(AacProfile.USAC).format(48000, ChannelLayout.STEREO)
                .bitrate(96000).programLoudness(-14).samplePeak(-6).build();
        var encoded = HeAacEncoderTest.encode(options, input);
        var config = UsacConfig.parseAudioSpecificConfig(encoded.config());
        assertTrue(config.loudnessInfo() != null && config.loudnessInfo().length > 0, "loudnessInfoSet");
        var plain = HeAacEncoderTest.decode(encoded, 48000).planes();
        var track = AudioTrack.builder().id(1).codec(Codec.AAC).timeBase(Rational.timeBaseOf(48000))
                .codecConfig(encoded.config()).sampleRate(48000).build();
        try (var decoder = new AacDecoder(track, AacDecoderOptions.builder().targetLevel(4 * 24).build())) {
            var normalized = AacTestSupport.decodeAll(decoder, encoded.frames()).planes();
            var gain = 10 * Math.log10(energy(normalized) / energy(plain));
            assertEquals(-10, gain, 0.25, "normalization gain");
        }
    }

    /** Returns the energy of every channel from the first to the last second. */
    private static double energy(float[][] planes) {
        var sum = 0.0;
        for (var plane : planes) {
            for (var i = 48000; i < plane.length - 48000; i++) {
                sum += (double) plane[i] * plane[i];
            }
        }
        return sum;
    }

    @Test
    @DisplayName("USAC takes 1024-sample frames, channel configurations 1 to 7, no DRC or downmix metadata and no"
            + " intensity stereo")
    void contract() {
        assertThrows(IllegalArgumentException.class, () -> AacEncoderOptions.builder().profile(AacProfile.USAC)
                .frameLength(960).build());
        assertThrows(IllegalArgumentException.class, () -> options(48000, ChannelLayout.SURROUND_7_1, 256000, false));
        assertThrows(IllegalArgumentException.class, () -> AacEncoderOptions.builder().profile(AacProfile.USAC)
                .programLoudness(-23).dynamicRangeProfile(AacDynamicRangeProfile.FILM_STANDARD).build());
        assertThrows(IllegalArgumentException.class, () -> AacEncoderOptions.builder().profile(AacProfile.USAC)
                .intensityStereo(true).build());
        assertEquals(AacProfile.USAC, options(48000, ChannelLayout.STEREO, 64000, true).profile());
    }

    /** Drops the 1024-sample encoder delay. */
    static float[][] aligned(float[][] planes, float[][] input) {
        var out = new float[planes.length][];
        for (var c = 0; c < planes.length; c++) {
            out[c] = java.util.Arrays.copyOfRange(planes[c], 1024, 1024 + input[c].length);
        }
        return out;
    }
}
