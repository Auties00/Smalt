package com.github.auties00.smalt.capture.internal.convert;

import com.github.auties00.smalt.image.Chromaticity;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.Yuv16Picture;

/**
 * Encodes linear scRGB light, the format of a Windows HDR desktop, into 10-bit limited-range BT.2100 PQ
 * Y'CbCr 4:2:0.
 *
 * <p>scRGB has the primaries and white point of BT.709 and a linear transfer in which 1.0 is 80 cd/m2
 * (IEC 61966-2-2). Each pixel is converted to BT.2020 primaries with the matrix that SMPTE RP 177 derives
 * from the two sets of chromaticities (the matrix ITU-R BT.2087 tabulates), scaled to absolute luminance
 * and divided by the 10000 cd/m2 peak of SMPTE ST 2084, clamped to 0..1 (negative light, out of the
 * BT.2020 gamut, becomes 0) and encoded with the ST 2084 inverse EOTF. Luma is
 * {@code Y' = 0.2627 R' + 0.6780 G' + 0.0593 B'} and chroma {@code Cb = (B' - Y') / 1.8814},
 * {@code Cr = (R' - Y') / 1.4746} (BT.2020 non-constant luminance), each chroma sample from the average
 * R'G'B' of the 2x2 pixels it covers, quantized to {@code 64 + 876 Y'} and {@code 512 + 896 C} and
 * rounded to nearest (BT.2100 narrow range).
 *
 * <p>The inverse EOTF is tabulated at 1024 points per octave from 2^-40 to 1 and interpolated linearly
 * (below 2^-40, 10^-8 cd/m2, the signal is that of 2^-40, a hundredth of a 10-bit code value above
 * black), which keeps it within a millionth of the exact curve; with the single-precision arithmetic
 * of the rest, a code value differs from an exact computation only where the exact value lies within a
 * ten-thousandth of a rounding boundary. An instance holds per-row scratch and belongs to one thread.
 */
public final class PqEncoder {
    /**
     * The luminance of scRGB 1.0, in cd/m2.
     */
    public static final float SCRGB_WHITE_NITS = 80;

    /**
     * The peak luminance of SMPTE ST 2084, in cd/m2.
     */
    private static final float PQ_PEAK_NITS = 10_000;

    /**
     * The BT.2020 luma weight of red.
     */
    private static final float KR = 0.2627f;

    /**
     * The BT.2020 luma weight of blue.
     */
    private static final float KB = 0.0593f;

    /**
     * The BT.2020 luma weight of green.
     */
    private static final float KG = 1 - KR - KB;

    /**
     * The table points per octave, as mantissa bits.
     */
    private static final int STEP_BITS = 10;

    /**
     * The octaves below 1 the table covers.
     */
    private static final int OCTAVES = 40;

    /**
     * The biased single-precision exponent of the smallest tabulated value, 2^-40.
     */
    private static final int LOW_EXPONENT = 127 - OCTAVES;

    /**
     * The mantissa bits below a table step.
     */
    private static final int FRACTION_BITS = 23 - STEP_BITS;

    /**
     * The ST 2084 inverse EOTF at 2^-40 times every step of 1 + k / 1024 up to 1.
     */
    private static final float[] TRANSFER = transferTable();

    /**
     * The scRGB to BT.2020 matrix, scaled by {@code 80 / 10000}, row-major.
     */
    private static final float[] MATRIX = matrix();

    /**
     * The encoded R'G'B' of the upper row.
     */
    private float[] upper = new float[0];

    /**
     * The encoded R'G'B' of the lower row.
     */
    private float[] lower = new float[0];

    /**
     * Creates an encoder whose scratch grows on first use.
     */
    public PqEncoder() {
    }

