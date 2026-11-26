package com.github.auties00.smalt.video.h264.encoder.internal;

import com.github.auties00.smalt.video.h264.encoder.H264ScalingMatrices;
import com.github.auties00.smalt.video.h264.internal.H264Tables;

/**
 * The quantization and scaling tables of a stream's scaling matrices: per matrix and {@code qP % 6}, the
 * forward multipliers an encoder quantizes with and the {@code LevelScale4x4} and {@code LevelScale8x8} factors
 * of ITU-T H.264 8.5.9, with which the scaling of 8.5.12.1 and 8.5.13.1 reconstructs exactly what a decoder
 * reconstructs.
 *
 * <p>A 4x4 matrix is addressed by the index of its {@code ScalingList4x4}, {@code (intra ? 0 : 3) + iYCbCr};
 * an 8x8 matrix by the index of its {@code ScalingList8x8}, {@code 2 * iYCbCr + (intra ? 0 : 1)}. The forward
 * multiplier of a weight {@code w} is the flat multiplier times {@code 16 / w}, rounded, so it equals the flat
 * multiplier for the flat weight 16. Coefficients are in raster order. Instances are immutable and thread-safe.
 */
final class QuantMatrices {
    /**
     * The tables of flat quantization, every weight 16.
     */
    static final QuantMatrices FLAT = new QuantMatrices(H264ScalingMatrices.flat());

    /**
     * The 4x4 forward multipliers, {@code [matrix][qP % 6][position]}.
     */
    private final int[][][] quant4 = new int[6][6][16];

    /**
     * The {@code LevelScale4x4} factors, {@code [matrix][qP % 6][position]}.
     */
    private final int[][][] scale4 = new int[6][6][16];

    /**
     * The 8x8 forward multipliers, {@code [matrix][qP % 6][position]}.
     */
    private final int[][][] quant8 = new int[6][6][64];

    /**
     * The {@code LevelScale8x8} factors, {@code [matrix][qP % 6][position]}.
     */
    private final int[][][] scale8 = new int[6][6][64];

    /**
     * Derives the tables of scaling matrices.
     *
     * @param matrices the scaling matrices the stream signals
     */
    QuantMatrices(H264ScalingMatrices matrices) {
        for (var list = 0; list < 6; list++) {
            var weights4 = matrices.matrix(4, list < 3, list % 3);
            var weights8 = matrices.matrix(8, (list & 1) == 0, list >> 1);
            for (var m = 0; m < 6; m++) {
                for (var i = 0; i < 16; i++) {
                    quant4[list][m][i] = (Tables.QUANT4[m][i] * 16 + weights4[i] / 2) / weights4[i];
                    scale4[list][m][i] = weights4[i] * H264Tables.NORM_ADJUST_4X4[m * 16 + i];
                }
                for (var i = 0; i < 64; i++) {
                    quant8[list][m][i] = (Tables.QUANT8[m][i] * 16 + weights8[i] / 2) / weights8[i];
                    scale8[list][m][i] = weights8[i] * H264Tables.NORM_ADJUST_8X8[m * 64 + i];
                }
            }
        }
    }

    /**
     * Returns the tables of a stream.
     *
     * @param matrices the stream's scaling matrices, or {@code null} for flat quantization
     * @return the tables, {@link #FLAT} for {@code null}
     */
    static QuantMatrices of(H264ScalingMatrices matrices) {
        return matrices == null || matrices.isFlat() ? FLAT : new QuantMatrices(matrices);
    }

    /**
     * Returns the index of a 4x4 matrix.
     *
     * @param intra whether the block belongs to an intra macroblock
     * @param component {@code iYCbCr}: 0 for Y, 1 for Cb, 2 for Cr
     * @return the index
     */
    static int list4(boolean intra, int component) {
        return (intra ? 0 : 3) + component;
    }

    /**
     * Returns the index of an 8x8 matrix.
     *
     * @param intra whether the block belongs to an intra macroblock
     * @param component {@code iYCbCr}: 0 for Y, 1 for Cb, 2 for Cr
     * @return the index
     */
    static int list8(boolean intra, int component) {
        return 2 * component + (intra ? 0 : 1);
    }

    /**
     * Returns the 4x4 forward multipliers of a matrix at a quantizer.
     *
     * @param list the matrix, see {@link #list4}
     * @param qp the quantizer {@code qP}
     * @return the 16 multipliers, not to be modified
     */
    int[] quant4(int list, int qp) {
        return quant4[list][qp % 6];
    }

    /**
     * Returns the 8x8 forward multipliers of a matrix at a quantizer.
     *
     * @param list the matrix, see {@link #list8}
     * @param qp the quantizer {@code qP}
     * @return the 64 multipliers, not to be modified
     */
    int[] quant8(int list, int qp) {
        return quant8[list][qp % 6];
    }

