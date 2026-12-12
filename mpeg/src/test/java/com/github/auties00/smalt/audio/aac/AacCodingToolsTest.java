package com.github.auties00.smalt.audio.aac;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.aac.internal.AacKernels;
import com.github.auties00.smalt.audio.aac.internal.Fft;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Oracle;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks perceptual noise substitution and intensity stereo in the encoder (ISO/IEC 14496-3 subclauses 4.6.13 and
 * 4.6.8.2): the bitstream uses the tools only when enabled, ffmpeg decodes it cleanly and as this decoder does
 * (sample for sample within the 16-bit criterion where the tools are deterministic, band energy for band energy
 * where the decoders draw their own noise), and the decoded signal keeps the input's band energies and stereo image.
 */
class AacCodingToolsTest {
    @TempDir
    Path directory;

    /** Encodes with the tools as given. */
    static HeAacEncoderTest.Encoded encode(AacProfile profile, int rate, ChannelLayout layout, int bitrate,
                                           boolean noise, boolean intensity, float[][] input) throws Exception {
        var options = AacEncoderOptions.builder().profile(profile).format(rate, layout).bitrate(bitrate)
                .noiseSubstitution(noise).intensityStereo(intensity).build();
        return HeAacEncoderTest.encode(options, input);
    }

    /** Returns the decoded planes without the encoder delay. */
    static float[][] aligned(HeAacEncoderTest.Encoded encoded, int rate, int length) throws Exception {
        var planes = HeAacEncoderTest.decode(encoded, rate).planes();
        var delay = encoded.encoder().delay();
        var out = new float[planes.length][];
        for (var c = 0; c < planes.length; c++) {
            out[c] = Arrays.copyOfRange(planes[c], delay, delay + length);
        }
        return out;
    }

    /** Returns a stereo pair whose second channel is the first scaled by {@code gain}. */
    static float[][] panned(int rate, double seconds, float gain) {
        var mono = HeAacEncoderTest.music(rate, 1, seconds)[0];
        var right = new float[mono.length];
        for (var i = 0; i < mono.length; i++) {
            mono[i] *= 0.8f;
            right[i] = gain * mono[i];
        }
        return new float[][]{mono, right};
    }

    /**
     * Returns the energy of {@code right - gain * left} relative to that of {@code right}, in decibels, over the
     * frequencies from {@code low} to {@code high} hertz of 2048-sample blocks under a Blackman-Harris window, whose
     * sidelobes keep the coding noise of the louder low bands out of the measured ones.
     */
    static double departure(float[] left, float[] right, float gain, int rate, double low, double high) {
        var n = 2048;
        var fft = new Fft(n, AacKernels.scalar());
        var first = (int) Math.ceil(low * n / rate);
        var last = (int) Math.floor(high * n / rate);
        var residual = 0.0;
        var energy = 0.0;
        var re = new float[n];
        var im = new float[n];
        for (var start = 0; start + n <= left.length; start += n) {
            for (var which = 0; which < 2; which++) {
                for (var i = 0; i < n; i++) {
                    var phase = 2 * Math.PI * i / n;
                    var window = (float) (0.35875 - 0.48829 * Math.cos(phase) + 0.14128 * Math.cos(2 * phase)
                            - 0.01168 * Math.cos(3 * phase));
                    var value = which == 0 ? right[start + i] - gain * left[start + i] : right[start + i];
                    re[i] = value * window;
                    im[i] = 0;
                }
                fft.transform(re, im);
                var sum = 0.0;
                for (var k = first; k <= last; k++) {
                    var position = fft.position(k);
                    sum += (double) re[position] * re[position] + (double) im[position] * im[position];
                }
                if (which == 0) {
                    residual += sum;
                } else {
                    energy += sum;
                }
            }
        }
        return 10 * Math.log10(residual / energy);
    }

    Path mp4(String name, HeAacEncoderTest.Encoded encoded, AacProfile profile, int rate, ChannelLayout layout)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded, InterruptedException {
        var test = new HeAacEncoderTest();
        test.directory = directory;
        return test.mp4(name, encoded, AacEncoderOptions.builder().profile(profile).format(rate, layout).build());
    }

    @Nested
    @DisplayName("perceptual noise substitution")
    class Noise {
        @Test
        @DisplayName("is off by default and codes noise-like bands when enabled")
        void census() throws Exception {
            var input = HeAacEncoderTest.music(48000, 2, 2);
            var plain = encode(AacProfile.LC, 48000, ChannelLayout.STEREO, 64000, false, false, input);
            var census = BandCensus.of(plain.config(), plain.frames());
            assertEquals(0, census.noiseBands + census.intensityBands, "no tool without the options");
            var tools = encode(AacProfile.LC, 48000, ChannelLayout.STEREO, 64000, true, false, input);
            var withNoise = BandCensus.of(tools.config(), tools.frames());
            assertTrue(withNoise.noiseBands >= withNoise.frames, "noise bands: " + withNoise.noiseBands);
            assertEquals(0, withNoise.intensityBands);
        }

