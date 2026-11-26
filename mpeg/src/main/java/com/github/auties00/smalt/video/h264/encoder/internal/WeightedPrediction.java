package com.github.auties00.smalt.video.h264.encoder.internal;

import com.github.auties00.smalt.internal.bits.MsbBitWriter;

/**
 * The weighted sample prediction of the picture being coded (ITU-T H.264 8.4.2.3): the explicit weights and
 * offsets of each reference of a P picture, which its slice headers carry in {@code pred_weight_table()}, or the
 * implicit weights of a B picture, which follow from the distances in display order between the picture and
 * its two references ({@code weighted_bipred_idc} 2).
 *
 * <p>The explicit weights of a reference are estimated from the mean and the standard deviation of each
 * component of the source picture and of the reference: the weight scales the reference's spread to the
 * picture's and the offset moves its mean onto the picture's, as a fade to or from black or a change of
 * brightness needs. A component keeps them only when they lower the difference between the picture and the
 * reference without motion, over every other sample of every other row, by at least a twentieth; otherwise its
 * flag is cleared and it predicts unweighted. For each reference whose luma is weighted the class also keeps a
 * weighted copy of its luma planes, half-sample planes included, which the motion search compares the picture
 * with; the prediction itself is weighted after its interpolation, as the decoding process does.
 *
 * <p>Instances are written by the encoding thread before a picture is analyzed and only read while it is.
 */
final class WeightedPrediction {
    /**
     * The {@code luma_log2_weight_denom} and {@code chroma_log2_weight_denom} of explicit weights.
     */
    static final int DENOM = 6;

    /**
     * The weight of an unweighted prediction at {@link #DENOM}.
     */
    private static final int UNIT = 1 << DENOM;

    /**
     * The {@code logWD} of implicit weights.
     */
    private static final int IMPLICIT_DENOM = 5;

    /**
     * The sampling step of the statistics, in samples and rows.
     */
    private static final int STEP = 2;

    /**
     * The explicit weight of each reference index and component (0 luma, 1 Cb, 2 Cr), {@link #UNIT} when the
     * component is not weighted.
     */
    private final int[][] weights;

    /**
     * The explicit offset of each reference index and component, 0 when the component is not weighted.
     */
    private final int[][] offsets;

    /**
     * Whether each reference index and component is weighted ({@code luma_weight_l0_flag} for luma,
     * {@code chroma_weight_l0_flag} for both chroma components together).
     */
    private final boolean[][] flags;

    /**
     * The weighted luma copy of each reference index whose luma is weighted, which the motion search reads.
     */
    private final Frame[] shadows;

    /**
     * The number of reference indices of the P picture, 0 for other pictures.
     */
    private int count;

    /**
     * The implicit weight of the list 0 prediction of a bi-predicted block of the B picture.
     */
    private int implicit0 = 32;

    /**
     * The implicit weight of the list 1 prediction of a bi-predicted block of the B picture.
     */
    private int implicit1 = 32;

    /**
     * Constructs the weights of a stream.
     *
     * @param refs the largest number of reference indices of a P picture
     */
    WeightedPrediction(int refs) {
        this.weights = new int[refs][3];
        this.offsets = new int[refs][3];
        this.flags = new boolean[refs][2];
        this.shadows = new Frame[refs];
    }

    /**
     * Estimates the explicit weights of the references of a P picture and builds the weighted copies of the
     * references whose luma is weighted.
     *
     * @param source the source picture
     * @param refs the references by reference index
     * @param refCount the number of reference indices
     */
    void estimate(Frame source, Frame[] refs, int refCount) {
        count = refCount;
        implicit0 = 32;
        implicit1 = 32;
        for (var i = 0; i < refCount; i++) {
            var ref = refs[i];
            var luma = estimate(source.y, ref.y, source.lumaOrigin, source.lumaStride, source.width, source.height,
                    i, 0);
            flags[i][0] = luma;
            var cb = estimate(source.u, ref.u, source.chromaOrigin, source.chromaStride, source.width / 2,
                    source.height / 2, i, 1);
            var cr = estimate(source.v, ref.v, source.chromaOrigin, source.chromaStride, source.width / 2,
                    source.height / 2, i, 2);
            flags[i][1] = cb || cr;
            if (flags[i][1]) {
                if (!cb) {
                    weights[i][1] = UNIT;
                    offsets[i][1] = 0;
                }
                if (!cr) {
                    weights[i][2] = UNIT;
                    offsets[i][2] = 0;
                }
            }
            if (luma) {
                buildShadow(i, ref);
            }
        }
    }

