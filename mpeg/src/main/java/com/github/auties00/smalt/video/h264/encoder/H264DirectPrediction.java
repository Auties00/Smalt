package com.github.auties00.smalt.video.h264.encoder;

/**
 * Enumerates the ways the direct and skipped macroblocks of B pictures derive their motion, which they do not
 * code ({@code direct_spatial_mv_pred_flag}, ITU-T H.264 8.4.1.2).
 */
public enum H264DirectPrediction {
    /**
     * Spatial direct prediction (8.4.1.2.2): the motion is predicted from the neighboring macroblocks of the
     * same picture, with the vectors of an area that does not move in the co-located picture set to zero.
     */
    SPATIAL,

    /**
     * Temporal direct prediction (8.4.1.2.3): the motion is the vector of the co-located block of the first
     * list 1 reference picture, scaled by the distances in display order between the picture, its list 0
     * reference and that co-located picture, which suits steady motion such as a pan.
     */
    TEMPORAL
}
