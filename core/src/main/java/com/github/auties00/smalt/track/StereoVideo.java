package com.github.auties00.smalt.track;

import java.util.Objects;

/**
 * Describes the eye views and the camera geometry of a stereoscopic or immersive video track, as
 * Apple's video extended usage box ({@code vexu}) and horizontal field of view box ({@code hfov}) of a
 * QuickTime or MP4 visual sample entry declare them ("ISO Base Media File Format and Apple HEVC
 * Stereo Video", the {@code eyes} box and its {@code stri}, {@code hero}, {@code cams}/{@code blin}
 * and {@code cmfy}/{@code dadj} children).
 *
 * <p>The views are typically the layers of an MV-HEVC stream; how frame-packed views are laid out is
 * the {@link VideoTrack#stereoMode() stereo mode}, and the projection of an immersive picture its
 * {@link VideoTrack#spherical() spherical projection}.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param leftEye whether the track carries a view for the left eye
 * @param rightEye whether the track carries a view for the right eye
 * @param additionalViews whether the track carries views beyond the two eyes
 * @param viewsReversed whether the left and right views are swapped from their usual order
 * @param heroEye the eye whose view is shown when only one is
 * @param baseline the distance between the centers of the two cameras' lenses in micrometers, or {@code 0} when
 * undeclared
 * @param disparityAdjustment the horizontal disparity adjustment, in ten-thousandths of the picture width
 * (between {@code -10000} and {@code 10000}), or {@code 0} when undeclared
 * @param horizontalFieldOfView the horizontal field of view in thousandths of a degree, or {@code 0} when
 * undeclared
 */
public record StereoVideo(boolean leftEye, boolean rightEye, boolean additionalViews, boolean viewsReversed,
                          Eye heroEye, long baseline, int disparityAdjustment, long horizontalFieldOfView) {
    /**
     * Enumerates the eyes a view can be the hero (primary) view of.
     */
    public enum Eye {
        /**
         * No view is the hero view.
         */
        NONE,

        /**
         * The left eye's view.
         */
        LEFT,

        /**
         * The right eye's view.
         */
        RIGHT
    }

    /**
     * Validates the description.
     *
     * @throws NullPointerException if {@code heroEye} is {@code null}
     * @throws IllegalArgumentException if the baseline or the field of view is negative or does not fit an
     * unsigned 32-bit field, or the disparity adjustment is outside {@code [-10000, 10000]}
     */
    public StereoVideo {
        Objects.requireNonNull(heroEye, "heroEye");
        if (baseline < 0 || baseline > 0xFFFFFFFFL) {
            throw new IllegalArgumentException("invalid baseline " + baseline);
        }
        if (horizontalFieldOfView < 0 || horizontalFieldOfView > 0xFFFFFFFFL) {
            throw new IllegalArgumentException("invalid horizontal field of view " + horizontalFieldOfView);
        }
        if (disparityAdjustment < -10000 || disparityAdjustment > 10000) {
            throw new IllegalArgumentException("invalid disparity adjustment " + disparityAdjustment);
        }
    }

    /**
     * Returns a description of a track that carries both eye views and declares nothing else.
     *
     * @param heroEye the eye whose view is shown when only one is
     * @return the description
     */
    public static StereoVideo stereo(Eye heroEye) {
        return new StereoVideo(true, true, false, false, heroEye, 0, 0, 0);
    }
}