    /**
     * Encodes two rows of linear scRGB pixels into a row pair of a 10-bit 4:2:0 picture.
     *
     * @param first the upper row: red, green and blue of each pixel, from {@code offset}
     * @param second the lower row, laid out like the upper one
     * @param offset the index of the first pixel's red in both rows
     * @param width the number of pixels, even
     * @param out the 10-bit picture
     * @param row the picture row of the upper row, even
     */
    public void encode(float[] first, float[] second, int offset, int width, Yuv16Picture out, int row) {
        if (upper.length < 3 * width) {
            upper = new float[3 * width];
            lower = new float[3 * width];
        }
        transfer(first, offset, upper, width);
        transfer(second, offset, lower, width);
        var y = out.y();
        var yStride = out.yStride();
        luma(upper, width, y, row * yStride);
        luma(lower, width, y, (row + 1) * yStride);
        var u = out.u();
        var v = out.v();
        var chroma = (row >> 1) * out.uvStride();
        for (var x = 0; x < width; x += 2) {
            var i = 3 * x;
            var r = (upper[i] + upper[i + 3] + lower[i] + lower[i + 3]) * 0.25f;
            var g = (upper[i + 1] + upper[i + 4] + lower[i + 1] + lower[i + 4]) * 0.25f;
            var b = (upper[i + 2] + upper[i + 5] + lower[i + 2] + lower[i + 5]) * 0.25f;
            var luma = KR * r + KG * g + KB * b;
            u[chroma + (x >> 1)] = (short) Math.round(512 + 896 * ((b - luma) / (2 * (1 - KB))));
            v[chroma + (x >> 1)] = (short) Math.round(512 + 896 * ((r - luma) / (2 * (1 - KR))));
        }
    }

    /**
     * Converts a row of linear scRGB pixels to encoded BT.2020 R'G'B'.
     *
     * @param source the linear pixels
     * @param offset the index of the first pixel's red
     * @param target the encoded pixels, from index 0
     * @param width the number of pixels
     */
    private static void transfer(float[] source, int offset, float[] target, int width) {
        var m = MATRIX;
        for (var x = 0; x < width; x++) {
            var s = offset + 3 * x;
            var r = source[s];
            var g = source[s + 1];
            var b = source[s + 2];
            var t = 3 * x;
            target[t] = encode(m[0] * r + m[1] * g + m[2] * b);
            target[t + 1] = encode(m[3] * r + m[4] * g + m[5] * b);
            target[t + 2] = encode(m[6] * r + m[7] * g + m[8] * b);
        }
    }

    /**
     * Writes the luma of a row of encoded pixels.
     *
     * @param encoded the encoded pixels
     * @param width the number of pixels
     * @param y the luma plane
     * @param offset the index of the row's first sample
     */
    private static void luma(float[] encoded, int width, short[] y, int offset) {
        for (var x = 0; x < width; x++) {
            var i = 3 * x;
            y[offset + x] = (short) Math.round(64 + 876 * (KR * encoded[i] + KG * encoded[i + 1] + KB * encoded[i + 2]));
        }
    }

    /**
     * Encodes a normalized linear value with the tabulated inverse EOTF.
     *
     * @param linear the luminance divided by 10000 cd/m2; NaN, negative values and values above 1 are
     * clamped
     * @return the PQ signal, 0 to 1
     */
    private static float encode(float linear) {
        if (!(linear > 0)) {
            return 0;
        }
        if (linear >= 1) {
            return 1;
        }
        var bits = Float.floatToRawIntBits(linear);
        var index = (bits >>> FRACTION_BITS) - (LOW_EXPONENT << STEP_BITS);
        if (index < 0) {
            return TRANSFER[0];
        }
        var fraction = (bits & ((1 << FRACTION_BITS) - 1)) * (1f / (1 << FRACTION_BITS));
        var low = TRANSFER[index];
        return low + (TRANSFER[index + 1] - low) * fraction;
    }

    /**
     * Returns the exact ST 2084 inverse EOTF.
     *
     * @param linear the luminance divided by 10000 cd/m2, 0 to 1
     * @return the PQ signal
     */
    static double inverseEotf(double linear) {
        var m1 = 2610.0 / 16384;
        var m2 = 2523.0 / 4096 * 128;
        var c1 = 3424.0 / 4096;
        var c2 = 2413.0 / 4096 * 32;
        var c3 = 2392.0 / 4096 * 32;
        var power = StrictMath.pow(linear, m1);
        return StrictMath.pow((c1 + c2 * power) / (1 + c3 * power), m2);
    }

