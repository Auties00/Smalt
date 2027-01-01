package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.testkit.Oracle;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * The table of generated still pictures the checks share, each in two sizes: detailed content that no format codes in a
 * few bytes, written by an outside encoder with its defaults where there is one.
 */
public final class Stills {
    /** The width of the small pictures. */
    public static final int SMALL = 300;

    /** The width of the large pictures: 100 times the pixels of the small ones. */
    public static final int LARGE = 3000;

    /**
     * One row of the table.
     *
     * @param format the format
     * @param options what sets the row apart, {@code defaults} for the encoder's own choices
     * @param size makes the picture of a width, two thirds as high
     */
    public record Image(String format, String options, Samples.Length size) {
        /**
         * Returns the recipe of the picture of a width.
         *
         * @param width the width, {@link #SMALL} or {@link #LARGE}
         * @return the recipe
         */
        public Recipe width(int width) {
            return size.recipe(width);
        }
    }

    private Stills() {
        throw new AssertionError();
    }

    /** {@return the rows as cases} */
    public static List<Case<Image>> cases() {
        return stills().stream().map(image -> new Case<>(image.format(), image.options(), image)).toList();
    }

    /** {@return the rows} */
    public static List<Image> stills() {
        return List.of(
                new Image("jpeg", "defaults", width -> picture("jpg", width, "yuvj420p", "mjpeg")),
                new Image("png", "defaults", width -> picture("png", width, "rgb24", "png")),
                new Image("apng", "defaults", width -> animation("apng", width, "rgb24", "apng")),
                new Image("gif", "defaults", width -> animation("gif", width, "bgr8", "gif")),
                new Image("bmp", "defaults", width -> picture("bmp", width, "bgr24", "bmp")),
                new Image("tiff", "defaults", width -> picture("tiff", width, "rgb24", "tiff")),
                new Image("webp", "defaults", width -> picture("webp", width, "yuv420p", "libwebp")),
                new Image("webp", "lossless", width -> picture("webp", width, "bgra", "libwebp", "-lossless", "1")),
                new Image("jxl", "defaults", width -> Recipe.tool(Oracle.Tool.CJXL, "jxl", List.of(picture("png",
                        width, "rgb24", "png")), "{0}", "{out}")),
                new Image("avif", "defaults", width -> picture("avif", width, "yuv420p", "libaom-av1", "-still-picture",
                        "1", "-cpu-used", "8")),
                // no outside encoder of the pinned tools writes HEIC
                new Image("heic", "smalt-encoder", width -> Recipe.java("heic", "heic", List.of(picture("png", width,
                        "rgb24", "png")), (inputs, output) -> Files.write(output, Images.encode(
                        Images.decode(inputs.getFirst()).picture(), ImageFormat.HEIC)))));
    }

    private static Recipe picture(String extension, int width, String pixels, String encoder, String... options) {
        return render(extension, width, 1, pixels, encoder, options);
    }

    private static Recipe animation(String extension, int width, String pixels, String encoder) {
        return render(extension, width, 2, pixels, encoder);
    }

    private static Recipe render(String extension, int width, int frames, String pixels, String encoder,
                                 String... options) {
        var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", "testsrc2=size=" + width + "x"
                + width * 2 / 3 + ":rate=1,noise=alls=40:all_seed=7", "-frames:v", Integer.toString(frames), "-pix_fmt",
                pixels, "-c:v", encoder));
        arguments.addAll(List.of(options));
        return Recipe.ffmpeg(extension, arguments.toArray(String[]::new));
    }
}
