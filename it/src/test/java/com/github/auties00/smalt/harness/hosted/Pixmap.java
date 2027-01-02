package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.ops.ImageOps;

import java.util.Optional;

/**
 * A picture as red, green, blue and alpha.
 *
 * @param width the width
 * @param height the height
 * @param deepest the value of full brightness
 * @param samples the samples, pixel by pixel
 */
record Pixmap(int width, int height, int deepest, int[] samples) {
    /** Turns a picture into pixels at its own depth. */
    static Pixmap of(Picture picture) throws Exception {
        if (picture.bitDepth() <= 8) {
            var rgba = ImageOps.toRgba(picture);
            var samples = new int[4 * rgba.width() * rgba.height()];
            for (var row = 0; row < rgba.height(); row++) {
                for (var at = 0; at < 4 * rgba.width(); at++) {
                    samples[4 * row * rgba.width() + at] = rgba.pixels()[row * rgba.stride() + at] & 0xFF;
                }
            }
            return new Pixmap(rgba.width(), rgba.height(), 255, samples);
        }
        var rgba = ImageOps.toRgba16(picture);
        var samples = new int[4 * rgba.width() * rgba.height()];
        for (var row = 0; row < rgba.height(); row++) {
            for (var at = 0; at < 4 * rgba.width(); at++) {
                samples[4 * row * rgba.width() + at] = rgba.pixels()[row * rgba.stride() + at] & 0xFFFF;
            }
        }
        return new Pixmap(rgba.width(), rgba.height(), (1 << rgba.bitDepth()) - 1, samples);
    }

    /**
     * Reads raw pixels.
     *
     * @param width the width
     * @param bytes four samples a pixel, of one byte or of two with the low one first
     * @param from the first byte
     * @param pixels the number of pixels
     * @param deep whether a sample has two bytes
     */
    static Pixmap raw(int width, byte[] bytes, int from, int pixels, boolean deep) {
        var samples = new int[4 * pixels];
        for (var at = 0; at < samples.length; at++) {
            samples[at] = deep ? bytes[from + 2 * at] & 0xFF | (bytes[from + 2 * at + 1] & 0xFF) << 8 : bytes[from + at] & 0xFF;
        }
        return new Pixmap(width, pixels / width, deep ? 65535 : 255, samples);
    }

    /** {@return the root of the mean square error of the colors, or infinity for another size} */
    double distance(Pixmap other) {
        if (width != other.width || height != other.height) {
            return Double.POSITIVE_INFINITY;
        }
        var squared = 0.0;
        for (var at = 0; at < samples.length; at++) {
            if (at % 4 != 3) {
                var difference = (double) samples[at] / deepest - (double) other.samples[at] / other.deepest;
                squared += difference * difference;
            }
        }
        return Math.sqrt(squared / samples.length);
    }

    /** {@return the most that a color is brighter or darker than in another picture of the size, over all pixels, in parts of 255} */
    double bias(Pixmap other) {
        var sums = new double[4];
        for (var at = 0; at < samples.length; at++) {
            sums[at % 4] += samples[at | 3] == 0 ? 0 : (double) samples[at] / deepest - (double) other.samples[at] / other.deepest;
        }
        return 4 * 255.0 / samples.length * Math.max(Math.abs(sums[0]), Math.max(Math.abs(sums[1]), Math.max(Math.abs(sums[2]), Math
                .abs(sums[3]))));
    }

    /** {@return the mean error of each channel against another picture of the size, with its sign, in parts of 255} */
    String error(Pixmap other) {
        if (width != other.width || height != other.height) {
            return "another size";
        }
        var sums = new double[4];
        for (var at = 0; at < samples.length; at++) {
            sums[at % 4] += (double) samples[at] / deepest - (double) other.samples[at] / other.deepest;
        }
        return "%.4f %.4f %.4f %.4f".formatted(255 * sums[0] * 4 / samples.length, 255 * sums[1] * 4 / samples.length, 255 * sums[2]
                * 4 / samples.length, 255 * sums[3] * 4 / samples.length);
    }

    /**
     * Compares with the pixels of another decoder.
     *
     * @param other its pixels
     * @param peak how far any sample may be off, in parts of full brightness
     * @param mean how far they may be off in the root of the mean square
     * @return what is wrong, or empty
     */
    Optional<String> wrong(Pixmap other, double peak, double mean) {
        if (width != other.width || height != other.height) {
            return Optional.of(width + "x" + height + ", not " + other.width + "x" + other.height);
        }
        var worst = 0.0;
        var where = 0;
        var squared = 0.0;
        for (var at = 0; at < samples.length; at++) {
            // what a transparent pixel hides is nobody's concern
            if (at % 4 == 3 || other.samples[at | 3] != 0 || samples[at | 3] != 0) {
                var difference = Math.abs((double) samples[at] / deepest - (double) other.samples[at] / other.deepest);
                squared += difference * difference;
                if (difference > worst) {
                    worst = difference;
                    where = at;
                }
            }
        }
        var root = Math.sqrt(squared / samples.length);
        // two depths of one value differ by their rounding
        var rounding = deepest == 255 && other.deepest == 255 ? 1e-9 : 1.01 / Math.max(deepest, other.deepest) + 1e-9;
        return worst <= peak + rounding && root <= mean + rounding ? Optional.empty() : Optional.of("off by up to " + 255 * worst
                + " of 255 at " + where / 4 % width + "," + where / 4 / width + " channel " + where % 4 + ", " + 255 * root
                + " in the mean");
    }
}