    /**
     * Estimates the explicit weight and offset of one component of one reference, storing them.
     *
     * @param source the source plane
     * @param ref the reference plane
     * @param origin the index of sample {@code (0, 0)} in both planes
     * @param stride the row stride of both planes
     * @param width the plane width
     * @param height the plane height
     * @param index the reference index
     * @param component the component, 0 luma, 1 Cb, 2 Cr
     * @return whether weighting the component predicts the picture better
     */
    private boolean estimate(byte[] source, byte[] ref, int origin, int stride, int width, int height, int index,
                             int component) {
        long sumSource = 0;
        long squaresSource = 0;
        long sumRef = 0;
        long squaresRef = 0;
        long samples = 0;
        for (var y = 0; y < height; y += STEP) {
            var row = origin + y * stride;
            for (var x = 0; x < width; x += STEP) {
                var s = source[row + x] & 0xFF;
                var r = ref[row + x] & 0xFF;
                sumSource += s;
                squaresSource += (long) s * s;
                sumRef += r;
                squaresRef += (long) r * r;
                samples++;
            }
        }
        var meanSource = (double) sumSource / samples;
        var meanRef = (double) sumRef / samples;
        var deviationSource = Math.sqrt(Math.max(0, (double) squaresSource / samples - meanSource * meanSource));
        var deviationRef = Math.sqrt(Math.max(0, (double) squaresRef / samples - meanRef * meanRef));
        var weight = deviationRef < 1 || deviationSource < 1 ? UNIT
                : (int) Math.clamp(Math.round(UNIT * deviationSource / deviationRef), -128, 127);
        var offset = (int) Math.clamp(Math.round(meanSource - (double) weight / UNIT * meanRef), -128, 127);
        weights[index][component] = UNIT;
        offsets[index][component] = 0;
        if (weight == UNIT && offset == 0) {
            return false;
        }
        long plain = 0;
        long weighted = 0;
        for (var y = 0; y < height; y += STEP) {
            var row = origin + y * stride;
            for (var x = 0; x < width; x += STEP) {
                var s = source[row + x] & 0xFF;
                var r = ref[row + x] & 0xFF;
                plain += Math.abs(s - r);
                weighted += Math.abs(s - weigh(r, weight, offset));
            }
        }
        if (20 * weighted >= 19 * plain) {
            return false;
        }
        weights[index][component] = weight;
        offsets[index][component] = offset;
        return true;
    }

    /**
     * Builds the weighted copy of the luma planes of a reference.
     *
     * @param index the reference index
     * @param ref the reference, interpolated
     */
    private void buildShadow(int index, Frame ref) {
        var shadow = shadows[index];
        if (shadow == null || shadow.width != ref.width || shadow.height != ref.height) {
            shadow = new Frame(ref.width, ref.height);
            shadow.allocateHalfPlanes();
            shadows[index] = shadow;
        }
        var weight = weights[index][0];
        var offset = offsets[index][0];
        weighPlane(ref.y, shadow.y, weight, offset);
        weighPlane(ref.halfH, shadow.halfH, weight, offset);
        weighPlane(ref.halfV, shadow.halfV, weight, offset);
        weighPlane(ref.halfC, shadow.halfC, weight, offset);
        System.arraycopy(ref.motion, 0, shadow.motion, 0, ref.motion.length);
    }

    /**
     * Writes the weighted samples of a whole plane.
     *
     * @param from the samples
     * @param to receives the weighted samples
     * @param weight the weight at {@link #DENOM}
     * @param offset the offset added after weighting
     */
    private static void weighPlane(byte[] from, byte[] to, int weight, int offset) {
        for (var i = 0; i < from.length; i++) {
            to[i] = (byte) weigh(from[i] & 0xFF, weight, offset);
        }
    }

    /**
     * Returns an explicitly weighted sample (equation 8-449).
     *
     * @param sample the predicted sample
     * @param weight the weight at {@link #DENOM}
     * @param offset the offset added after weighting
     * @return the weighted sample, clipped to 8 bits
     */
    private static int weigh(int sample, int weight, int offset) {
        return Math.clamp(((sample * weight + (1 << (DENOM - 1))) >> DENOM) + offset, 0, 255);
    }

    /**
     * Sets the implicit weights of a B picture (8.4.2.3.1) and clears the explicit ones.
     *
     * @param poc the picture order count of the picture
     * @param pastPoc the picture order count of its list 0 reference
     * @param futurePoc the picture order count of its list 1 reference
     */
    void implicit(long poc, long pastPoc, long futurePoc) {
        count = 0;
        var tb = (int) Math.clamp(poc - pastPoc, -128, 127);
        var td = (int) Math.clamp(futurePoc - pastPoc, -128, 127);
        implicit0 = 32;
        implicit1 = 32;
        if (td == 0) {
            return;
        }
        var tx = (16384 + Math.abs(td / 2)) / td;
        var scale = Math.clamp((tb * tx + 32) >> 6, -1024, 1023);
        if ((scale >> 2) < -64 || (scale >> 2) > 128) {
            return;
        }
        implicit0 = 64 - (scale >> 2);
        implicit1 = scale >> 2;
    }

