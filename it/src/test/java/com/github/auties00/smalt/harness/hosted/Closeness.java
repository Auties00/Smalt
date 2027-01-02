package com.github.auties00.smalt.harness.hosted;

import java.util.Optional;

/** How near to a reference the samples of a decoder have to be, as the standard of its codec says. */
sealed interface Closeness {
    /**
     * Compares samples with a reference, over the whole length of the reference.
     *
     * @param expected the reference
     * @param actual the samples
     * @param from the sample that the first one of the reference belongs to
     * @return what is wrong, or empty
     */
    Optional<String> wrong(float[] expected, float[] actual, int from);

    /**
     * The criterion of ISO/IEC 14496-4 and 23003-3: the root of the mean square error is at most that of rounding to some bits,
     * and no sample is further off than two steps of them.
     *
     * @param bits the bits
     */
    record Steps(int bits) implements Closeness {
        @Override
        public Optional<String> wrong(float[] expected, float[] actual, int from) {
            var squared = 0.0;
            var peak = 0.0;
            var at = 0;
            for (var index = 0; index < expected.length; index++) {
                var difference = Math.abs((double) expected[index] - sample(actual, index + from));
                squared += difference * difference;
                if (difference > peak) {
                    peak = difference;
                    at = index;
                }
            }
            var mean = Math.sqrt(squared / Math.max(1, expected.length));
            return mean <= Math.pow(2, 1 - bits) / Math.sqrt(12) && peak <= Math.pow(2, 2 - bits) ? Optional.empty()
                    : Optional.of("the error is " + mean * 32768 + " of a 16-bit step in the mean and " + peak * 32768
                    + " at sample " + at + ", more than " + bits + " bits allow");
        }
    }

    /**
     * The criterion of ISO/IEC 23003-3 for what its speech coder codes: the ratio of signal to error, in the mean over segments of
     * 256 samples.
     *
     * @param decibels the least ratio
     */
    record Segments(double decibels) implements Closeness {
        private static final int LENGTH = 256;

        @Override
        public Optional<String> wrong(float[] expected, float[] actual, int from) {
            var sum = 0.0;
            var count = 0;
            for (var start = 0; start < expected.length; start += LENGTH) {
                var energy = 0.0;
                var noise = 0.0;
                for (var index = start; index < Math.min(start + LENGTH, expected.length); index++) {
                    var difference = (double) expected[index] - sample(actual, index + from);
                    energy += (double) expected[index] * expected[index];
                    noise += difference * difference;
                }
                // a silent segment says nothing as a ratio, and has to be as silent in the other
                if (energy < 1e-10) {
                    if (noise > 1e-6) {
                        return Optional.of("a silent segment at sample " + start + " has sound of " + Math.sqrt(noise / LENGTH)
                                * 32768 + " 16-bit steps");
                    }
                    continue;
                }
                sum += Math.clamp(10 * Math.log10(energy / Math.max(noise, 1e-20)), -10, 80);
                count++;
            }
            var ratio = count == 0 ? 80 : sum / count;
            return ratio >= decibels ? Optional.empty() : Optional.of("the signal is " + ratio
                    + " dB over the error in the mean of its segments, less than " + decibels);
        }
    }

    /** What an integer output makes of a sample: nothing lies beyond full scale, and nothing behind the end. */
    private static float sample(float[] samples, int index) {
        return index < samples.length ? Math.clamp(samples[index], -1f, 8388607 / 8388608f) : 0;
    }
}
