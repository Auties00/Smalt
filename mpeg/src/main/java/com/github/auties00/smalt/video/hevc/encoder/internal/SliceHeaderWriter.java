package com.github.auties00.smalt.video.hevc.encoder.internal;

import com.github.auties00.smalt.internal.bits.MsbBitWriter;
import com.github.auties00.smalt.video.hevc.internal.HevcNal;
import com.github.auties00.smalt.video.hevc.internal.HevcSliceHeader;

/**
 * Writes the slice segment header (ITU-T H.265 7.3.6.1) of an independent slice segment of a picture, with the
 * parameter sets of {@link ParameterSets}.
 *
 * <p>The header carries the short-term reference picture set explicitly ({@code short_term_ref_pic_set_sps_flag}
 * 0), the weights of explicit weighted prediction ({@code pred_weight_table()}, 7.3.6.3) when the picture
 * parameter set enables it, and the entry points of the substreams of the slice data: its rows of coding tree
 * blocks, or its tiles.
 */
final class SliceHeaderWriter {
    /**
     * Prevents instantiation.
     */
    private SliceHeaderWriter() {
        throw new AssertionError();
    }

    /**
     * Writes a slice segment header, ending with its {@code byte_alignment()}.
     *
     * @param s the settings
     * @param p the picture's slice parameters
     * @param substreamSizes the escaped size of each substream of the slice data, in order, or {@code null} to
     * write no entry point
     * @return the header bytes
     */
    static byte[] write(EncoderSettings s, SliceParams p, int[] substreamSizes) {
        var w = new MsbBitWriter(64);
        w.writeBit(p.address == 0 ? 1 : 0);
        if (HevcNal.isIrap(p.nalType)) {
            w.writeBit(0);
        }
        w.writeUe(0);
        if (p.address != 0) {
            // slice_segment_address, Ceil(Log2(PicSizeInCtbsY)) bits
            var ctbs = s.widthInCtbs * s.heightInCtbs;
            w.write(p.address, 32 - Integer.numberOfLeadingZeros(ctbs - 1));
        }
        w.writeUe(p.sliceType);
        var idr = p.nalType == HevcNal.IDR_W_RADL || p.nalType == HevcNal.IDR_N_LP;
        if (!idr) {
            w.write(p.poc & ((1 << ParameterSets.LOG2_MAX_POC_LSB) - 1), ParameterSets.LOG2_MAX_POC_LSB);
            w.writeBit(0);
            w.writeUe(p.negativeCount);
            w.writeUe(p.positiveCount);
            var previous = 0;
            for (var i = 0; i < p.negativeCount; i++) {
                w.writeUe(p.negativeDelta[i] - previous - 1);
                w.writeBit(p.negativeUsed[i] ? 1 : 0);
                previous = p.negativeDelta[i];
            }
            previous = 0;
            for (var i = 0; i < p.positiveCount; i++) {
                w.writeUe(p.positiveDelta[i] - previous - 1);
                w.writeBit(p.positiveUsed[i] ? 1 : 0);
                previous = p.positiveDelta[i];
            }
            if (!s.stillPicture) {
                w.writeBit(p.temporalMvp ? 1 : 0);
            }
        }
        if (p.saoEnabled) {
            w.writeBit(p.saoLuma ? 1 : 0);
            if (s.chromaFormatIdc != 0) {
                w.writeBit(p.saoChroma ? 1 : 0);
            }
        }
        if (p.sliceType != HevcSliceHeader.I) {
            var b = p.sliceType == HevcSliceHeader.B;
            var override = p.numRefIdx[0] != 1 || (b && p.numRefIdx[1] != 1);
            w.writeBit(override ? 1 : 0);
            if (override) {
                w.writeUe(p.numRefIdx[0] - 1);
                if (b) {
                    w.writeUe(p.numRefIdx[1] - 1);
                }
            }
            if (b) {
                w.writeBit(0);
            }
            if (p.temporalMvp) {
                if (b) {
                    w.writeBit(p.collocatedFromL0 ? 1 : 0);
                }
                var list = p.collocatedFromL0 ? 0 : 1;
                if (p.numRefIdx[list] > 1) {
                    w.writeUe(p.collocatedRefIdx);
                }
            }
            if (s.weighted) {
                predWeightTable(w, s, p, b ? 2 : 1);
            }
            w.writeUe(5 - p.maxNumMergeCand);
        }
        w.writeSe(p.sliceQp - 26);
        // slice_loop_filter_across_slices_enabled_flag, present while the deblocking filter is on
        if (ParameterSets.loopFilterAcrossSlices(s) && !s.lossless) {
            w.writeBit(p.loopFilterAcrossSlices ? 1 : 0);
        }
        if (substreamSizes == null) {
            w.writeUe(0);
        } else {
            var count = substreamSizes.length - 1;
            w.writeUe(count);
            if (count > 0) {
                var largest = 1;
                for (var i = 0; i < count; i++) {
                    largest = Math.max(largest, substreamSizes[i]);
                }
                var bits = 32 - Integer.numberOfLeadingZeros(largest - 1);
                bits = Math.max(bits, 1);
                w.writeUe(bits - 1);
                for (var i = 0; i < count; i++) {
                    w.write(substreamSizes[i] - 1, bits);
                }
            }
        }
        w.writeBit(1);
        w.alignWithZeros();
        return w.toByteArray();
    }

