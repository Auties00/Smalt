package com.github.auties00.smalt.audio.aac.internal;

/**
 * Computes the forward complex FFTs of {@link Fft}, {@code X[k] = sum x[j] exp(-2 pi i j k / n)}, in double
 * precision.
 *
 * <p>Frequency {@code k} is left at {@link #position(int)}: a bit reversal for power-of-two lengths, natural order
 * for the lengths whose factors are 2, 3 and 5. Arguments are not checked; values outside the documented ranges give
 * unspecified results. Instances are not thread-safe.
 *
 * @implNote This implementation decomposes the transform like {@code Fft}, in plain loops.
 */
final class DoubleFft {
    /**
     * The transform length.
     */
    private final int size;

    /**
     * Whether the length is a power of two.
     */
    private final boolean powerOfTwo;

    /**
     * The quarter block length of each radix-2^2 pass, in execution order.
     */
    private final int[] quarters;

    /**
     * The twiddle offset of each radix-2^2 pass.
     */
    private final int[] quarterOffsets;

    /**
     * The half block length of the radix-2 stage, or 0 when there is none.
     */
    private final int half;

    /**
     * The twiddle offset of the radix-2 stage.
     */
    private final int halfOffset;

    /**
     * The twiddle factors of every pass: for a radix-2^2 pass of quarter {@code q}, the real then
     * the imaginary parts of {@code W^j}, {@code W^2j} and {@code W^3j}, each {@code q} long, with
     * {@code W = exp(-2 pi i / 4q)}; for the radix-2 stage, those of {@code W^j}.
     */
    private final double[] twiddles;

    /**
     * The position of each frequency in the output.
     */
    private final int[] positions;

    /**
     * The real parts of {@code exp(-2 pi i k / n)}, for the mixed-radix algorithm.
     */
    private final double[] rootsRe;

    /**
     * The imaginary parts of {@code exp(-2 pi i k / n)}, for the mixed-radix algorithm.
     */
    private final double[] rootsIm;

    /**
     * The mixed-radix input copy, real parts.
     */
    private final double[] scratchRe;

    /**
     * The mixed-radix input copy, imaginary parts.
     */
    private final double[] scratchIm;

    /**
     * The twiddled inputs of one mixed-radix butterfly, real parts.
     */
    private final double[] butterflyRe = new double[5];

    /**
     * The twiddled inputs of one mixed-radix butterfly, imaginary parts.
     */
    private final double[] butterflyIm = new double[5];

    /**
     * Plans a transform.
     *
     * @param size the transform length: a power of two of at least 8, or a product of 2, 3 and 5 with at least one
     * factor 2
     */
    DoubleFft(int size) {
        this.size = size;
        this.powerOfTwo = Integer.bitCount(size) == 1;
        if (powerOfTwo) {
            var stages = Integer.numberOfTrailingZeros(size);
            var passes = 0;
            while (stages - 2 * passes >= 5) {
                passes++;
            }
            quarters = new int[passes];
            quarterOffsets = new int[passes];
            var remaining = stages;
            var tableSize = 0;
            for (var pass = 0; pass < passes; pass++) {
                quarters[pass] = 1 << (remaining - 2);
                quarterOffsets[pass] = tableSize;
                tableSize += 6 * quarters[pass];
                remaining -= 2;
            }
            if (remaining == 4) {
                half = 8;
                halfOffset = tableSize;
                tableSize += 2 * half;
            } else {
                half = 0;
                halfOffset = 0;
            }
            twiddles = new double[tableSize];
            for (var pass = 0; pass < passes; pass++) {
                var quarter = quarters[pass];
                var offset = quarterOffsets[pass];
                for (var j = 0; j < quarter; j++) {
                    for (var k = 1; k <= 3; k++) {
                        var angle = -2 * Math.PI * k * j / (4.0 * quarter);
                        twiddles[offset + (k - 1) * 2 * quarter + j] = StrictMath.cos(angle);
                        twiddles[offset + (k - 1) * 2 * quarter + quarter + j] = StrictMath.sin(angle);
                    }
                }
            }
            for (var j = 0; j < half; j++) {
                var angle = -2 * Math.PI * j / (2.0 * half);
                twiddles[halfOffset + j] = StrictMath.cos(angle);
                twiddles[halfOffset + half + j] = StrictMath.sin(angle);
            }
            positions = new int[size];
            for (var k = 0; k < size; k++) {
                positions[k] = Integer.reverse(k) >>> (32 - stages);
            }
            rootsRe = null;
            rootsIm = null;
            scratchRe = null;
            scratchIm = null;
        } else {
            quarters = new int[0];
            quarterOffsets = new int[0];
            half = 0;
            halfOffset = 0;
            twiddles = new double[0];
            positions = new int[size];
            for (var k = 0; k < size; k++) {
                positions[k] = k;
            }
            rootsRe = new double[size];
            rootsIm = new double[size];
            for (var k = 0; k < size; k++) {
                var angle = -2 * Math.PI * k / size;
                rootsRe[k] = StrictMath.cos(angle);
                rootsIm[k] = StrictMath.sin(angle);
            }
            scratchRe = new double[size];
            scratchIm = new double[size];
        }
    }

