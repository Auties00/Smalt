package com.github.auties00.smalt.video.hevc.encoder;

import java.util.Arrays;
import java.util.Objects;

/**
 * The scaling lists of an HEVC stream ({@code scaling_list_data()}, ITU-T H.265 7.3.4 and 7.4.5): the
 * frequency-dependent weights by which the quantizer step of each transform coefficient is scaled, sixteen for
 * the flat weight of no scaling, larger to quantize a frequency coarser and smaller to quantize it finer.
 *
 * <p>There is one list per transform size (4x4, 8x8, 16x16 and 32x32), prediction (intra and inter) and
 * component (Y, Cb and Cr), except that the 32x32 lists exist for luma only: the 32x32 chroma blocks of 4:4:4
 * video take the 16x16 chroma lists, as the specification derives them. A 4x4 list holds 16 weights, one per
 * coefficient; every larger list holds 64 weights on an 8x8 grid, each covering a square of coefficients, and
 * the 16x16 and 32x32 lists have a separate weight for the DC coefficient. Weights are listed in raster order,
 * row by row from the lowest frequencies, and range from 1 to 255.
 *
 * <p>{@link #defaults()} returns the default lists of Tables 7-5 and 7-6, which weigh the high frequencies of
 * blocks of 8x8 and larger up to about seven times; other lists start from them with
 * {@link #withList(int, boolean, int, int[], int)}. Instances are immutable and thread-safe.
 */
public final class HevcScalingLists {
    /**
     * The default 8x8 intra list of Table 7-6 in raster order.
     */
    private static final int[] DEFAULT_INTRA = {
            16, 16, 16, 16, 17, 18, 21, 24,
            16, 16, 16, 16, 17, 19, 22, 25,
            16, 16, 17, 18, 20, 22, 25, 29,
            16, 16, 18, 21, 24, 27, 31, 36,
            17, 17, 20, 24, 30, 35, 41, 47,
            18, 19, 22, 27, 35, 44, 54, 65,
            21, 22, 25, 31, 41, 54, 70, 88,
            24, 25, 29, 36, 47, 65, 88, 115
    };

    /**
     * The default 8x8 inter list of Table 7-6 in raster order.
     */
    private static final int[] DEFAULT_INTER = {
            16, 16, 16, 16, 17, 18, 20, 24,
            16, 16, 16, 17, 18, 20, 24, 25,
            16, 16, 17, 18, 20, 24, 25, 28,
            16, 17, 18, 20, 24, 25, 28, 33,
            17, 18, 20, 24, 25, 28, 33, 41,
            18, 20, 24, 25, 28, 33, 41, 54,
            20, 24, 25, 28, 33, 41, 54, 71,
            24, 25, 28, 33, 41, 54, 71, 91
    };

    /**
     * The lists of {@link #defaults()}.
     */
    private static final HevcScalingLists DEFAULTS = new HevcScalingLists();

    /**
     * The weights of each list in raster order, indexed {@code [sizeId][matrixId]}: 16 for {@code sizeId} 0 and
     * 64 otherwise; {@code matrixId} is {@code component} for intra and {@code 3 + component} for inter lists, of
     * which {@code sizeId} 3 uses 0 and 3 only.
     */
    private final int[][][] lists;

    /**
     * The DC weights of the 16x16 and 32x32 lists, indexed {@code [sizeId - 2][matrixId]}.
     */
    private final int[][] dc;

    /**
     * Constructs the default lists.
     */
    private HevcScalingLists() {
        this.lists = new int[4][6][];
        this.dc = new int[2][6];
        for (var sizeId = 0; sizeId < 4; sizeId++) {
            for (var matrixId = 0; matrixId < 6; matrixId++) {
                lists[sizeId][matrixId] = defaultList(sizeId, matrixId);
            }
        }
        for (var row : dc) {
            Arrays.fill(row, 16);
        }
    }

    /**
     * Constructs lists from others.
     *
     * @param lists the weights, owned by the instance
     * @param dc the DC weights, owned by the instance
     */
    private HevcScalingLists(int[][][] lists, int[][] dc) {
        this.lists = lists;
        this.dc = dc;
    }

    /**
     * Returns the default scaling lists of ITU-T H.265 Tables 7-5 and 7-6: flat 4x4 lists and, for the larger
     * sizes, the default intra list for intra blocks and the default inter list for inter blocks, with a DC
     * weight of 16.
     *
     * <p>A stream whose lists are the defaults signals them with {@code scaling_list_enabled_flag} alone, without
     * coding any list.
     *
     * @return the lists
     */
    public static HevcScalingLists defaults() {
        return DEFAULTS;
    }

    /**
     * Returns the default list of a size and matrix in raster order.
     *
     * @param sizeId the size index, 0 to 3
     * @param matrixId the matrix index, 0 to 5
     * @return a fresh array
     */
    private static int[] defaultList(int sizeId, int matrixId) {
        if (sizeId == 0) {
            var flat = new int[16];
            Arrays.fill(flat, 16);
            return flat;
        }
        return (matrixId < 3 ? DEFAULT_INTRA : DEFAULT_INTER).clone();
    }

    /**
     * Returns these lists with one list replaced, its DC weight being its first weight.
     *
     * @param size the transform size: 4, 8, 16 or 32
     * @param intra whether the list applies to intra blocks, otherwise to inter blocks
     * @param component the component: 0 for Y, 1 for Cb, 2 for Cr; 0 for size 32
     * @param weights the weights in raster order: 16 for size 4, 64 (an 8x8 grid) for the other sizes
     * @return the new lists
     * @throws IllegalArgumentException if the size, the component or the number of weights is invalid, or a
     * weight is not in [1, 255]
     */
    public HevcScalingLists withList(int size, boolean intra, int component, int[] weights) {
        Objects.requireNonNull(weights, "weights");
        return withList(size, intra, component, weights, weights.length == 0 ? 0 : weights[0]);
    }

