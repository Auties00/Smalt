package com.github.auties00.smalt.audio.mp3;

import com.github.auties00.smalt.audio.AudioBuffer;

import java.util.Arrays;

/**
 * Applies the de-emphasis an MPEG audio frame header asks for ({@code emphasis}, ISO/IEC 11172-3 2.4.2.3): none,
 * the 50/15 microsecond characteristic or the one of ITU-T Recommendation J.17.
 *
 * <p>Both characteristics are first-order shelves, unity at 0 Hz: 50/15 microseconds is
 * {@code H(s) = (1 + s 15e-6) / (1 + s 50e-6)}, falling to {@code 0.3} (-10.5 dB) at high frequencies; J.17 is the
 * inverse of its pre-emphasis, whose insertion loss is {@code 10 log10((75 + x^2) / (1 + x^2))} dB with
 * {@code x = w / 3000}, so {@code H(s) = (1 + s / (3000 sqrt 75)) / (1 + s / 3000)}, falling to {@code 1 / sqrt 75}
 * (-18.75 dB). Each is realized as a first-order recursive filter whose gain is 1 at 0 Hz and the analog
 * characteristic's at half the sampling rate, and whose pole is fitted to keep the largest deviation from the analog
 * characteristic in between smallest: under 0.2 dB at 44.1 and 48 kHz, under 0.5 dB at every MPEG audio rate.
 *
 * <p>The filter keeps one state per channel, which starts over when the emphasis, the sampling rate or the number
 * of channels changes. Instances are not thread-safe.
 */
final class Mp3Deemphasis {
    /**
     * The {@code emphasis} value of the 50/15 microsecond characteristic.
     */
    static final int FIFTY_FIFTEEN = 1;

    /**
     * The {@code emphasis} value of the ITU-T J.17 characteristic.
     */
    static final int CCITT_J17 = 3;

    /**
     * The number of frequencies, up to half the sampling rate, the filter is fitted over.
     */
    private static final int GRID = 128;

    /**
     * The number of ternary search steps of the fit of the pole.
     */
    private static final int SEARCH_STEPS = 80;

    /**
     * The emphasis the coefficients are for, or 0 when none are set.
     */
    private int emphasis;

    /**
     * The sampling rate the coefficients are for.
     */
    private int sampleRate;

    /**
     * The feed-forward coefficients and the feedback coefficient of {@code y[n] = b0 x[n] + b1 x[n-1] + a1 y[n-1]}.
     */
    private float b0;

    private float b1;

    private float a1;

    /**
     * The previous input of each channel.
     */
    private float[] lastInput = new float[0];

    /**
     * The previous output of each channel.
     */
    private float[] lastOutput = new float[0];

    /**
     * Filters a buffer in place.
     *
     * @param buffer the decoded buffer
     * @param emphasis the {@code emphasis} field of the frame header: 0 none, 1 50/15 microseconds, 2 reserved
     * (no de-emphasis), 3 ITU-T J.17
     */
    void apply(AudioBuffer buffer, int emphasis) {
        if (emphasis != FIFTY_FIFTEEN && emphasis != CCITT_J17) {
            this.emphasis = 0;
            return;
        }
        var channels = buffer.channels();
        if (emphasis != this.emphasis || buffer.sampleRate() != sampleRate || channels != lastInput.length) {
            configure(emphasis, buffer.sampleRate());
            lastInput = new float[channels];
            lastOutput = new float[channels];
        }
        var frames = buffer.frames();
        for (var ch = 0; ch < channels; ch++) {
            var plane = buffer.plane(ch);
            var x1 = lastInput[ch];
            var y1 = lastOutput[ch];
            for (var i = 0; i < frames; i++) {
                var x = plane[i];
                var y = b0 * x + b1 * x1 + a1 * y1;
                x1 = x;
                y1 = y;
                plane[i] = y;
            }
            lastInput[ch] = x1;
            lastOutput[ch] = Math.abs(y1) < 1e-20f ? 0 : y1;
        }
    }

    /**
     * Clears the state of every channel, for a discontinuity of the stream.
     */
    void reset() {
        Arrays.fill(lastInput, 0);
        Arrays.fill(lastOutput, 0);
    }

    /**
     * Computes the coefficients of a characteristic at a sampling rate.
     *
     * @param emphasis {@link #FIFTY_FIFTEEN} or {@link #CCITT_J17}
     * @param sampleRate the sampling rate in hertz
     */
    private void configure(int emphasis, int sampleRate) {
        this.emphasis = emphasis;
        this.sampleRate = sampleRate;
        var coefficients = coefficients(emphasis, sampleRate);
        b0 = (float) coefficients[0];
        b1 = (float) coefficients[1];
        a1 = (float) coefficients[2];
    }