        @ParameterizedTest(name = "{0} bit/s")
        @ValueSource(ints = {32000, 64000, 96000})
        @DisplayName("ffmpeg decodes the noise to this decoder's band energies, which follow the input's")
        void ffmpeg(int bitrate) throws Exception {
            Oracle.assume(Oracle.Tool.FFMPEG);
            var input = HeAacEncoderTest.music(48000, 2, 3);
            var encoded = encode(AacProfile.LC, 48000, ChannelLayout.STEREO, bitrate, true, false, input);
            assertTrue(BandCensus.of(encoded.config(), encoded.frames()).noiseBands > 0);
            var file = mp4("pns-" + bitrate, encoded, AacProfile.LC, 48000, ChannelLayout.STEREO);
            Oracle.assertDecodesCleanly(file);
            var reference = AacTestSupport.deinterleave(Oracle.decodeAudio(file), 2);
            var mine = HeAacEncoderTest.decode(encoded, 48000).planes();
            var decoded = aligned(encoded, 48000, input[0].length);
            var plain = aligned(encode(AacProfile.LC, 48000, ChannelLayout.STEREO, bitrate, false, false, input), 48000,
                    input[0].length);
            for (var c = 0; c < 2; c++) {
                // two decoders draw different noise of the same energy: their 1-second band energies agree
                var decoders = PnsEnergy.meanBandDeviation(reference[c], mine[c], 48000);
                assertTrue(decoders < 0.5, "channel " + c + ": ffmpeg and this decoder differ by " + decoders + " dB");
                var substituted = PnsEnergy.meanBandDeviation(input[c], decoded[c], 48000);
                var waveform = PnsEnergy.meanBandDeviation(input[c], plain[c], 48000);
                assertTrue(substituted <= waveform + 0.5, "channel " + c + ": band energies off by " + substituted
                        + " dB with noise substitution, " + waveform + " dB without");
            }
        }
    }

    @Nested
    @DisplayName("intensity stereo")
    class Intensity {
        @Test
        @DisplayName("codes the correlated bands of a channel pair when enabled")
        void census() throws Exception {
            var input = panned(48000, 2, 0.5f);
            var encoded = encode(AacProfile.LC, 48000, ChannelLayout.STEREO, 64000, false, true, input);
            var census = BandCensus.of(encoded.config(), encoded.frames());
            assertTrue(census.intensityBands >= census.frames, "intensity bands: " + census.intensityBands);
            assertEquals(0, census.noiseBands);
        }

        @ParameterizedTest(name = "gain {0}")
        @ValueSource(floats = {0.5f, -0.5f, 0.125f})
        @DisplayName("ffmpeg decodes it as this decoder does, keeping the level and phase of the second channel")
        void ffmpeg(float gain) throws Exception {
            Oracle.assume(Oracle.Tool.FFMPEG);
            var input = panned(48000, 3, gain);
            var encoded = encode(AacProfile.LC, 48000, ChannelLayout.STEREO, 64000, false, true, input);
            assertTrue(BandCensus.of(encoded.config(), encoded.frames()).intensityBands > 0);
            var file = mp4("is-" + gain, encoded, AacProfile.LC, 48000, ChannelLayout.STEREO);
            Oracle.assertDecodesCleanly(file);
            var reference = AacTestSupport.deinterleave(Oracle.decodeAudio(file), 2);
            var mine = HeAacEncoderTest.decode(encoded, 48000).planes();
            for (var c = 0; c < 2; c++) {
                var length = Math.min(reference[c].length, mine[c].length);
                assertTrue(length >= mine[c].length - 1024, "ffmpeg decodes every frame");
                var error = HeAacConformanceTest.difference(Arrays.copyOf(reference[c], length),
                        Arrays.copyOf(mine[c], length));
                assertTrue(error[0] <= AacConformanceTest.RMS_LIMIT, "channel " + c + ": RMS " + error[0]);
                assertTrue(error[1] <= AacConformanceTest.PEAK_LIMIT, "channel " + c + ": peak " + error[1]);
            }
            // at 32 kbit/s per channel intensity stereo codes the long-window bands from 9 kHz and the short-window
            // bands from 10.5 kHz up to the low-pass band ending at 13.5 kHz; the second channel then follows the
            // first's level and phase there, where coded on its own its error stays about 6 dB below it
            var decoded = aligned(encoded, 48000, input[0].length);
            var ratio = departure(decoded[0], decoded[1], gain, 48000, 10600, 13400);
            var plain = aligned(encode(AacProfile.LC, 48000, ChannelLayout.STEREO, 64000, false, false, input), 48000,
                    input[0].length);
            var independent = departure(plain[0], plain[1], gain, 48000, 10600, 13400);
            assertTrue(ratio < independent - 10, "the second channel departs from gain " + gain + " by " + ratio
                    + " dB with intensity stereo, " + independent + " dB without");
        }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"HE"})
    @DisplayName("both tools code the core of HE-AAC, which ffmpeg decodes cleanly to this decoder's band energies")
    void profiles(AacProfile profile) throws Exception {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var input = HeAacEncoderTest.music(48000, 2, 3);
        for (var i = 0; i < input[1].length; i++) {
            input[1][i] = 0.6f * input[0][i] + 0.4f * input[1][i];
        }
        var bitrate = profile == AacProfile.HE ? 32000 : 64000;
        var encoded = encode(profile, 48000, ChannelLayout.STEREO, bitrate, true, true, input);
        var file = mp4("tools-" + profile, encoded, profile, 48000, ChannelLayout.STEREO);
        Oracle.assertDecodesCleanly(file);
        var reference = AacTestSupport.deinterleave(Oracle.decodeAudio(file), 2);
        var mine = HeAacEncoderTest.decode(encoded, 48000).planes();
        for (var c = 0; c < 2; c++) {
            var deviation = PnsEnergy.meanBandDeviation(reference[c], mine[c], 48000);
            assertTrue(deviation < 0.5, "channel " + c + ": ffmpeg and this decoder differ by " + deviation + " dB");
        }
    }
}
