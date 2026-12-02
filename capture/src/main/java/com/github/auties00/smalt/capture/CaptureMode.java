package com.github.auties00.smalt.capture;

import com.github.auties00.smalt.track.Rational;

import java.util.Objects;

/**
 * A resolution, frame rate and pixel format a camera can capture at.
 *
 * <p>The modes a camera lists ({@link CaptureDevice.Camera#modes()}) name their {@link CameraPixelFormat},
 * one mode per format family the camera offers at a size and rate; only a format macOS reports outside the
 * families is listed with a {@code null} format. A requested
 * mode may leave the format {@code null}: the session then picks the family cheapest to convert at that
 * size and rate, never {@link CameraPixelFormat#H264} or
 * {@link CameraPixelFormat#HEVC} for a picture session. Whatever the format, a picture session delivers
 * planar 4:2:0 pictures. Instances are immutable and thread-safe.
 *
 * @param width the width in pixels, positive
 * @param height the height in pixels, positive
 * @param frameRate the frames per second, positive
 * @param format the pixel format family the camera sends, or {@code null} to leave the choice to the session
 */
public record CaptureMode(int width, int height, Rational frameRate, CameraPixelFormat format) {
    /**
     * Validates the mode.
     *
     * @throws IllegalArgumentException if a dimension or the frame rate is not positive
     */
    public CaptureMode {
        Objects.requireNonNull(frameRate, "frameRate");
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("invalid capture size " + width + "x" + height);
        }
        if (frameRate.numerator() <= 0 || frameRate.denominator() <= 0) {
            throw new IllegalArgumentException("invalid frame rate " + frameRate);
        }
    }

    /**
     * Creates a mode that leaves the pixel format to the session.
     *
     * @param width the width in pixels, positive
     * @param height the height in pixels, positive
     * @param frameRate the frames per second, positive
     * @throws IllegalArgumentException if a dimension or the frame rate is not positive
     */
    public CaptureMode(int width, int height, Rational frameRate) {
        this(width, height, frameRate, null);
    }

    /**
     * Returns a mode with an integer frame rate that leaves the pixel format to the session.
     *
     * @param width the width in pixels, positive
     * @param height the height in pixels, positive
     * @param fps the frames per second, positive
     * @return the mode
     * @throws IllegalArgumentException if a value is not positive
     */
    public static CaptureMode of(int width, int height, int fps) {
        return new CaptureMode(width, height, new Rational(fps, 1));
    }

    /**
     * Returns a mode with an integer frame rate and a pixel format.
     *
     * @param width the width in pixels, positive
     * @param height the height in pixels, positive
     * @param fps the frames per second, positive
     * @param format the pixel format family, or {@code null} to leave the choice to the session
     * @return the mode
     * @throws IllegalArgumentException if a value is not positive
     */
    public static CaptureMode of(int width, int height, int fps, CameraPixelFormat format) {
        return new CaptureMode(width, height, new Rational(fps, 1), format);
    }

    /**
     * Returns this mode with another pixel format.
     *
     * @param format the pixel format family, or {@code null} to leave the choice to the session
     * @return the mode
     */
    public CaptureMode withFormat(CameraPixelFormat format) {
        return new CaptureMode(width, height, frameRate, format);
    }

    /**
     * Returns whether this mode, as a request, is served by a mode a camera lists: the sizes are equal, the
     * frame rates equal as fractions, and this mode's format is {@code null} or equal to the other's.
     *
     * @param offered a mode the camera lists
     * @return whether a session opened with this mode may capture in {@code offered}
     */
    public boolean matches(CaptureMode offered) {
        Objects.requireNonNull(offered, "offered");
        return width == offered.width && height == offered.height
                && frameRate.reduce().equals(offered.frameRate.reduce())
                && (format == null || format == offered.format);
    }
}
