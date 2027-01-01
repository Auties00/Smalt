package com.github.auties00.smalt.harness.players;

import com.github.auties00.smalt.testkit.harness.Recipe;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

/**
 * The test content: pictures that carry their number and sounds that carry their language and their second, so that
 * what a player shows and plays names its place in the content. ffmpeg makes and encodes it.
 *
 * <p>A picture of 320x180 has ten columns, the bits of its number from the left, white for a one in the upper half and
 * the opposite in the lower half. The sound of second {@code n} is a sine of {@code base + 50 n} hertz, the base that
 * of the language.
 */
final class Content {
    /** The pictures of a second. */
    static final int FPS = 25;

    /** The length of the content on demand, in seconds: six groups of pictures. */
    static final int SECONDS = 12;

    /** The step between the tones of two seconds, in hertz. */
    static final int STEP = 50;

    private static final String PICTURES = "color=gray:s=320x180:r=25:d=%d,format=yuv420p,geq=lum='if(eq(mod(floor(N/"
            + "pow(2\\,floor(X/32)))\\,2)\\,lt(Y\\,90))\\,235\\,16)':cb=128:cr=128";

    private Content() {
        throw new AssertionError();
    }

    /** Returns the tone of a second in a language, in hertz. */
    static double tone(String language, double time) {
        return base(language) + STEP * Math.floor(time);
    }

    private static int base(String language) {
        return switch (language) {
            case "en" -> 400;
            case "fr" -> 2000;
            case "de" -> 5000;
            default -> throw new IllegalArgumentException(language);
        };
    }

    /**
     * Returns the pictures and the sound in one file.
     *
     * @param extension the extension of the file
     * @param seconds its length
     * @param options the options of the encoders
     */
    static Recipe both(String extension, int seconds, String... options) {
        var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", PICTURES.formatted(seconds), "-f", "lavfi", "-i",
                sound("en", seconds)));
        arguments.addAll(List.of(options));
        return Recipe.ffmpeg(extension, arguments.toArray(String[]::new));
    }

    /** Returns the pictures alone. */
    static Recipe pictures(String extension, int seconds, String... options) {
        var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", PICTURES.formatted(seconds)));
        arguments.addAll(List.of(options));
        return Recipe.ffmpeg(extension, arguments.toArray(String[]::new));
    }

    /** Returns the sound of a language alone. */
    static Recipe sound(String extension, String language, int seconds, String... options) {
        var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", sound(language, seconds)));
        arguments.addAll(List.of(options));
        return Recipe.ffmpeg(extension, arguments.toArray(String[]::new));
    }

    private static String sound(String language, int seconds) {
        return "aevalsrc='0.3*sin(2*PI*(" + base(language) + "+" + STEP + "*floor(t))*t)':s=48000:d=" + seconds
                + ",aformat=channel_layouts=stereo";
    }

    /** Returns the number in a picture of 320x180, or -1 for one that is none of these, as {@code player.js} does. */
    static int number(BufferedImage picture) {
        var value = 0;
        for (var column = 0; column < 10; column++) {
            var upper = picture.getRGB(column * 32 + 16, 45) >> 16 & 0xFF;
            var lower = picture.getRGB(column * 32 + 16, 135) >> 16 & 0xFF;
            if (Math.abs(upper - lower) < 100) {
                return -1;
            }
            value |= upper > lower ? 1 << column : 0;
        }
        return value;
    }
}