    /**
     * Clears every weight, for a picture that predicts unweighted.
     */
    void clear() {
        count = 0;
        implicit0 = 32;
        implicit1 = 32;
    }

    /**
     * Returns whether bi-predicted blocks of the B picture use weights other than the plain average.
     *
     * @return whether the implicit weights differ from 32 and 32
     */
    boolean implicitWeighted() {
        return implicit0 != 32;
    }

    /**
     * Writes the weighted average of two predictions of a B picture's bi-predicted block (equation 8-451 with
     * the implicit weights and offsets of zero).
     *
     * @param a the list 0 prediction
     * @param aOffset the index of its top-left sample
     * @param aStride its row stride
     * @param b the list 1 prediction
     * @param bOffset the index of its top-left sample
     * @param bStride its row stride
     * @param dst receives the prediction
     * @param dstOffset the index of its top-left sample
     * @param dstStride its row stride
     * @param width the block width
     * @param height the block height
     */
    void average(byte[] a, int aOffset, int aStride, byte[] b, int bOffset, int bStride, byte[] dst, int dstOffset,
                 int dstStride, int width, int height) {
        var w0 = implicit0;
        var w1 = implicit1;
        var round = 1 << IMPLICIT_DENOM;
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                var value = ((a[aOffset + y * aStride + x] & 0xFF) * w0 + (b[bOffset + y * bStride + x] & 0xFF) * w1
                        + round) >> (IMPLICIT_DENOM + 1);
                dst[dstOffset + y * dstStride + x] = (byte) Math.clamp(value, 0, 255);
            }
        }
    }

    /**
     * Returns the reference the motion search of a P picture compares the picture with: the weighted copy of a
     * reference whose luma is weighted, the reference itself otherwise.
     *
     * @param refs the references by reference index
     * @param index the reference index
     * @return the frame to search
     */
    Frame searchFrame(Frame[] refs, int index) {
        return index < count && flags[index][0] ? shadows[index] : refs[index];
    }

    /**
     * Weights a block of luma predicted from a reference of the P picture, in place.
     *
     * @param index the reference index
     * @param block the prediction
     * @param offset the index of its top-left sample
     * @param stride its row stride
     * @param width the block width
     * @param height the block height
     */
    void weighLuma(int index, byte[] block, int offset, int stride, int width, int height) {
        if (index < count && flags[index][0]) {
            weighBlock(block, offset, stride, width, height, weights[index][0], offsets[index][0]);
        }
    }

    /**
     * Weights the two chroma blocks predicted from a reference of the P picture, in place.
     *
     * @param index the reference index
     * @param cb the Cb prediction
     * @param cr the Cr prediction
     * @param offset the index of the top-left sample of both
     * @param stride the row stride of both
     * @param width the block width
     * @param height the block height
     */
    void weighChroma(int index, byte[] cb, byte[] cr, int offset, int stride, int width, int height) {
        if (index < count && flags[index][1]) {
            weighBlock(cb, offset, stride, width, height, weights[index][1], offsets[index][1]);
            weighBlock(cr, offset, stride, width, height, weights[index][2], offsets[index][2]);
        }
    }

    /**
     * Weights a block in place.
     *
     * @param block the samples
     * @param offset the index of the top-left sample
     * @param stride the row stride
     * @param width the block width
     * @param height the block height
     * @param weight the weight at {@link #DENOM}
     * @param add the offset
     */
    private static void weighBlock(byte[] block, int offset, int stride, int width, int height, int weight,
                                   int add) {
        for (var y = 0; y < height; y++) {
            var row = offset + y * stride;
            for (var x = 0; x < width; x++) {
                block[row + x] = (byte) weigh(block[row + x] & 0xFF, weight, add);
            }
        }
    }

    /**
     * Writes the {@code pred_weight_table()} of a P slice (7.3.3.2).
     *
     * @param out the slice header writer
     */
    void writeTable(MsbBitWriter out) {
        out.writeUe(DENOM);
        out.writeUe(DENOM);
        for (var i = 0; i < count; i++) {
            out.writeBit(flags[i][0] ? 1 : 0);
            if (flags[i][0]) {
                out.writeSe(weights[i][0]);
                out.writeSe(offsets[i][0]);
            }
            out.writeBit(flags[i][1] ? 1 : 0);
            if (flags[i][1]) {
                for (var c = 1; c <= 2; c++) {
                    out.writeSe(weights[i][c]);
                    out.writeSe(offsets[i][c]);
                }
            }
        }
    }

    /**
     * Returns whether any component of any reference of the P picture is weighted.
     *
     * @return whether the picture uses explicit weights
     */
    boolean explicitWeighted() {
        for (var i = 0; i < count; i++) {
            if (flags[i][0] || flags[i][1]) {
                return true;
            }
        }
        return false;
    }
}
