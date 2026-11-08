/* Ports libjxl 0.11.2 (lib/jxl/enc_frame.cc: SetProgressiveMode; enc_progressive_split.h: InitPasses). Copyright
   the JPEG XL Project Authors; BSD 3-Clause License. Modified for Smalt. */
package com.github.auties00.smalt.image.jxl.internal.encode;

/**
 * Describes the passes of a frame (ISO/IEC 18181-1 C.2, {@code Passes}): how many there are, the coefficient
 * shift of each, and after which pass a decoder may show the frame downsampled by a factor.
 *
 * @param count the number of passes, from 1 to 11
 * @param shift the coefficient shift of each pass but the last
 * @param downsample the downsampling factors, decreasing powers of two from 8 to 2
 * @param lastPass the last pass of each downsampling factor, increasing
 */
record FramePasses(int count, int[] shift, int[] downsample, int[] lastPass) {
    /**
     * The corner of each varblock, in coefficients per block, the VarDCT coefficients of each pass of
     * {@link #PROGRESSIVE} lie in (libjxl's {@code progressive_passes_dc_vlf_lf_full_ac}).
     */
    static final int[] PROGRESSIVE_REGIONS = {2, 3, 8};

    /**
     * A single pass.
     */
    static final FramePasses SINGLE = new FramePasses(1, new int[0], new int[0], new int[0]);

    /**
     * The progressive passes of libjxl's {@code cjxl -p}: three passes, complete for a 4 times downsampled view
     * after the first and a 2 times one after the second.
     */
    static final FramePasses PROGRESSIVE = new FramePasses(3, new int[]{0, 0}, new int[]{4, 2}, new int[]{0, 1});

    /**
     * Returns the pass that codes the modular channels of a shift, as the decoder assigns them: the pass after
     * which the frame is complete at the downsampling the shift allows.
     *
     * @param minShift the smaller of the channel's two shifts, below 3
     * @return the pass index
     */
    int passOf(int minShift) {
        var maxShift = 3;
        for (var i = 0; i < downsample.length; i++) {
            var low = Integer.numberOfTrailingZeros(downsample[i]);
            if (minShift >= low && minShift < maxShift) {
                return lastPass[i];
            }
            maxShift = low;
        }
        return count - 1;
    }

    /**
     * Writes these passes to the fields of a frame header.
     *
     * @param frame the frame fields
     */
    void apply(HeaderWriter.Frame frame) {
        frame.numPasses = count;
        frame.passShift = shift.clone();
        frame.downsample = downsample.clone();
        frame.lastPass = lastPass.clone();
    }
}