    /**
     * Returns where the transform leaves a frequency.
     *
     * @param frequency the frequency index
     * @return its position in the output arrays
     */
    int position(int frequency) {
        return positions[frequency];
    }

    /**
     * Returns the output position of every frequency.
     *
     * @return the positions; shared and not to be modified
     */
    int[] positions() {
        return positions;
    }

    /**
     * Transforms the {@code size} points of the plan in place.
     *
     * @param re the real parts
     * @param im the imaginary parts
     */
    void transform(double[] re, double[] im) {
        if (!powerOfTwo) {
            System.arraycopy(re, 0, scratchRe, 0, size);
            System.arraycopy(im, 0, scratchIm, 0, size);
            mixedRadix(scratchRe, scratchIm, 0, 1, size, re, im, 0);
            return;
        }
        for (var pass = 0; pass < quarters.length; pass++) {
            radix4(re, im, quarters[pass], quarterOffsets[pass]);
        }
        if (half != 0) {
            radix2(re, im);
        }
        tail8(re, im);
    }

    /**
     * Applies one radix-2^2 decimation-in-frequency pass to every block, with the butterfly of
     * {@link AacKernel#fftRadix4}.
     *
     * @param re the real parts, in place
     * @param im the imaginary parts, in place
     * @param quarter the quarter block length
     * @param offset the start of the pass's twiddles
     */
    private void radix4(double[] re, double[] im, int quarter, int offset) {
        var w1r = offset;
        var w1i = offset + quarter;
        var w2r = offset + 2 * quarter;
        var w2i = offset + 3 * quarter;
        var w3r = offset + 4 * quarter;
        var w3i = offset + 5 * quarter;
        for (var block = 0; block < size; block += 4 * quarter) {
            for (var j = 0; j < quarter; j++) {
                var i0 = block + j;
                var i1 = i0 + quarter;
                var i2 = i1 + quarter;
                var i3 = i2 + quarter;
                var x0r = re[i0];
                var x0i = im[i0];
                var x1r = re[i1];
                var x1i = im[i1];
                var x2r = re[i2];
                var x2i = im[i2];
                var x3r = re[i3];
                var x3i = im[i3];
                var ar = x0r + x2r;
                var ai = x0i + x2i;
                var cr = x0r - x2r;
                var ci = x0i - x2i;
                var br = x1r + x3r;
                var bi = x1i + x3i;
                var dr = x1i - x3i;
                var di = x3r - x1r;
                re[i0] = ar + br;
                im[i0] = ai + bi;
                var tr = ar - br;
                var ti = ai - bi;
                var wr = twiddles[w2r + j];
                var wi = twiddles[w2i + j];
                re[i1] = tr * wr - ti * wi;
                im[i1] = tr * wi + ti * wr;
                tr = cr + dr;
                ti = ci + di;
                wr = twiddles[w1r + j];
                wi = twiddles[w1i + j];
                re[i2] = tr * wr - ti * wi;
                im[i2] = tr * wi + ti * wr;
                tr = cr - dr;
                ti = ci - di;
                wr = twiddles[w3r + j];
                wi = twiddles[w3i + j];
                re[i3] = tr * wr - ti * wi;
                im[i3] = tr * wi + ti * wr;
            }
        }
    }

    /**
     * Applies the radix-2 decimation-in-frequency stage to every block, with the butterfly of
     * {@link AacKernel#fftRadix2}.
     *
     * @param re the real parts, in place
     * @param im the imaginary parts, in place
     */
    private void radix2(double[] re, double[] im) {
        for (var block = 0; block < size; block += 2 * half) {
            for (var j = 0; j < half; j++) {
                var i0 = block + j;
                var i1 = i0 + half;
                var ar = re[i0];
                var ai = im[i0];
                var cr = re[i1];
                var ci = im[i1];
                re[i0] = ar + cr;
                im[i0] = ai + ci;
                var tr = ar - cr;
                var ti = ai - ci;
                var wr = twiddles[halfOffset + j];
                var wi = twiddles[halfOffset + half + j];
                re[i1] = tr * wr - ti * wi;
                im[i1] = tr * wi + ti * wr;
            }
        }
    }