    /**
     * Tabulates the inverse EOTF from 2^-40 to 1.
     *
     * @return the table, by the exponent and the leading mantissa bits of the value
     */
    private static float[] transferTable() {
        var table = new float[(OCTAVES << STEP_BITS) + 1];
        for (var index = 0; index < table.length; index++) {
            var value = Float.intBitsToFloat(((LOW_EXPONENT << STEP_BITS) + index) << FRACTION_BITS);
            table[index] = (float) inverseEotf(value);
        }
        return table;
    }

    /**
     * Derives the BT.709 to BT.2020 matrix from the chromaticities (SMPTE RP 177) and scales it from scRGB
     * to the normalized luminance of ST 2084.
     *
     * @return the matrix, row-major
     */
    private static float[] matrix() {
        var source = rgbToXyz(ColorPrimaries.BT709);
        var target = invert(rgbToXyz(ColorPrimaries.BT2020));
        var scale = SCRGB_WHITE_NITS / PQ_PEAK_NITS;
        var matrix = new float[9];
        for (var row = 0; row < 3; row++) {
            for (var column = 0; column < 3; column++) {
                var sum = 0.0;
                for (var k = 0; k < 3; k++) {
                    sum += target[row][k] * source[k][column];
                }
                matrix[3 * row + column] = (float) (sum * scale);
            }
        }
        return matrix;
    }

    /**
     * Returns the RGB to CIE XYZ matrix of a set of primaries, white normalized to {@code Y = 1}.
     *
     * @param primaries the chromaticities of the red, green and blue primaries and the white point
     * @return the matrix
     */
    private static double[][] rgbToXyz(ColorPrimaries primaries) {
        var red = primaries.red().orElseThrow();
        var green = primaries.green().orElseThrow();
        var blue = primaries.blue().orElseThrow();
        var white = primaries.white().orElseThrow();
        var columns = new double[][]{xyz(red), xyz(green), xyz(blue)};
        var basis = new double[3][3];
        for (var row = 0; row < 3; row++) {
            for (var column = 0; column < 3; column++) {
                basis[row][column] = columns[column][row];
            }
        }
        var weights = multiply(invert(basis), xyz(white));
        var result = new double[3][3];
        for (var row = 0; row < 3; row++) {
            for (var column = 0; column < 3; column++) {
                result[row][column] = basis[row][column] * weights[column];
            }
        }
        return result;
    }

    /**
     * Returns the XYZ of a chromaticity at {@code Y = 1}.
     *
     * @param chromaticity the CIE 1931 x and y coordinates
     * @return {@code {x / y, 1, (1 - x - y) / y}}
     */
    private static double[] xyz(Chromaticity chromaticity) {
        return new double[]{chromaticity.x() / chromaticity.y(), 1, (1 - chromaticity.x() - chromaticity.y()) / chromaticity.y()};
    }

    /**
     * Multiplies a 3x3 matrix by a vector.
     *
     * @param matrix the 3x3 matrix, by rows
     * @param vector the vector of 3 values
     * @return the product
     */
    private static double[] multiply(double[][] matrix, double[] vector) {
        var result = new double[3];
        for (var row = 0; row < 3; row++) {
            result[row] = matrix[row][0] * vector[0] + matrix[row][1] * vector[1] + matrix[row][2] * vector[2];
        }
        return result;
    }

    /**
     * Inverts a 3x3 matrix.
     *
     * @param m the matrix, invertible
     * @return the inverse
     */
    private static double[][] invert(double[][] m) {
        var a = m[1][1] * m[2][2] - m[1][2] * m[2][1];
        var b = m[1][2] * m[2][0] - m[1][0] * m[2][2];
        var c = m[1][0] * m[2][1] - m[1][1] * m[2][0];
        var determinant = m[0][0] * a + m[0][1] * b + m[0][2] * c;
        return new double[][]{
                {a / determinant, (m[0][2] * m[2][1] - m[0][1] * m[2][2]) / determinant, (m[0][1] * m[1][2] - m[0][2] * m[1][1]) / determinant},
                {b / determinant, (m[0][0] * m[2][2] - m[0][2] * m[2][0]) / determinant, (m[0][2] * m[1][0] - m[0][0] * m[1][2]) / determinant},
                {c / determinant, (m[0][1] * m[2][0] - m[0][0] * m[2][1]) / determinant, (m[0][0] * m[1][1] - m[0][1] * m[1][0]) / determinant}
        };
    }
}
