package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.ops.ImageOps;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * A picture as plain samples: red, green, blue and alpha of 16 bits, row after row.
 *
 * @param width the width
 * @param height the height
 * @param values the samples, from 0 to 65535
 */
public record Samples16(int width, int height, int[] values) {
    public static final List<String> CHANNELS = List.of("red", "green", "blue", "alpha");

    /** What a picture shows: each is hard for another part of an encoder. */
    public static final List<String> CONTENTS = List.of("waves", "noise", "few-colors", "ramp", "letters", "clouds");

    /** How its alpha is: none, every value there is, or nothing but clear and solid. */
    public static final List<String> ALPHAS = List.of("solid", "ramp", "holes");

    /**
     * Makes a picture of a content: no channel is like another, and none is like itself when it is moved or turned.
     *
     * @param bits 8 for values that 8 bits hold, 16 for values that need every bit
     * @param seed a number that makes another picture of the same kind
     */
    public static Samples16 of(String content, String alpha, int width, int height, int bits, int seed) {
        var random = new Random(31L * content.hashCode() + seed);
        var colors = random.ints(4 * 13, 0, 65536).toArray();
        var values = new int[width * height * 4];
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                var at = (y * width + x) * 4;
                for (var channel = 0; channel < 3; channel++) {
                    values[at + channel] = switch (content) {
                        // eleven to seventeen pixels to a wave, so that even a strong quantizer keeps it
                        case "waves" -> (int) (32768 + 14000 * Math.sin((x + seed * 3) * (0.37 + 0.06 * channel))
                                + 12000 * Math.sin((y + seed) * (0.55 - 0.07 * channel)));
                        case "noise" -> random.nextInt(65536);
                        case "few-colors" -> colors[(x / 5 + y / 3 * 7 + seed) % 13 * 4 + channel];
                        case "ramp" -> channel == 0 ? x * 65535 / (width - 1) : channel == 1 ? y * 65535 / (height - 1)
                                : (x * 3 + y * 5 + seed * 40) * 97 % 65536;
                        case "letters" -> ((x * x + 3 * y * y + x * y + seed) / 23 + channel) % 3 == 0 ? 2000 + 9000
                                * channel : 64000 - 7000 * channel;
                        // a photograph: wide slopes that bend, with a little grain
                        case "clouds" -> Math.clamp((int) (32768 + 15000 * Math.sin((x * (2 + channel) + y * 3 + seed * 5) * 0.021)
                                * Math.cos((y * 4 - x) * 0.017 + channel) + 9000 * Math.sin(x * y * 0.0019 + seed)) + random.nextInt(900), 0, 65535);
                        default -> throw new IllegalArgumentException(content);
                    };
                }
                values[at + 3] = switch (alpha) {
                    case "solid" -> 65535;
                    case "ramp" -> (x * 521 + y * 1999 + seed * 77) % 65536;
                    case "holes" -> (x / 3 + y / 4 + seed) % 3 == 0 ? 0 : 65535;
                    default -> throw new IllegalArgumentException(alpha);
                };
            }
        }
        if (bits == 8) {
            for (var at = 0; at < values.length; at++) {
                values[at] = (values[at] >> 8) * 257;
            }
        }
        return new Samples16(width, height, values);
    }

    /** {@return the samples of a picture, of 8 bits widened as every format defines it: 255 is 65535} */
    public static Samples16 of(Picture picture) throws MediaException, InterruptedException {
        var width = picture.width();
        var height = picture.height();
        var values = new int[width * height * 4];
        if (picture.bitDepth() <= 8) {
            var rgba = ImageOps.toRgba(picture);
            for (var y = 0; y < height; y++) {
                for (var x = 0; x < width * 4; x++) {
                    values[y * width * 4 + x] = (rgba.pixels()[y * rgba.stride() + x] & 0xFF) * 257;
                }
            }
        } else {
            var rgba = ImageOps.toRgba16(picture);
            for (var y = 0; y < height; y++) {
                for (var x = 0; x < width * 4; x++) {
                    values[y * width * 4 + x] = rgba.pixels()[y * rgba.stride() + x] & 0xFFFF;
                }
            }
        }
        return new Samples16(width, height, values);
    }

    /** {@return the pictures whose samples ffmpeg wrote one after the other, little end first} */
    public static List<Samples16> of(byte[] bytes, int width, int height) {
        var size = width * height * 8;
        if (bytes.length == 0 || bytes.length % size != 0) {
            throw new IllegalStateException(bytes.length + " bytes are no whole pictures of " + width + "x" + height);
        }
        var pictures = new ArrayList<Samples16>();
        for (var from = 0; from < bytes.length; from += size) {
            var values = new int[width * height * 4];
            for (var at = 0; at < values.length; at++) {
                values[at] = bytes[from + 2 * at] & 0xFF | (bytes[from + 2 * at + 1] & 0xFF) << 8;
            }
            pictures.add(new Samples16(width, height, values));
        }
        return pictures;
    }

    public boolean solid() {
        for (var at = 3; at < values.length; at += 4) {
            if (values[at] != 65535) {
                return false;
            }
        }
        return true;
    }

    /** {@return the picture in Smalt's form, with rows longer than the picture, which an encoder has to skip} */
    public Picture picture(int bits) {
        var stride = width * 4 + 12;
        if (bits == 8) {
            var pixels = new byte[stride * height];
            java.util.Arrays.fill(pixels, (byte) 0x5A);
            for (var at = 0; at < values.length; at++) {
                pixels[at / (width * 4) * stride + at % (width * 4)] = (byte) (values[at] >> 8);
            }
            return RgbaPicture.of(width, height, stride, pixels, !solid());
        }
        var pixels = new short[stride * height];
        java.util.Arrays.fill(pixels, (short) 0x5A5A);
        for (var at = 0; at < values.length; at++) {
            pixels[at / (width * 4) * stride + at % (width * 4)] = (short) values[at];
        }
        return Rgba16Picture.of(width, height, stride, pixels, !solid());
    }

    /** {@return the samples as ffmpeg reads them} */
    public byte[] bytes() {
        var bytes = new byte[values.length * 2];
        for (var at = 0; at < values.length; at++) {
            bytes[2 * at] = (byte) values[at];
            bytes[2 * at + 1] = (byte) (values[at] >> 8);
        }
        return bytes;
    }

    /**
     * Returns where two pictures differ by more than a step, or {@code null}. What a clear pixel hides is not compared.
     *
     * @param step the largest difference allowed
     */
    public String differs(Samples16 other, int step) {
        if (width != other.width || height != other.height) {
            return width + "x" + height + " against " + other.width + "x" + other.height;
        }
        var count = 0;
        String first = null;
        for (var at = 0; at < values.length; at++) {
            var hidden = at % 4 != 3 && values[at | 3] == 0 && other.values[at | 3] == 0;
            if (!hidden && Math.abs(values[at] - other.values[at]) > step) {
                count++;
                if (first == null) {
                    first = CHANNELS.get(at % 4) + " at " + at / 4 % width + "," + at / 4 / width + ": " + values[at]
                            + " against " + other.values[at];
                }
            }
        }
        return count == 0 ? null : count + " samples, first " + first;
    }

    /** {@return how far a channel is from another one, moved by some pixels: the mean of the squares, where both show} */
    public double error(int channel, Samples16 other, int theirs, int dx, int dy) {
        var sum = 0.0;
        var count = 0;
        for (var y = Math.max(0, -dy); y < Math.min(height, height - dy); y++) {
            for (var x = Math.max(0, -dx); x < Math.min(width, width - dx); x++) {
                var at = (y * width + x) * 4;
                var from = ((y + dy) * width + x + dx) * 4;
                if (channel == 3 || values[at + 3] != 0 && other.values[from + 3] != 0) {
                    double difference = values[at + channel] - other.values[from + theirs];
                    sum += difference * difference;
                    count++;
                }
            }
        }
        return count == 0 ? 0 : sum / count;
    }

    /** {@return the decibels by which two pictures agree, over all channels} */
    public double agrees(Samples16 other) {
        var sum = 0.0;
        for (var channel = 0; channel < 4; channel++) {
            sum += error(channel, other, channel, 0, 0) / 4;
        }
        return sum == 0 ? Double.POSITIVE_INFINITY : 10 * Math.log10(65535.0 * 65535 / sum);
    }

    /**
     * Returns what a picture coded with loss is more like than its source, or {@code null}: another channel, or the
     * source moved by a pixel. No loss does that, as the channels differ and change from pixel to pixel.
     */
    public String unlike(Samples16 source) {
        for (var channel = 0; channel < 4; channel++) {
            if (channel == 3 && source.solid()) {
                continue;
            }
            var own = error(channel, source, channel, 0, 0);
            for (var other = 0; other < 4; other++) {
                if (other != channel && !(other == 3 && source.solid()) && error(channel, source, other, 0, 0) <= own) {
                    return CHANNELS.get(channel) + " is more like the " + CHANNELS.get(other) + " of the source";
                }
            }
            for (var move : new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
                if (error(channel, source, channel, move[0], move[1]) <= own) {
                    return CHANNELS.get(channel) + " is more like the source moved by " + move[0] + "," + move[1];
                }
            }
        }
        return null;
    }
}