    /**
     * Writes {@code pred_weight_table()} (7.3.6.3): the denominators, then for each list the flags of the
     * references whose weights differ from the default and their weights and offsets, the chroma offsets as the
     * differences {@code delta_chroma_offset_lX} of equation 7-56.
     *
     * @param w the destination
     * @param s the settings
     * @param p the slice parameters
     * @param lists the number of reference picture lists of the slice
     */
    private static void predWeightTable(MsbBitWriter w, EncoderSettings s, SliceParams p, int lists) {
        var chroma = s.chromaFormatIdc != 0;
        w.writeUe(p.lumaLog2WeightDenom);
        if (chroma) {
            w.writeSe(p.chromaLog2WeightDenom - p.lumaLog2WeightDenom);
        }
        for (var list = 0; list < lists; list++) {
            var count = p.numRefIdx[list];
            for (var i = 0; i < count; i++) {
                w.writeBit(p.weighted(list, i, 0) ? 1 : 0);
            }
            if (chroma) {
                for (var i = 0; i < count; i++) {
                    w.writeBit(p.weighted(list, i, 1) || p.weighted(list, i, 2) ? 1 : 0);
                }
            }
            for (var i = 0; i < count; i++) {
                if (p.weighted(list, i, 0)) {
                    w.writeSe(p.weights[list][i][0] - (1 << p.lumaLog2WeightDenom));
                    w.writeSe(p.offsets[list][i][0]);
                }
                if (chroma && (p.weighted(list, i, 1) || p.weighted(list, i, 2))) {
                    var denominator = 1 << p.chromaLog2WeightDenom;
                    for (var c = 1; c <= 2; c++) {
                        var weight = p.weights[list][i][c];
                        w.writeSe(weight - denominator);
                        // ChromaOffsetLX = Clip3(-128, 127, 128 - ((128 * weight) >> denominator) + delta)
                        w.writeSe(p.offsets[list][i][c] - (128 - ((128 * weight) >> p.chromaLog2WeightDenom)));
                    }
                }
            }
        }
    }

    /**
     * The values of the slice segment header of a picture.
     *
     * <p>Instances are mutable and not thread-safe.
     */
    static final class SliceParams {
        /**
         * The NAL unit type.
         */
        int nalType;

        /**
         * {@code slice_type}: {@link HevcSliceHeader#B}, {@link HevcSliceHeader#P} or {@link HevcSliceHeader#I}.
         */
        int sliceType;

        /**
         * {@code PicOrderCntVal}.
         */
        int poc;

        /**
         * {@code NumNegativePics}.
         */
        int negativeCount;

        /**
         * The picture order count differences of the earlier pictures, current minus reference, increasing.
         */
        final int[] negativeDelta = new int[16];

        /**
         * {@code UsedByCurrPicS0}.
         */
        final boolean[] negativeUsed = new boolean[16];

        /**
         * {@code NumPositivePics}.
         */
        int positiveCount;

        /**
         * The picture order count differences of the later pictures, reference minus current, increasing.
         */
        final int[] positiveDelta = new int[16];

        /**
         * {@code UsedByCurrPicS1}.
         */
        final boolean[] positiveUsed = new boolean[16];

        /**
         * {@code slice_temporal_mvp_enabled_flag}.
         */
        boolean temporalMvp;

        /**
         * {@code sample_adaptive_offset_enabled_flag} of the sequence parameter set.
         */
        boolean saoEnabled;

        /**
         * {@code slice_sao_luma_flag}.
         */
        boolean saoLuma;

        /**
         * {@code slice_sao_chroma_flag}.
         */
        boolean saoChroma;

        /**
         * {@code num_ref_idx_l0_active_minus1 + 1} and {@code num_ref_idx_l1_active_minus1 + 1}.
         */
        final int[] numRefIdx = new int[2];

        /**
         * {@code collocated_from_l0_flag}.
         */
        boolean collocatedFromL0 = true;

        /**
         * {@code collocated_ref_idx}.
         */
        int collocatedRefIdx;

        /**
         * {@code MaxNumMergeCand}.
         */
        int maxNumMergeCand = 5;

        /**
         * {@code SliceQpY}.
         */
        int sliceQp = 26;

        /**
         * {@code slice_segment_address}, the raster address of the slice's first coding tree block; 0 for the first
         * slice of the picture.
         */
        int address;

        /**
         * {@code slice_loop_filter_across_slices_enabled_flag}.
         */
        boolean loopFilterAcrossSlices = true;

        /**
         * {@code luma_log2_weight_denom}.
         */
        int lumaLog2WeightDenom;

        /**
         * {@code ChromaLog2WeightDenom}.
         */
        int chromaLog2WeightDenom;

        /**
         * The weights of explicit weighted prediction, indexed {@code [list][refIdx][cIdx]}: {@code LumaWeightLX} and
         * {@code ChromaWeightLX}.
         */
        final int[][][] weights = new int[2][16][3];

        /**
         * The offsets of explicit weighted prediction in units of 8-bit samples, indexed as {@link #weights}:
         * {@code luma_offset_lX} and {@code ChromaOffsetLX}.
         */
        final int[][][] offsets = new int[2][16][3];

        /**
         * Returns whether a component of a reference has a weight or offset other than the default.
         *
         * @param list the reference picture list
         * @param refIdx the reference index
         * @param cIdx the component
         * @return {@code true} when its flag is set
         */
        boolean weighted(int list, int refIdx, int cIdx) {
            var denominator = 1 << (cIdx == 0 ? lumaLog2WeightDenom : chromaLog2WeightDenom);
            return weights[list][refIdx][cIdx] != denominator || offsets[list][refIdx][cIdx] != 0;
        }

        /**
         * Constructs empty parameters.
         */
        SliceParams() {
        }
    }
}
