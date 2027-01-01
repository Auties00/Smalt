package com.github.auties00.smalt.capture.harness.meter;

import java.util.SplittableRandom;

/**
 * The test sound: noise with nothing in common between its two channels or between any two stretches of it, so that
 * ten milliseconds of a recording tell where in the sound they are from, and which channel is which.
 *
 * <p>The samples are 16-bit ones, which the players of every system pass on as they are.
 */
public final class Noise {
    private Noise() {
        throw new AssertionError();
    }

    /**
     * Returns the sound.
     *
     * @param seed the seed
     * @param frames its length
     * @param amplitude the largest sample, from 0 to 1
     * @return two channels
     */
    public static float[][] of(long seed, int frames, double amplitude) {
        var random = new SplittableRandom(seed);
        var channels = new float[2][frames];
        for (var frame = 0; frame < frames; frame++) {
            for (var channel : channels) {
                channel[frame] = Math.round((random.nextDouble() * 2 - 1) * amplitude * 32767) / 32768f;
            }
        }
        return channels;
    }

    /**
     * Returns the sound without what lies above a frequency, for a path that converts the rate.
     *
     * @param sound the channels
     * @param cutoff the highest frequency kept, as a fraction of the rate
     * @return the filtered channels
     */
    public static float[][] lowPass(float[][] sound, double cutoff) {
        var half = 64;
        var taps = new double[2 * half + 1];
        for (var index = -half; index <= half; index++) {
            taps[index + half] = sinc(2 * cutoff * index) * 2 * cutoff * window(index, half + 1);
        }
        var filtered = new float[sound.length][];
        for (var channel = 0; channel < sound.length; channel++) {
            filtered[channel] = convolve(sound[channel], taps, half);
        }
        return filtered;
    }

    /** Returns a channel moved later by a fraction of a frame. */
    static float[] delayed(float[] channel, double fraction) {
        var half = 24;
        var taps = new double[2 * half + 1];
        for (var index = -half; index <= half; index++) {
            taps[index + half] = sinc(index - fraction) * window(index - fraction, half + 1);
        }
        return convolve(channel, taps, half);
    }

    /**
     * Resamples a sound by windowed interpolation between its frames.
     *
     * @param sound the channels, with nothing above half of the new rate
     * @param from the rate they have
     * @param to the rate wanted
     * @return the channels at the new rate
     */
    public static float[][] resample(float[][] sound, int from, int to) {
        var frames = (int) ((long) sound[0].length * to / from);
        var result = new float[sound.length][frames];
        var half = 24;
        for (var channel = 0; channel < sound.length; channel++) {
            var source = sound[channel];
            for (var frame = 0; frame < frames; frame++) {
                var position = (double) frame * from / to;
                var first = (int) Math.floor(position) - half + 1;
                var sum = 0.0;
                for (var index = Math.max(0, first); index < Math.min(source.length, first + 2 * half); index++) {
                    sum += source[index] * sinc(position - index) * window(position - index, half);
                }
                result[channel][frame] = (float) sum;
            }
        }
        return result;
    }

    private static float[] convolve(float[] samples, double[] taps, int half) {
        var result = new float[samples.length];
        for (var frame = 0; frame < samples.length; frame++) {
            var sum = 0.0;
            for (var tap = Math.max(0, frame + half - samples.length + 1); tap <= Math.min(2 * half, frame + half); tap++) {
                sum += taps[tap] * samples[frame + half - tap];
            }
            result[frame] = (float) sum;
        }
        return result;
    }

    private static double sinc(double x) {
        return Math.abs(x) < 1e-9 ? 1 : StrictMath.sin(Math.PI * x) / (Math.PI * x);
    }

    private static double window(double x, double half) {
        return Math.abs(x) >= half ? 0 : 0.5 + 0.5 * StrictMath.cos(Math.PI * x / half);
    }
}
