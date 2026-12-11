package com.github.auties00.smalt.audio.vorbis;

import com.github.auties00.smalt.testkit.Oracle;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the {@code vorbis_encode_ctl} adjustments of {@link VorbisEncoderOptions}: the {@linkplain
 * VorbisEncoderOptions#lowpassKhz() lowpass}, the {@linkplain VorbisEncoderOptions#impulseNoiseTune() impulse
 * noise tune} and {@linkplain VorbisEncoderOptions#coupling() coupling}, byte for byte against libvorbis 1.3.7
 * with the matching {@code OV_ECTL_LOWPASS_SET}, {@code OV_ECTL_IBLOCK_SET} and {@code OV_ECTL_COUPLING_SET}.
 */
@DisplayName("VorbisEncoderOptions tuning")
class VorbisEncoderTuningTest {
    // Digests of the identification header, setup header and audio packets libvorbis 1.3.7 (built with an IEEE
    // round-half-even rint) produces from the same samples fed in 1024-sample chunks, with the adjustments passed
    // right after the setup call; the libvorbis calls of each row are in tools/testdata/vorbis-oracle/goldens.py.
    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "lowpass, MUSIC, 2, 44100, 132300, 1, q=4 lowpass=12, "
                    + "4c92b295fb576431641c32227749b79c4dc9beda5db5481a744a5d6678032857",
            "lowpass above the band, MUSIC, 1, 22050, 44100, 3, q=0 lowpass=99, "
                    + "86ac77231e07cb918c57de90cc2da1fe1cc51ae3e5a5f098f87382c6d8894006",
            "impulse noise tune, TRANSIENTS, 2, 48000, 96000, 2, q=6 iblock=-7.5, "
                    + "c13a1e2d0b88efee7472f67fb50bc17d9bf92d11e99d4419aec0ecf242ba572c",
            "uncoupled stereo, MUSIC, 2, 44100, 132300, 1, q=4 coupling=false, "
                    + "3def990df7fc33c61a88b1db634b8ec19e2ea6c6e78af43894454f2be584c25a",
            "uncoupled 5.1, MUSIC, 6, 48000, 48000, 8, q=3 coupling=false, "
                    + "4f7701046bbcffae187388a3928baa513891743215d89f4618fe86eaecc81656",
            "uncoupled with a maximum, TRANSIENTS, 2, 48000, 96000, 2, q=4 max=96000 res=192000 coupling=false, "
                    + "c58e96a285f7d2865d0b6c0f56dde9aaf2b8b23546acba317b957e6353f08dd2",
            "all three at 32 kHz, MUSIC, 2, 32000, 64000, 7, q=2 lowpass=10 iblock=-15 coupling=false, "
                    + "5727d782428b14c21a15502d1a5d6a77fd18231f072b906d003df46e858af65e",
            "lowpass at an average bitrate, MUSIC, 2, 44100, 132300, 1, avg=96000 lowpass=14 iblock=-3, "
                    + "13b17c8f737e3d1801d9f2603fcf26242fd4b0cbed334a28800144d6fd3d46c3"
    })
    @DisplayName("produces libvorbis's packets byte for byte")
    void matchesLibvorbis(String name, String shape, int channels, int rate, int length, long seed, String spec,
                          String digest) throws Exception {
        var encoder = new VorbisEncoder(VorbisBitrateManagementTest.options(rate, channels, spec));
        var packets = VorbisEncoding.encode(encoder,
                VorbisBitrateManagementTest.signal(shape, channels, rate, length, seed), 1);
        assertEquals(digest, VorbisEncoding.digest(encoder.codecConfig().orElseThrow(), packets));
    }

    @Test
    @DisplayName("a lowpass leaves the decoded signal empty above it, and ffmpeg decodes the stream cleanly")
    void lowpassBandLimits() throws Exception {
        var rate = 44_100;
        var length = 88_200;
        var input = VorbisEncoding.signal(VorbisEncoding.Shape.NOISE, 2, rate, length, 12);
        var encoder = new VorbisEncoder(VorbisEncoderOptions.builder().quality(6).lowpassKhz(4).build());
        var packets = VorbisEncoding.encode(encoder, input, 1024);
        var file = VorbisEncoding.ogg(encoder, packets, length);
        var decoded = VorbisEncoderTest.decodeOgg(file);
        assertEquals(length, decoded.frames());
        for (var c = 0; c < 2; c++) {
            var above = bandEnergy(decoded.planes()[c], decoded.frames(), rate, 6_000, rate / 2.);
            var below = bandEnergy(decoded.planes()[c], decoded.frames(), rate, 500, 3_500);
            assertTrue(above < below * 1e-4, "channel " + c + ": " + above + " above 6 kHz, " + below + " below");
        }
        if (Oracle.find(Oracle.Tool.FFMPEG).isPresent()) {
            Oracle.assertDecodesCleanly(VorbisEncoderTest.save("lowpass", ".ogg", file));
        }
    }

    /**
     * Returns the energy of a signal between two frequencies, summed over the Hann-windowed discrete Fourier
     * transforms of 2048-sample blocks away from the edges.
     */
    private static double bandEnergy(float[] signal, int frames, int rate, double low, double high) {
        var size = 2048;
        var energy = 0.;
        for (var start = 4096; start + size <= frames - 4096; start += size) {
            for (var k = (int) Math.ceil(low * size / rate); k <= Math.min(size / 2, high * size / rate); k++) {
                var re = 0.;
                var im = 0.;
                for (var n = 0; n < size; n++) {
                    var window = 0.5 - 0.5 * Math.cos(2 * Math.PI * n / size);
                    var angle = 2 * Math.PI * k * n / size;
                    re += signal[start + n] * window * Math.cos(angle);
                    im -= signal[start + n] * window * Math.sin(angle);
                }
                energy += re * re + im * im;
            }
        }
        return energy;
    }

    @Test
    @DisplayName("the builder stores the adjustments and the defaults keep the settings' own")
    void builder() {
        var defaults = VorbisEncoderOptions.defaults();
        assertEquals(OptionalDouble.empty(), defaults.lowpassKhz());
        assertEquals(0, defaults.impulseNoiseTune());
        assertTrue(defaults.coupling());
        var tuned = defaults.toBuilder().lowpassKhz(15.5).impulseNoiseTune(-4).coupling(false).build();
        assertEquals(OptionalDouble.of(15.5), tuned.lowpassKhz());
        assertEquals(-4, tuned.impulseNoiseTune());
        assertFalse(tuned.coupling());
        assertEquals(tuned, tuned.toBuilder().build());
        assertEquals(tuned.hashCode(), tuned.toBuilder().build().hashCode());
        assertNotEquals(defaults, tuned);
        assertTrue(tuned.toString().contains("lowpassKhz=15.5"), tuned.toString());
        assertEquals(defaults, tuned.toBuilder().automaticLowpass().impulseNoiseTune(0).coupling(true).build());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"lowpass low", "lowpass high", "lowpass infinite", "iblock positive", "iblock low",
            "iblock NaN", "uncoupled nominal", "uncoupled average"})
    @DisplayName("build() rejects out-of-range adjustments and uncoupled settings chosen by bitrate")
    void rejects(String field) {
        var builder = VorbisEncoderOptions.builder();
        switch (field) {
            case "lowpass low" -> builder.lowpassKhz(1.9);
            case "lowpass high" -> builder.lowpassKhz(99.1);
            case "lowpass infinite" -> builder.lowpassKhz(Double.POSITIVE_INFINITY);
            case "iblock positive" -> builder.impulseNoiseTune(0.5);
            case "iblock low" -> builder.impulseNoiseTune(-15.5);
            case "iblock NaN" -> builder.impulseNoiseTune(Double.NaN);
            case "uncoupled nominal" -> builder.nominalBitrate(128_000).coupling(false);
            default -> builder.averageBitrate(128_000).coupling(false);
        }
        assertThrows(IllegalArgumentException.class, builder::build);
    }

    @Test
    @DisplayName("coupling changes nothing for a channel count the settings never couple")
    void couplingOnlyStereoAnd51() throws Exception {
        var input = VorbisEncoding.signal(VorbisEncoding.Shape.MUSIC, 3, 48_000, 24_000, 13);
        var coupled = VorbisEncoderOptions.builder().format(48_000, VorbisEncoding.layout(3)).quality(4).build();
        var a = new VorbisEncoder(coupled);
        var b = new VorbisEncoder(coupled.toBuilder().coupling(false).build());
        assertEquals(VorbisEncoding.digest(a.codecConfig().orElseThrow(), VorbisEncoding.encode(a, input, 1024)),
                VorbisEncoding.digest(b.codecConfig().orElseThrow(), VorbisEncoding.encode(b, input, 1024)));
    }
}