    /**
     * Returns the coefficients {@code b0}, {@code b1} and {@code a1} of a characteristic at a sampling rate: the
     * filter of {@link #filter} whose pole a ternary search picks to make {@link #worstError} smallest.
     *
     * @param emphasis {@link #FIFTY_FIFTEEN} or {@link #CCITT_J17}
     * @param sampleRate the sampling rate in hertz
     * @return the coefficients
     */
    private static double[] coefficients(int emphasis, int sampleRate) {
        var low = 0.0;
        var high = 0.9999;
        for (var i = 0; i < SEARCH_STEPS; i++) {
            var a = low + (high - low) / 3;
            var b = high - (high - low) / 3;
            if (worstError(emphasis, sampleRate, a) < worstError(emphasis, sampleRate, b)) {
                high = b;
            } else {
                low = a;
            }
        }
        return filter(emphasis, sampleRate, (low + high) / 2);
    }

    /**
     * Returns the coefficients of the filter with a pole, unity gain at 0 Hz and the analog characteristic's gain at
     * half the sampling rate.
     *
     * @param emphasis {@link #FIFTY_FIFTEEN} or {@link #CCITT_J17}
     * @param sampleRate the sampling rate in hertz
     * @param r the pole, in {@code [0, 1)}
     * @return the coefficients {@code b0}, {@code b1} and {@code a1}
     */
    private static double[] filter(int emphasis, int sampleRate, double r) {
        // (1 + q) / (1 - q) = |H(-1)| (1 + r) / (1 - r) sets the zero q, and (1 - r) / (1 - q) the gain at 0 Hz
        var m = analogMagnitude(emphasis, Math.PI * sampleRate) * (1 + r) / (1 - r);
        var q = (m - 1) / (m + 1);
        var gain = (1 - r) / (1 - q);
        return new double[]{gain, -gain * q, r};
    }

    /**
     * Returns the largest deviation of a filter from the analog characteristic, over {@link #GRID} frequencies up to
     * half the sampling rate.
     *
     * @param emphasis {@link #FIFTY_FIFTEEN} or {@link #CCITT_J17}
     * @param sampleRate the sampling rate in hertz
     * @param r the pole of the filter
     * @return the deviation in decibels
     */
    private static double worstError(int emphasis, int sampleRate, double r) {
        var c = filter(emphasis, sampleRate, r);
        var worst = 0.0;
        for (var i = 1; i < GRID; i++) {
            var omega = Math.PI * sampleRate * i / GRID;
            var error = Math.abs(20 * StrictMath.log10(magnitude(c, omega / sampleRate)
                    / analogMagnitude(emphasis, omega)));
            worst = Math.max(worst, error);
        }
        return worst;
    }

    /**
     * Returns the magnitude of a filter's response.
     *
     * @param c the coefficients {@code b0}, {@code b1} and {@code a1}
     * @param theta the normalized angular frequency, from 0 to pi
     * @return the magnitude
     */
    private static double magnitude(double[] c, double theta) {
        var cos = StrictMath.cos(theta);
        var sin = StrictMath.sin(theta);
        var numeratorRe = c[0] + c[1] * cos;
        var numeratorIm = -c[1] * sin;
        var denominatorRe = 1 - c[2] * cos;
        var denominatorIm = c[2] * sin;
        return Math.sqrt((numeratorRe * numeratorRe + numeratorIm * numeratorIm)
                / (denominatorRe * denominatorRe + denominatorIm * denominatorIm));
    }

    /**
     * Returns the magnitude of the analog characteristic at an angular frequency.
     *
     * @param emphasis {@link #FIFTY_FIFTEEN} or {@link #CCITT_J17}
     * @param omega the angular frequency in radians per second
     * @return the magnitude, 1 at 0 Hz
     */
    static double analogMagnitude(int emphasis, double omega) {
        var pole = poleRadians(emphasis);
        var zero = zeroRadians(emphasis);
        return Math.sqrt((1 + omega * omega / (zero * zero)) / (1 + omega * omega / (pole * pole)));
    }

    /**
     * {@return the angular frequency of the analog pole of a characteristic, in radians per second}
     *
     * @param emphasis {@link #FIFTY_FIFTEEN} or {@link #CCITT_J17}
     */
    private static double poleRadians(int emphasis) {
        return emphasis == FIFTY_FIFTEEN ? 1 / 50e-6 : 3000.0;
    }

    /**
     * {@return the angular frequency of the analog zero of a characteristic, in radians per second}
     *
     * @param emphasis {@link #FIFTY_FIFTEEN} or {@link #CCITT_J17}
     */
    private static double zeroRadians(int emphasis) {
        return emphasis == FIFTY_FIFTEEN ? 1 / 15e-6 : 3000.0 * Math.sqrt(75.0);
    }
}
