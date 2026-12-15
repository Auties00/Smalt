package com.github.auties00.smalt.audio.aac.internal;

/**
 * Computes the scaled type-IV discrete cosine transform of {@link Dct4},
 * {@code out[m] = scale * sum in[k] cos(pi / M (m + 1/2)(k + 1/2))}, in double precision, rounding only its outputs
 * to float. Instances are not thread-safe.
 *
 * @implNote This implementation serves the synthesis filterbank of a core that spectral band replication extends: the
 * rounding error of a single-precision transform is relative to the whole spectrum of a frame, so it can reach the
 * level of a nearly silent QMF subband of the core, which spectral band replication then amplifies by its envelope
 * gain. It pairs, pre-twiddles, transforms and post-twiddles like {@code Dct4}, with a {@link DoubleFft}.
 */
final class DoubleDct4 {
    /**
     * The transform length {@code M}.
     */
    private final int size;

    /**
     * The half-length FFT.
     */
    private final DoubleFft fft;

    /**
     * The pre-twiddle cosines, scaled.
     */
    private final double[] preCos;

    /**
     * The pre-twiddle sines, scaled.
     */
    private final double[] preSin;

    /**
     * The post-twiddle cosines.
     */
    private final double[] postCos;

    /**
     * The post-twiddle sines.
     */
    private final double[] postSin;

    /**
     * The FFT output position of each frequency.
     */
    private final int[] positions;

    /**
     * The FFT buffer, real parts.
     */
    private final double[] re;

    /**
     * The FFT buffer, imaginary parts.
     */
    private final double[] im;

    /**
     * Plans a transform.
     *
     * @param size the transform length: 16 times a power of two, or 960 or 120
     * @param scale the factor applied to every output
     */
    DoubleDct4(int size, double scale) {
        this.size = size;
        var half = size / 2;
        this.fft = new DoubleFft(half);
        this.preCos = new double[half];
        this.preSin = new double[half];
        this.postCos = new double[half];
        this.postSin = new double[half];
        for (var k = 0; k < half; k++) {
            var angle = Math.PI * (k + 0.125) / size;
            preCos[k] = StrictMath.cos(angle) * scale;
            preSin[k] = StrictMath.sin(angle) * scale;
            postCos[k] = StrictMath.cos(angle);
            postSin[k] = StrictMath.sin(angle);
        }
        this.positions = fft.positions();
        this.re = new double[half];
        this.im = new double[half];
    }

    /**
     * Transforms {@code size} values.
     *
     * @param in the input
     * @param inOffset the index of the first input value
     * @param out the output, which may be the input array only if the ranges do not overlap
     * @param outOffset the index of the first output value
     */
    void transform(float[] in, int inOffset, float[] out, int outOffset) {
        var half = size >> 1;
        var inLast = inOffset + size - 1;
        for (var k = 0; k < half; k++) {
            double a = in[inOffset + 2 * k];
            double b = in[inLast - 2 * k];
            var c = preCos[k];
            var s = preSin[k];
            re[k] = a * c + b * s;
            im[k] = b * c - a * s;
        }
        fft.transform(re, im);
        var outLast = outOffset + size - 1;
        for (var j = 0; j < half; j++) {
            var p = positions[j];
            var zr = re[p];
            var zi = im[p];
            var c = postCos[j];
            var s = postSin[j];
            out[outOffset + 2 * j] = (float) (zr * c + zi * s);
            out[outLast - 2 * j] = (float) (zr * s - zi * c);
        }
    }
}