    /**
     * Returns these lists with one list replaced.
     *
     * @param size the transform size: 4, 8, 16 or 32
     * @param intra whether the list applies to intra blocks, otherwise to inter blocks
     * @param component the component: 0 for Y, 1 for Cb, 2 for Cr; 0 for size 32
     * @param weights the weights in raster order: 16 for size 4, 64 (an 8x8 grid) for the other sizes
     * @param dcWeight the weight of the DC coefficient of a 16x16 or 32x32 block, from 1 to 255; for sizes 4
     * and 8 it must equal {@code weights[0]}
     * @return the new lists
     * @throws IllegalArgumentException if the size, the component or the number of weights is invalid, a
     * weight is not in [1, 255], or a DC weight is given that sizes 4 and 8 do not have
     */
    public HevcScalingLists withList(int size, boolean intra, int component, int[] weights, int dcWeight) {
        Objects.requireNonNull(weights, "weights");
        var sizeId = sizeId(size);
        if (component < 0 || component > 2 || (sizeId == 3 && component != 0)) {
            throw new IllegalArgumentException("no " + size + "x" + size + " scaling list for component "
                    + component);
        }
        var expected = sizeId == 0 ? 16 : 64;
        if (weights.length != expected) {
            throw new IllegalArgumentException("a " + size + "x" + size + " scaling list holds " + expected
                    + " weights, got " + weights.length);
        }
        for (var weight : weights) {
            checkWeight(weight);
        }
        checkWeight(dcWeight);
        if (sizeId < 2 && dcWeight != weights[0]) {
            throw new IllegalArgumentException("a " + size + "x" + size + " scaling list has no separate DC weight");
        }
        var matrixId = (intra ? 0 : 3) + component;
        var copy = new int[4][6][];
        for (var s = 0; s < 4; s++) {
            copy[s] = lists[s].clone();
        }
        copy[sizeId][matrixId] = weights.clone();
        var dcCopy = new int[][]{dc[0].clone(), dc[1].clone()};
        if (sizeId >= 2) {
            dcCopy[sizeId - 2][matrixId] = dcWeight;
        }
        return new HevcScalingLists(copy, dcCopy);
    }

    /**
     * Returns a list.
     *
     * @param size the transform size: 4, 8, 16 or 32
     * @param intra whether the list applies to intra blocks
     * @param component the component, 0 for size 32
     * @return the weights in raster order, a fresh array
     * @throws IllegalArgumentException if the size or the component is invalid
     */
    public int[] list(int size, boolean intra, int component) {
        var sizeId = sizeId(size);
        if (component < 0 || component > 2 || (sizeId == 3 && component != 0)) {
            throw new IllegalArgumentException("no " + size + "x" + size + " scaling list for component "
                    + component);
        }
        return lists[sizeId][(intra ? 0 : 3) + component].clone();
    }

    /**
     * Returns the DC weight of a list.
     *
     * @param size the transform size: 4, 8, 16 or 32
     * @param intra whether the list applies to intra blocks
     * @param component the component, 0 for size 32
     * @return the weight of the DC coefficient: the list's own for sizes 16 and 32, its first weight otherwise
     * @throws IllegalArgumentException if the size or the component is invalid
     */
    public int dcWeight(int size, boolean intra, int component) {
        var weights = list(size, intra, component);
        var sizeId = sizeId(size);
        return sizeId < 2 ? weights[0] : dc[sizeId - 2][(intra ? 0 : 3) + component];
    }

    /**
     * Returns the {@code sizeId} of a transform size.
     *
     * @param size the transform size in samples
     * @return the index, 0 to 3
     * @throws IllegalArgumentException if the size is not 4, 8, 16 or 32
     */
    private static int sizeId(int size) {
        return switch (size) {
            case 4 -> 0;
            case 8 -> 1;
            case 16 -> 2;
            case 32 -> 3;
            default -> throw new IllegalArgumentException("scaling lists exist for sizes 4, 8, 16 and 32, got "
                    + size);
        };
    }

    /**
     * Checks a weight.
     *
     * @param weight the weight to check
     * @throws IllegalArgumentException if it is not in [1, 255]
     */
    private static void checkWeight(int weight) {
        if (weight < 1 || weight > 255) {
            throw new IllegalArgumentException("scaling list weight " + weight + " is not in [1, 255]");
        }
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof HevcScalingLists that)) {
            return false;
        }
        for (var sizeId = 0; sizeId < 4; sizeId++) {
            for (var matrixId = 0; matrixId < 6; matrixId += sizeId == 3 ? 3 : 1) {
                if (!Arrays.equals(lists[sizeId][matrixId], that.lists[sizeId][matrixId])) {
                    return false;
                }
            }
        }
        return Arrays.equals(dc[0], that.dc[0]) && dc[1][0] == that.dc[1][0] && dc[1][3] == that.dc[1][3];
    }

    @Override
    public int hashCode() {
        var hash = 1;
        for (var sizeId = 0; sizeId < 4; sizeId++) {
            for (var matrixId = 0; matrixId < 6; matrixId += sizeId == 3 ? 3 : 1) {
                hash = 31 * hash + Arrays.hashCode(lists[sizeId][matrixId]);
            }
        }
        return 31 * (31 * (31 * hash + Arrays.hashCode(dc[0])) + dc[1][0]) + dc[1][3];
    }

    @Override
    public String toString() {
        return equals(DEFAULTS) ? "HevcScalingLists[default]" : "HevcScalingLists[custom]";
    }
}
