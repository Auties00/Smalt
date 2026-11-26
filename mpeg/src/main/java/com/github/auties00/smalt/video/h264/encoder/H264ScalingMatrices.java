package com.github.auties00.smalt.video.h264.encoder;

import com.github.auties00.smalt.video.h264.internal.H264Tables;

import java.util.Arrays;
import java.util.Objects;

/**
 * The scaling matrices of an H.264 stream ({@code scaling_list()}, ITU-T H.264 7.3.2.1.1.1 and 7.4.2.1.1): the
 * frequency-dependent weights by which the quantizer step of each transform coefficient is scaled, 16 for the
 * flat weight of no scaling, larger to quantize a frequency coarser and smaller to quantize it finer.
 *
 * <p>There is one matrix per transform size (4x4 and 8x8), prediction (intra and inter) and component (Y, Cb and
 * Cr). A 4x4 matrix holds 16 weights and an 8x8 matrix 64, listed in raster order, row by row from the lowest
 * frequencies, from 1 to 255. The 8x8 matrices of Cb and Cr only apply to 4:4:4 streams, whose chroma takes the
 * 8x8 transform; the sequence parameter set of other streams carries the two 8x8 luma matrices only. A component
 * coded as a separate color plane takes the matrices of its component.
 *
 * <p>{@link #defaults()} returns the default matrices of Tables 7-3 and 7-4, which weigh the high frequencies up
 * to about seven times (intra) or four times (inter) the low ones, as the frequencies a viewer notices least;
 * {@link #flat()} weighs every frequency 16, which is the quantization of a stream without matrices. Other
 * matrices start from either with {@link #withMatrix(int, boolean, int, int[])}. Instances are immutable and
 * thread-safe.
 */
public final class H264ScalingMatrices {
    /**
     * {@code Default_4x4_Intra} of Table 7-3, in zigzag scan order.
     */
    private static final int[] DEFAULT_4X4_INTRA = {6, 13, 13, 20, 20, 20, 28, 28, 28, 28, 32, 32, 32, 37, 37, 42};

    /**
     * {@code Default_4x4_Inter} of Table 7-3, in zigzag scan order.
     */
    private static final int[] DEFAULT_4X4_INTER = {10, 14, 14, 20, 20, 20, 24, 24, 24, 24, 27, 27, 27, 30, 30, 34};

    /**
     * {@code Default_8x8_Intra} of Table 7-4, in zigzag scan order.
     */
    private static final int[] DEFAULT_8X8_INTRA = {
            6, 10, 10, 13, 11, 13, 16, 16, 16, 16, 18, 18, 18, 18, 18, 23,
            23, 23, 23, 23, 23, 25, 25, 25, 25, 25, 25, 25, 27, 27, 27, 27,
            27, 27, 27, 27, 29, 29, 29, 29, 29, 29, 29, 31, 31, 31, 31, 31,
            31, 33, 33, 33, 33, 33, 36, 36, 36, 36, 38, 38, 38, 40, 40, 42
    };

    /**
     * {@code Default_8x8_Inter} of Table 7-4, in zigzag scan order.
     */
    private static final int[] DEFAULT_8X8_INTER = {
            9, 13, 13, 15, 13, 15, 17, 17, 17, 17, 19, 19, 19, 19, 19, 21,
            21, 21, 21, 21, 21, 22, 22, 22, 22, 22, 22, 22, 24, 24, 24, 24,
            24, 24, 24, 24, 25, 25, 25, 25, 25, 25, 25, 27, 27, 27, 27, 27,
            27, 28, 28, 28, 28, 28, 30, 30, 30, 30, 32, 32, 32, 33, 33, 35
    };

    /**
     * The matrices of {@link #defaults()}.
     */
    private static final H264ScalingMatrices DEFAULTS = new H264ScalingMatrices(false);

    /**
     * The matrices of {@link #flat()}.
     */
    private static final H264ScalingMatrices FLAT = new H264ScalingMatrices(true);

    /**
     * The 4x4 weights in raster order, indexed by {@code (intra ? 0 : 3) + component}, the index of
     * {@code ScalingList4x4} in the specification.
     */
    private final int[][] matrices4x4;

    /**
     * The 8x8 weights in raster order, indexed by {@code 2 * component + (intra ? 0 : 1)}, the index of
     * {@code ScalingList8x8} in the specification.
     */
    private final int[][] matrices8x8;

    /**
     * Constructs the default or the flat matrices.
     *
     * @param flat whether every weight is 16
     */
    private H264ScalingMatrices(boolean flat) {
        this.matrices4x4 = new int[6][];
        this.matrices8x8 = new int[6][];
        for (var i = 0; i < 6; i++) {
            matrices4x4[i] = flat ? filled(16) : defaultMatrix(4, i < 3);
            matrices8x8[i] = flat ? filled(64) : defaultMatrix(8, (i & 1) == 0);
        }
    }

    /**
     * Constructs matrices from others.
     *
     * @param matrices4x4 the 4x4 weights, owned by the instance
     * @param matrices8x8 the 8x8 weights, owned by the instance
     */
    private H264ScalingMatrices(int[][] matrices4x4, int[][] matrices8x8) {
        this.matrices4x4 = matrices4x4;
        this.matrices8x8 = matrices8x8;
    }

    /**
     * Returns the default scaling matrices of ITU-T H.264 Tables 7-3 and 7-4: {@code Default_4x4_Intra} and
     * {@code Default_8x8_Intra} for intra blocks, {@code Default_4x4_Inter} and {@code Default_8x8_Inter} for
     * inter blocks, the same for every component.
     *
     * <p>Decoders know these matrices, so a stream signals each of them with a single bit.
     *
     * @return the matrices
     */
    public static H264ScalingMatrices defaults() {
        return DEFAULTS;
    }