    /**
     * Returns the {@code LevelScale4x4} factors of a matrix at a quantizer.
     *
     * @param list the matrix, see {@link #list4}
     * @param qp the quantizer {@code qP}
     * @return the 16 factors, not to be modified
     */
    int[] scale4(int list, int qp) {
        return scale4[list][qp % 6];
    }

    /**
     * Returns the {@code LevelScale8x8} factors of a matrix at a quantizer.
     *
     * @param list the matrix, see {@link #list8}
     * @param qp the quantizer {@code qP}
     * @return the 64 factors, not to be modified
     */
    int[] scale8(int list, int qp) {
        return scale8[list][qp % 6];
    }

    /**
     * Scales the levels of a 4x4 block into coefficients (8.5.12.1).
     *
     * @param levels the levels in raster order
     * @param levelOffset the index of the first level
     * @param start {@code 1} to leave the DC coefficient to the caller, which receives {@code 0} there, or
     * {@code 0}
     * @param qp the quantizer {@code qP}
     * @param list the matrix, see {@link #list4}
     * @param out receives the 16 coefficients in raster order
     * @param outOffset the index of the first coefficient
     */
    void dequantize4x4(int[] levels, int levelOffset, int start, int qp, int list, int[] out, int outOffset) {
        var scale = scale4[list][qp % 6];
        var q = qp / 6;
        if (start != 0) {
            out[outOffset] = 0;
        }
        for (var r = start; r < 16; r++) {
            var value = levels[levelOffset + r] * scale[r];
            out[outOffset + r] = q >= 4 ? value << (q - 4) : (value + (1 << (3 - q))) >> (4 - q);
        }
    }

    /**
     * Scales the levels of an 8x8 block into coefficients (8.5.13.1).
     *
     * @param levels the levels in raster order
     * @param levelOffset the index of the first level
     * @param qp the quantizer {@code qP}
     * @param list the matrix, see {@link #list8}
     * @param out receives the 64 coefficients in raster order
     * @param outOffset the index of the first coefficient
     */
    void dequantize8x8(int[] levels, int levelOffset, int qp, int list, int[] out, int outOffset) {
        var scale = scale8[list][qp % 6];
        var q = qp / 6;
        for (var r = 0; r < 64; r++) {
            var value = levels[levelOffset + r] * scale[r];
            out[outOffset + r] = q >= 6 ? value << (q - 6) : (value + (1 << (5 - q))) >> (6 - q);
        }
    }

    /**
     * Quantizes a 4x4 block of coefficients with a dead-zone rounding offset.
     *
     * @param coef the 16 coefficients in raster order
     * @param coefOffset the index of the first coefficient
     * @param mf the 16 multipliers
     * @param bias the rounding offset
     * @param shift the right shift
     * @param limit the largest level magnitude
     * @param start {@code 1} to leave the DC level untouched, or {@code 0}
     * @param levels receives the levels in raster order
     * @param levelOffset the index of the first level
     * @return the number of non-zero levels
     */
    static int quantize4x4(int[] coef, int coefOffset, int[] mf, long bias, int shift, int limit, int start,
                           int[] levels, int levelOffset) {
        var count = 0;
        for (var r = start; r < 16; r++) {
            var c = coef[coefOffset + r];
            var level = (int) Math.min(limit, ((long) Math.abs(c) * mf[r] + bias) >> shift);
            levels[levelOffset + r] = c < 0 ? -level : level;
            count += level != 0 ? 1 : 0;
        }
        return count;
    }

    /**
     * Quantizes an 8x8 block of coefficients with a dead-zone rounding offset.
     *
     * @param coef the 64 coefficients in raster order
     * @param coefOffset the index of the first coefficient
     * @param mf the 64 multipliers
     * @param bias the rounding offset
     * @param shift the right shift
     * @param limit the largest level magnitude
     * @param levels receives the levels in raster order
     * @param levelOffset the index of the first level
     * @return the number of non-zero levels
     */
    static int quantize8x8(int[] coef, int coefOffset, int[] mf, long bias, int shift, int limit, int[] levels,
                           int levelOffset) {
        var count = 0;
        for (var r = 0; r < 64; r++) {
            var c = coef[coefOffset + r];
            var level = (int) Math.min(limit, ((long) Math.abs(c) * mf[r] + bias) >> shift);
            levels[levelOffset + r] = c < 0 ? -level : level;
            count += level != 0 ? 1 : 0;
        }
        return count;
    }

    /**
     * Quantizes one DC coefficient of an Intra_16x16 luma or a chroma DC array: one more shift than the AC
     * coefficients, with twice their rounding offset.
     *
     * @param value the transformed DC value
     * @param mf the multiplier of the DC position
     * @param bias the rounding offset of the AC positions
     * @param shift the quantization shift of the AC positions
     * @param limit the largest level magnitude
     * @return the level
     */
    static int quantizeDc(int value, int mf, long bias, int shift, int limit) {
        var level = (int) Math.min(limit, ((long) Math.abs(value) * mf + 2 * bias) >> (shift + 1));
        return value < 0 ? -level : level;
    }
}
