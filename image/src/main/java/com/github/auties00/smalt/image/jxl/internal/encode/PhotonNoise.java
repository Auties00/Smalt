/* Ports libjxl 0.11.2 (lib/jxl/enc_photon_noise.cc: SimulatePhotonNoise; enc_noise.cc: EncodeNoise). Copyright the
   JPEG XL Project Authors; BSD 3-Clause License. Modified for Smalt. */
package com.github.auties00.smalt.image.jxl.internal.encode;

/**
 * Computes the noise parameters (ISO/IEC 18181-1 G.1.6) that simulate the photon noise of a full-frame camera
 * sensor at an ISO sensitivity, and writes them.
 */
public final class PhotonNoise {
    private static final float PHOTONS_PER_LX_S_PER_UM2 = 11260;

    private static final float EFFECTIVE_QUANTUM_EFFICIENCY = 0.20f;

    private static final float PHOTO_RESPONSE_NON_UNIFORMITY = 0.005f;

    private static final float INPUT_REFERRED_READ_NOISE = 3;

    private static final float SENSOR_AREA_UM2 = 36000.0f * 24000;

    private static final float OPSIN_BIAS = 0.0037930732552754493f;

    private static final int POINTS = 8;

    private PhotonNoise() {
        throw new AssertionError();
    }

    /**
     * Computes the quantized noise intensity table of an image.
     *
     * @param width the image width
     * @param height the image height
     * @param iso the ISO sensitivity to simulate, above 0
     * @return the eight table values, from 0 to 1023, in units of 1/1024
     */
    public static int[] lut(int width, int height, float iso) {
        var biasCbrt = (float) StrictMath.cbrt(OPSIN_BIAS);
        var h18 = 10 / iso;
        var pixelArea = SENSOR_AREA_UM2 / ((float) width * height);
        var electrons18 = EFFECTIVE_QUANTUM_EFFICIENCY * PHOTONS_PER_LX_S_PER_UM2 * h18 * pixelArea;
        var out = new int[POINTS];
        for (var i = 0; i < POINTS; i++) {
            var scaledIndex = i / (POINTS - 2.0f);
            var y = 2 * scaledIndex;
            var linear = Math.max(0.0f, cube(y - biasCbrt) + OPSIN_BIAS);
            var electrons = electrons18 * (linear / 0.18f);
            var noise = (float) Math.sqrt(square(INPUT_REFERRED_READ_NOISE) + electrons
                    + square(PHOTO_RESPONSE_NON_UNIFORMITY * electrons));
            var linearNoise = noise * (0.18f / electrons18);
            var opsinDerivative = (1.0f / 3) / square((float) StrictMath.cbrt(linear - OPSIN_BIAS));
            var opsinNoise = linearNoise * opsinDerivative;
            var value = Math.clamp(opsinNoise / (0.22f * (float) Math.sqrt(2.0f) * 1.13f), 0.0f, 1.0f);
            out[i] = (int) Math.clamp(Math.round(value * 1024.0f), 0, 1023);
        }
        return out;
    }

    /**
     * Writes the noise parameters of the LF global section.
     *
     * @param lut the quantized table
     * @param w the output
     */
    public static void write(int[] lut, JxlBitWriter w) {
        for (var v : lut) {
            w.write(10, v);
        }
    }

    private static float square(float x) {
        return x * x;
    }

    private static float cube(float x) {
        return x * x * x;
    }
}
