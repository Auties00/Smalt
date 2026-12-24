package com.github.auties00.smalt.harness.quality;

/**
 * Compares the energies of two sounds in third-octave bands, which says what a noise-to-mask ratio does not: a band an
 * encoder left out, and a band it rebuilt too loud or too soft. The phases do not count, so it judges bands that are
 * described by parameters, too.
 *
 * @param distance the root mean square over the bands of the difference of the levels, averaged over the frames, in dB
 * @param levels for each band the level over the whole sound relative to the original, in dB
 * @param heard for each band whether the original has a sound there
 */
record Spectra(double distance, double[] levels, boolean[] heard) {
    private static final int SIZE = 2048;

    /** The centers of the bands, 100 Hz to 16 kHz, a third of an octave apart. */
    private static final int BANDS = 23;

    /** The level of a band below which nothing is heard, relative to a full-scale sine: the noise of 16 bits. */
    private static final double SILENCE = 1e-9;

    /** The level a band may lose, in dB, and still count as coded. */
    private static final double CODED = 10;

    /** Returns the center of a band in hertz. */
    static double center(int band) {
        return 100 * StrictMath.pow(2, band / 3.0);
    }

    /** {@return the upper end in hertz of the highest band that is coded, 0 for none} */
    double bandwidth() {
        for (var band = BANDS - 1; band >= 0; band--) {
            if (heard[band] && levels[band] > -CODED) {
                return center(band) * StrictMath.pow(2, 1 / 6.0);
            }
        }
        return 0;
    }

    /** {@return the mean level of the bands with their centers in a range, relative to the original, in dB} */
    double level(double from, double to) {
        var sum = 0.0;
        var bands = 0;
        for (var band = 0; band < BANDS; band++) {
            if (heard[band] && center(band) >= from && center(band) <= to) {
                sum += levels[band];
                bands++;
            }
        }
        return bands == 0 ? 0 : sum / bands;
    }

    /**
     * Compares two sounds.
     *
     * @param original the interleaved samples of the original
     * @param decoded the interleaved samples of the decoded sound
     * @param lag the sample of the decoded sound that is the first of the original
     * @return the comparison of both channels together
     */
    static Spectra compare(float[] original, float[] decoded, int lag) {
        var frames = Math.min(original.length / 2, decoded.length / 2 - lag);
        var totals = new double[2][BANDS];
        var sum = 0.0;
        var counted = 0;
        for (var channel = 0; channel < 2; channel++) {
            for (var start = 0; start + SIZE <= frames; start += SIZE / 2) {
                var before = energies(original, channel, start);
                var after = energies(decoded, channel, start + lag);
                var squares = 0.0;
                var bands = 0;
                for (var band = 0; band < BANDS; band++) {
                    totals[0][band] += before[band];
                    totals[1][band] += after[band];
                    if (before[band] > SILENCE) {
                        var difference = decibels((after[band] + SILENCE) / (before[band] + SILENCE));
                        squares += difference * difference;
                        bands++;
                    }
                }
                if (bands > 0) {
                    sum += Math.sqrt(squares / bands);
                    counted++;
                }
            }
        }
        if (counted == 0) {
            throw new IllegalStateException("nothing is heard");
        }
        var levels = new double[BANDS];
        var heard = new boolean[BANDS];
        for (var band = 0; band < BANDS; band++) {
            heard[band] = totals[0][band] > SILENCE * counted;
            levels[band] = decibels((totals[1][band] + SILENCE) / (totals[0][band] + SILENCE));
        }
        return new Spectra(sum / counted, levels, heard);
    }

    private static double decibels(double ratio) {
        return 10 * StrictMath.log10(ratio);
    }

    private static double[] energies(float[] samples, int channel, int start) {
        var real = new double[SIZE];
        var imaginary = new double[SIZE];
        for (var i = 0; i < SIZE; i++) {
            real[i] = samples[2 * (start + i) + channel] * (0.5 - 0.5 * StrictMath.cos(2 * Math.PI * i / SIZE));
        }
        transform(real, imaginary);
        var energies = new double[BANDS];
        for (var band = 0; band < BANDS; band++) {
            var low = (int) Math.round(center(band) * StrictMath.pow(2, -1 / 6.0) * SIZE / Sounds.RATE);
            var high = (int) Math.round(center(band) * StrictMath.pow(2, 1 / 6.0) * SIZE / Sounds.RATE);
            for (var bin = low; bin < Math.max(high, low + 1); bin++) {
                energies[band] += real[bin] * real[bin] + imaginary[bin] * imaginary[bin];
            }
            // a full-scale sine under this window has an energy of 3/32 of the squared size
            energies[band] /= 3.0 / 32 * SIZE * SIZE;
        }
        return energies;
    }

    /** Transforms in place, radix 2. */
    private static void transform(double[] real, double[] imaginary) {
        var n = real.length;
        for (int i = 1, j = 0; i < n; i++) {
            var bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) {
                j ^= bit;
            }
            j ^= bit;
            if (i < j) {
                var swapped = real[i];
                real[i] = real[j];
                real[j] = swapped;
            }
        }
        for (var length = 2; length <= n; length <<= 1) {
            for (var k = 0; k < length / 2; k++) {
                var cosine = COSINES[k * (n / length)];
                var sine = -COSINES[(k * (n / length) + n * 3 / 4) % n];
                for (var i = k; i < n; i += length) {
                    var j = i + length / 2;
                    var re = real[j] * cosine - imaginary[j] * sine;
                    var im = real[j] * sine + imaginary[j] * cosine;
                    real[j] = real[i] - re;
                    imaginary[j] = imaginary[i] - im;
                    real[i] += re;
                    imaginary[i] += im;
                }
            }
        }
    }

    private static final double[] COSINES = cosines();

    private static double[] cosines() {
        var cosines = new double[SIZE];
        for (var i = 0; i < SIZE; i++) {
            cosines[i] = StrictMath.cos(2 * Math.PI * i / SIZE);
        }
        return cosines;
    }
}
