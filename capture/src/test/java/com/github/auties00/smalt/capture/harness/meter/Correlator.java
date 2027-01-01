package com.github.auties00.smalt.capture.harness.meter;

/** Finds a short sound in a long one with Fourier transforms of its own, none of Smalt's. */
final class Correlator {
    private Correlator() {
        throw new AssertionError();
    }

    /** Returns the sums of products of a stretch with the sound at each of its places. */
    static float[] products(float[] stretch, float[] sound) {
        var size = Integer.highestOneBit(sound.length + stretch.length - 1) << 1;
        // the two real signals share one complex transform
        var re = new double[size];
        var im = new double[size];
        for (var index = 0; index < sound.length; index++) {
            re[index] = sound[index];
        }
        for (var index = 0; index < stretch.length; index++) {
            im[index] = stretch[index];
        }
        transform(re, im, false);
        var productRe = new double[size];
        var productIm = new double[size];
        for (var index = 0; index < size; index++) {
            var mirror = (size - index) & (size - 1);
            var soundRe = (re[index] + re[mirror]) / 2;
            var soundIm = (im[index] - im[mirror]) / 2;
            var partRe = (im[index] + im[mirror]) / 2;
            var partIm = (re[mirror] - re[index]) / 2;
            productRe[index] = soundRe * partRe + soundIm * partIm;
            productIm[index] = soundIm * partRe - soundRe * partIm;
        }
        transform(productRe, productIm, true);
        var products = new float[Math.max(1, sound.length - stretch.length + 1)];
        for (var index = 0; index < products.length; index++) {
            products[index] = (float) productRe[index];
        }
        return products;
    }

    static int largest(float[] values) {
        var best = 0;
        for (var index = 1; index < values.length; index++) {
            if (values[index] > values[best]) {
                best = index;
            }
        }
        return best;
    }

    private static void transform(double[] re, double[] im, boolean inverse) {
        var size = re.length;
        for (int index = 1, reversed = 0; index < size; index++) {
            var bit = size >> 1;
            for (; (reversed & bit) != 0; bit >>= 1) {
                reversed ^= bit;
            }
            reversed ^= bit;
            if (index < reversed) {
                var swap = re[index];
                re[index] = re[reversed];
                re[reversed] = swap;
                swap = im[index];
                im[index] = im[reversed];
                im[reversed] = swap;
            }
        }
        var cos = new double[size / 2];
        var sin = new double[size / 2];
        for (var index = 0; index < size / 2; index++) {
            cos[index] = StrictMath.cos(2 * Math.PI * index / size);
            sin[index] = (inverse ? 1 : -1) * StrictMath.sin(2 * Math.PI * index / size);
        }
        for (var half = 1; half < size; half <<= 1) {
            var stride = size / (2 * half);
            for (var start = 0; start < size; start += 2 * half) {
                for (int index = start, turn = 0; index < start + half; index++, turn += stride) {
                    var other = index + half;
                    var productRe = re[other] * cos[turn] - im[other] * sin[turn];
                    var productIm = re[other] * sin[turn] + im[other] * cos[turn];
                    re[other] = re[index] - productRe;
                    im[other] = im[index] - productIm;
                    re[index] += productRe;
                    im[index] += productIm;
                }
            }
        }
        if (inverse) {
            for (var index = 0; index < size; index++) {
                re[index] /= size;
                im[index] /= size;
            }
        }
    }
}
