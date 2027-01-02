package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.testkit.harness.CaseRun;

/**
 * Compares sounds that are coded with noise in some bands at some times, which every decoder draws for itself. Where the noise is
 * two outside decoders tell: what they agree on was coded, and has to be the same here too; what they disagree on is noise, and
 * has to be as loud here.
 */
final class Noise {
    private static final int SIZE = 2048;

    /** The bins of a cell, 190 Hz at 48 kHz: the narrowest bands of the codec have four lines of 1024. */
    private static final int WIDTH = 8;

    /** The energy of an error as loud as the rounding to 16 bits in the bins of a cell, and twice that for two decoders. */
    private static final double ROUNDING = 2 * WIDTH * SIZE * 0.375 / 12 / 32768 / 32768;

    private Noise() {
        throw new AssertionError();
    }

    /**
     * States that a sound is that of two decoders, the bands of noise apart.
     *
     * @param run the run
     * @param rule starts the names of the rules
     * @param ours the samples
     * @param one the samples of a decoder
     * @param two those of another
     */
    static void judge(CaseRun run, String rule, float[] ours, float[] one, float[] two) {
        var length = Math.min(ours.length, Math.min(one.length, two.length));
        var cells = SIZE / 2 / WIDTH;
        var drawn = new double[cells][3];
        var coded = 0L;
        var noisy = 0L;
        var worst = 0.0;
        var where = "";
        var moment = 0.0;
        var loud = 0.0;
        for (var index = 0; index < length; index++) {
            loud = Math.max(loud, Math.abs(one[index]));
        }
        for (var start = 0; start + SIZE <= length; start += SIZE / 2) {
            var first = spectrum(ours, start);
            var second = spectrum(one, start);
            var third = spectrum(two, start);
            var apart = new double[cells];
            var wrong = new double[cells];
            var energies = new double[cells][2];
            for (var cell = 0; cell < cells; cell++) {
                for (var bin = cell * WIDTH; bin < (cell + 1) * WIDTH; bin++) {
                    apart[cell] += distance(second, third, bin);
                    wrong[cell] += distance(first, second, bin);
                    energies[cell][0] += first[0][bin] * first[0][bin] + first[1][bin] * first[1][bin];
                    energies[cell][1] += second[0][bin] * second[0][bin] + second[1][bin] * second[1][bin];
                }
            }
            var ahead = 0.0;
            var expected = 0.0;
            for (var energy : energies) {
                ahead += energy[0];
                expected += energy[1];
            }
            // a moment 60 dB below the loudest sample is the end of a window
            if (expected > 1e-6 * loud * loud * SIZE * SIZE / 8) {
                moment = Math.max(moment, Math.abs(10 * Math.log10((ahead + 1e-30) / expected)));
            }
            for (var cell = 0; cell < cells; cell++) {
                if (apart[cell] <= ROUNDING) {
                    coded++;
                    // the same limit for us, with the peak that the criterion allows over the mean
                    var ratio = wrong[cell] / (4 * ROUNDING);
                    if (ratio > worst) {
                        worst = ratio;
                        where = "sample " + start + ", bin " + cell * WIDTH;
                    }
                } else {
                    noisy++;
                    drawn[cell][0] += energies[cell][0];
                    drawn[cell][1] += energies[cell][1];
                    drawn[cell][2]++;
                }
            }
        }
        run.measure(rule + ".coded", coded);
        run.measure(rule + ".noise", noisy);
        run.expect(rule + ".coded", worst <= 1, "what is no noise is off by " + 10 * Math.log10(worst) + " dB over the limit at "
                + where);
        run.measure(rule + ".moment", moment);
        // some hundred lines of noise that each have their own size, seen through a window that cuts across their blocks
        run.expect(rule + ".moment", moment <= 6, "the sound is " + moment + " dB louder or softer at one time");
        var most = 0.0;
        var loudest = 0.0;
        for (var band : drawn) {
            loudest = Math.max(loudest, band[1]);
        }
        for (var cell = 0; cell < cells; cell++) {
            // a band that only the window spreads noise into has no loudness of its own
            if (drawn[cell][1] > loudest * 1e-6) {
                // the energy of a few drawn lines differs by chance: five times its spread is more than chance gives
                var chance = 5 * 4.34 * Math.sqrt(4 / (drawn[cell][2] * WIDTH));
                most = Math.max(most, Math.abs(10 * Math.log10((drawn[cell][0] + 1e-30) / drawn[cell][1])) - chance);
            }
        }
        run.measure(rule + ".loudness", most);
        // a few packets behind a seek say less than a whole sound
        run.expect(rule + ".loudness", most <= (rule.equals("seek") ? 3 : 1), "the noise of a band is " + most + " dB louder or softer, beyond what chance gives");
    }

    private static double distance(double[][] one, double[][] two, int bin) {
        var real = one[0][bin] - two[0][bin];
        var imaginary = one[1][bin] - two[1][bin];
        return real * real + imaginary * imaginary;
    }

    /** {@return the real and the imaginary part of the spectrum of some samples under a Hann window} */
    private static double[][] spectrum(float[] samples, int start) {
        var real = new double[SIZE];
        var imaginary = new double[SIZE];
        var bits = Integer.numberOfTrailingZeros(SIZE);
        for (var index = 0; index < SIZE; index++) {
            real[Integer.reverse(index) >>> 32 - bits] = Math.clamp(samples[start + index], -1f, 8388607 / 8388608f) * (0.5 - 0.5
                    * COSINES[index]);
        }
        for (var half = 1; half < SIZE; half *= 2) {
            for (var group = 0; group < SIZE; group += 2 * half) {
                for (var index = 0; index < half; index++) {
                    var step = index * (SIZE / 2 / half);
                    var cosine = COSINES[step];
                    var sine = -COSINES[(step + 3 * SIZE / 4) % SIZE];
                    var high = group + half + index;
                    var re = real[high] * cosine - imaginary[high] * sine;
                    var im = real[high] * sine + imaginary[high] * cosine;
                    real[high] = real[group + index] - re;
                    imaginary[high] = imaginary[group + index] - im;
                    real[group + index] += re;
                    imaginary[group + index] += im;
                }
            }
        }
        return new double[][]{real, imaginary};
    }

    private static final double[] COSINES = java.util.stream.IntStream.range(0, SIZE).mapToDouble(index -> Math.cos(2 * Math.PI
            * index / SIZE)).toArray();
}