    /**
     * Runs the last three decimation-in-frequency stages on every block of eight points.
     *
     * @param re the real parts
     * @param im the imaginary parts
     */
    private void tail8(double[] re, double[] im) {
        final var r = Math.sqrt(0.5);
        for (var b = 0; b < size; b += 8) {
            var x0r = re[b];
            var x0i = im[b];
            var x1r = re[b + 1];
            var x1i = im[b + 1];
            var x2r = re[b + 2];
            var x2i = im[b + 2];
            var x3r = re[b + 3];
            var x3i = im[b + 3];
            var x4r = re[b + 4];
            var x4i = im[b + 4];
            var x5r = re[b + 5];
            var x5i = im[b + 5];
            var x6r = re[b + 6];
            var x6i = im[b + 6];
            var x7r = re[b + 7];
            var x7i = im[b + 7];
            var a0r = x0r + x4r;
            var a0i = x0i + x4i;
            var a1r = x1r + x5r;
            var a1i = x1i + x5i;
            var a2r = x2r + x6r;
            var a2i = x2i + x6i;
            var a3r = x3r + x7r;
            var a3i = x3i + x7i;
            var a4r = x0r - x4r;
            var a4i = x0i - x4i;
            var tr = x1r - x5r;
            var ti = x1i - x5i;
            var a5r = (tr + ti) * r;
            var a5i = (ti - tr) * r;
            var a6r = x2i - x6i;
            var a6i = x6r - x2r;
            tr = x3r - x7r;
            ti = x3i - x7i;
            var a7r = (ti - tr) * r;
            var a7i = -(tr + ti) * r;
            var b0r = a0r + a2r;
            var b0i = a0i + a2i;
            var b1r = a1r + a3r;
            var b1i = a1i + a3i;
            var b2r = a0r - a2r;
            var b2i = a0i - a2i;
            var b3r = a1i - a3i;
            var b3i = a3r - a1r;
            var b4r = a4r + a6r;
            var b4i = a4i + a6i;
            var b5r = a5r + a7r;
            var b5i = a5i + a7i;
            var b6r = a4r - a6r;
            var b6i = a4i - a6i;
            var b7r = a5i - a7i;
            var b7i = a7r - a5r;
            re[b] = b0r + b1r;
            im[b] = b0i + b1i;
            re[b + 1] = b0r - b1r;
            im[b + 1] = b0i - b1i;
            re[b + 2] = b2r + b3r;
            im[b + 2] = b2i + b3i;
            re[b + 3] = b2r - b3r;
            im[b + 3] = b2i - b3i;
            re[b + 4] = b4r + b5r;
            im[b + 4] = b4i + b5i;
            re[b + 5] = b4r - b5r;
            im[b + 5] = b4i - b5i;
            re[b + 6] = b6r + b7r;
            im[b + 6] = b6i + b7i;
            re[b + 7] = b6r - b7r;
            im[b + 7] = b6i - b7i;
        }
    }

    /**
     * Computes one mixed-radix sub-transform by decimation in time.
     *
     * @param inRe the input real parts
     * @param inIm the input imaginary parts
     * @param inOffset the index of the first input point
     * @param stride the distance between input points
     * @param n the sub-transform length
     * @param outRe the output real parts
     * @param outIm the output imaginary parts
     * @param outOffset the index of the first output point
     */
    private void mixedRadix(double[] inRe, double[] inIm, int inOffset, int stride, int n,
                            double[] outRe, double[] outIm, int outOffset) {
        if (n == 1) {
            outRe[outOffset] = inRe[inOffset];
            outIm[outOffset] = inIm[inOffset];
            return;
        }
        var radix = n % 4 == 0 ? 4 : n % 2 == 0 ? 2 : n % 3 == 0 ? 3 : 5;
        var m = n / radix;
        for (var s = 0; s < radix; s++) {
            mixedRadix(inRe, inIm, inOffset + s * stride, stride * radix, m, outRe, outIm, outOffset + s * m);
        }
        var rootStep = size / n;
        var tRe = butterflyRe;
        var tIm = butterflyIm;
        for (var k = 0; k < m; k++) {
            for (var s = 0; s < radix; s++) {
                var index = outOffset + s * m + k;
                var root = (s * k * rootStep) % size;
                var xr = outRe[index];
                var xi = outIm[index];
                tRe[s] = xr * rootsRe[root] - xi * rootsIm[root];
                tIm[s] = xr * rootsIm[root] + xi * rootsRe[root];
            }
            for (var q = 0; q < radix; q++) {
                var sumRe = 0.0;
                var sumIm = 0.0;
                for (var s = 0; s < radix; s++) {
                    var root = (s * q * m * rootStep) % size;
                    sumRe += tRe[s] * rootsRe[root] - tIm[s] * rootsIm[root];
                    sumIm += tRe[s] * rootsIm[root] + tIm[s] * rootsRe[root];
                }
                outRe[outOffset + q * m + k] = sumRe;
                outIm[outOffset + q * m + k] = sumIm;
            }
        }
    }
}