    /**
     * Returns the flat scaling matrices: every weight 16, which quantizes like a stream without scaling
     * matrices; a starting point for matrices that change some of them.
     *
     * @return the matrices
     */
    public static H264ScalingMatrices flat() {
        return FLAT;
    }

    /**
     * Returns the default matrix of a size and prediction in raster order.
     *
     * @param size the transform size, 4 or 8
     * @param intra whether the matrix applies to intra blocks
     * @return a fresh array
     */
    static int[] defaultMatrix(int size, boolean intra) {
        var scan = size == 4 ? (intra ? DEFAULT_4X4_INTRA : DEFAULT_4X4_INTER)
                : (intra ? DEFAULT_8X8_INTRA : DEFAULT_8X8_INTER);
        var order = size == 4 ? H264Tables.ZIGZAG_4X4 : H264Tables.ZIGZAG_8X8;
        var raster = new int[scan.length];
        for (var k = 0; k < scan.length; k++) {
            raster[order[k]] = scan[k];
        }
        return raster;
    }

    /**
     * Returns an array of a given length filled with 16.
     *
     * @param length the number of entries
     * @return a fresh array
     */
    private static int[] filled(int length) {
        var weights = new int[length];
        Arrays.fill(weights, 16);
        return weights;
    }

    /**
     * Returns these matrices with one matrix replaced.
     *
     * @param size the transform size: 4 or 8
     * @param intra whether the matrix applies to intra blocks, otherwise to inter blocks
     * @param component the component: 0 for Y, 1 for Cb, 2 for Cr
     * @param weights the weights in raster order: 16 for size 4, 64 for size 8
     * @return the new matrices
     * @throws IllegalArgumentException if the size, the component or the number of weights is invalid, or a
     * weight is not in [1, 255]
     */
    public H264ScalingMatrices withMatrix(int size, boolean intra, int component, int[] weights) {
        Objects.requireNonNull(weights, "weights");
        checkSize(size);
        checkComponent(component);
        var expected = size * size;
        if (weights.length != expected) {
            throw new IllegalArgumentException("a " + size + "x" + size + " scaling matrix holds " + expected
                    + " weights, got " + weights.length);
        }
        for (var weight : weights) {
            if (weight < 1 || weight > 255) {
                throw new IllegalArgumentException("scaling matrix weight " + weight + " is not in [1, 255]");
            }
        }
        var copy4x4 = matrices4x4.clone();
        var copy8x8 = matrices8x8.clone();
        if (size == 4) {
            copy4x4[index4x4(intra, component)] = weights.clone();
        } else {
            copy8x8[index8x8(intra, component)] = weights.clone();
        }
        return new H264ScalingMatrices(copy4x4, copy8x8);
    }

    /**
     * Returns a matrix.
     *
     * @param size the transform size: 4 or 8
     * @param intra whether the matrix applies to intra blocks
     * @param component the component: 0 for Y, 1 for Cb, 2 for Cr
     * @return the weights in raster order, a fresh array
     * @throws IllegalArgumentException if the size or the component is invalid
     */
    public int[] matrix(int size, boolean intra, int component) {
        checkSize(size);
        checkComponent(component);
        return (size == 4 ? matrices4x4[index4x4(intra, component)] : matrices8x8[index8x8(intra, component)])
                .clone();
    }

    /**
     * Returns whether every weight is 16, the quantization of a stream without scaling matrices.
     *
     * @return whether the matrices are flat
     */
    public boolean isFlat() {
        return equals(FLAT);
    }

    /**
     * Returns the index of a 4x4 matrix in {@link #matrices4x4}.
     *
     * @param intra whether the matrix applies to intra blocks
     * @param component the color component: 0 for Y, 1 for Cb, 2 for Cr
     * @return the index
     */
    private static int index4x4(boolean intra, int component) {
        return (intra ? 0 : 3) + component;
    }

    /**
     * Returns the index of an 8x8 matrix in {@link #matrices8x8}.
     *
     * @param intra whether the matrix applies to intra blocks
     * @param component the color component: 0 for Y, 1 for Cb, 2 for Cr
     * @return the index
     */
    private static int index8x8(boolean intra, int component) {
        return 2 * component + (intra ? 0 : 1);
    }

    /**
     * Checks a transform size.
     *
     * @param size the transform size in samples
     * @throws IllegalArgumentException if it is not 4 or 8
     */
    private static void checkSize(int size) {
        if (size != 4 && size != 8) {
            throw new IllegalArgumentException("scaling matrices exist for sizes 4 and 8, got " + size);
        }
    }

    /**
     * Checks a component index.
     *
     * @param component the component index to check
     * @throws IllegalArgumentException if it is not 0, 1 or 2
     */
    private static void checkComponent(int component) {
        if (component < 0 || component > 2) {
            throw new IllegalArgumentException("component " + component + " is not 0 (Y), 1 (Cb) or 2 (Cr)");
        }
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof H264ScalingMatrices that && Arrays.deepEquals(matrices4x4, that.matrices4x4)
                && Arrays.deepEquals(matrices8x8, that.matrices8x8);
    }

    @Override
    public int hashCode() {
        return 31 * Arrays.deepHashCode(matrices4x4) + Arrays.deepHashCode(matrices8x8);
    }

    @Override
    public String toString() {
        return equals(DEFAULTS) ? "H264ScalingMatrices[default]"
                : equals(FLAT) ? "H264ScalingMatrices[flat]" : "H264ScalingMatrices[custom]";
    }
}
