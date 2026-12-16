package com.github.auties00.smalt.audio.voice.internal.aec3;

import com.github.auties00.smalt.internal.simd.Simd;

/**
 * Selects the kernel implementations of AEC3.
 *
 * <p>The scalar kernels are always available and reproduce the reference bit for bit. The
 * Vector API kernels are used only when {@link Simd#ENABLED} is {@code true} and the caller asks
 * for them; this class never links the vector classes otherwise. A caller that asks for them on a
 * platform without the Vector API gets the matched filter's scalar twin, which sums in the vector
 * kernels' order, so the output does not depend on the platform.
 */
final class Aec3Kernels {
    /**
     * The shared scalar matched filter kernel.
     */
    private static final MatchedFilterKernel SCALAR_MATCHED_FILTER = new ScalarMatchedFilterKernel();

    /**
     * The shared scalar twin of the vector matched filter kernels.
     */
    private static final MatchedFilterKernel LANE_MATCHED_FILTER = new LaneMatchedFilterKernel();

    /**
     * The shared scalar adaptive filter kernel.
     */
    private static final AdaptiveFilterKernel SCALAR_ADAPTIVE_FILTER = new ScalarAdaptiveFilterKernel();

    /**
     * Prevents instantiation.
     */
    private Aec3Kernels() {
        throw new AssertionError();
    }

    /**
     * Returns the matched filter kernel.
     *
     * @param vectorize whether the summation order of the Vector API kernel is wanted
     * @return the reference kernel when not wanted; otherwise the vector kernel when available, else its scalar twin,
     * whose results are the same
     */
    static MatchedFilterKernel matchedFilter(boolean vectorize) {
        if (!vectorize) {
            return SCALAR_MATCHED_FILTER;
        }
        return Simd.ENABLED ? VectorAec3Kernels.matchedFilter() : LANE_MATCHED_FILTER;
    }

    /**
     * Returns the adaptive filter kernel.
     *
     * @param vectorize whether the Vector API kernel is wanted
     * @return the vector kernel when wanted and available, otherwise the scalar one
     */
    static AdaptiveFilterKernel adaptiveFilter(boolean vectorize) {
        if (!vectorize || !Simd.ENABLED) {
            return SCALAR_ADAPTIVE_FILTER;
        }
        return VectorAec3Kernels.adaptiveFilter();
    }
}
