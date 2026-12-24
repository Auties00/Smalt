package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;

import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Picture files with more than one picture in them, or a small one beside the large one: what a reader that has
 * already read something may confuse.
 */
public final class Albums {
    /** The pictures of a file. */
    public static final int PICTURES = 6;

    private Albums() {
        throw new AssertionError();
    }

    /** {@return the rows as cases} */
    public static List<Case<Stills.Image>> cases() {
        return List.of(
                row("gif", "six-frames", width -> animation("gif", width, "bgr8", "gif")),
                row("apng", "six-frames", width -> animation("apng", width, "rgba", "apng")),
                row("webp", "six-frames", width -> animation("webp", width, "yuv420p", "libwebp_anim")),
                row("webp", "six-frames-whole", Albums::whole),
                row("avif", "six-frames", width -> animation("avif", width, "yuv420p", "libaom-av1", "-cpu-used",
                        "8")),
                row("jxl", "six-frames", width -> Recipe.tool(Oracle.Tool.CJXL, "jxl", List.of(animation("apng",
                        width, "rgba", "apng")), "{0}", "{out}")),
                row("heic", "six-frames-smalt", width -> smalt(ImageFormat.HEIC, "heic", width)),
                row("tiff", "six-pages", Albums::pages),
                row("ico", "sizes", width -> Recipe.ffmpeg("ico", "-f", "lavfi", "-i", source(width),
                        "-filter_complex", "split=3[a][b][c];[a]scale=128:128[x];[b]scale=48:48[y];[c]scale=16:16[z]",
                        "-map", "[x]", "-map", "[y]", "-map", "[z]", "-frames:v", "1", "-c:v", "bmp", "-pix_fmt",
                        "bgra")),
                row("jpeg", "thumbnail", width -> Recipe.java("a thumbnail in EXIF", "jpg", List.of(jpeg(width),
                        jpeg(120)), (inputs, output) -> {
                    // exiftool writes no file that is there already
                    Files.delete(output);
                    Oracle.run(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1), List.of("-ThumbnailImage<=" + inputs.get(1),
                            "-o", output.toString(), inputs.getFirst().toString()));
                })));
    }

    private static Case<Stills.Image> row(String format, String name, Samples.Length size) {
        return new Case<>(format, name, new Stills.Image(format, name, size));
    }

    private static Recipe jpeg(int width) {
        return Recipe.ffmpeg("jpg", "-f", "lavfi", "-i", source(width), "-frames:v", "1");
    }

    private static String source(int width) {
        return "testsrc2=size=" + width + "x" + width * 2 / 3 + ":rate=5,noise=alls=40:all_seed=7";
    }

    private static Recipe animation(String extension, int width, String pixels, String encoder, String... options) {
        var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", source(width), "-frames:v",
                Integer.toString(PICTURES), "-pix_fmt", pixels, "-c:v", encoder));
        arguments.addAll(List.of(options));
        return Recipe.ffmpeg(extension, arguments.toArray(String[]::new));
    }

    /** Puts still WebP pictures into one animation, each over the whole canvas and without blending. */
    private static Recipe whole(int width) {
        var frames = new ArrayList<Recipe>();
        var arguments = new ArrayList<String>();
        for (var frame = 0; frame < PICTURES; frame++) {
            frames.add(Recipe.ffmpeg("webp", "-f", "lavfi", "-i", source(width), "-vf", "select=eq(n\\," + frame + ")",
                    "-frames:v", "1", "-pix_fmt", "yuv420p", "-c:v", "libwebp"));
            arguments.addAll(List.of("-frame", "{" + frame + "}", "+200+0+0+0-b"));
        }
        arguments.addAll(List.of("-o", "{out}"));
        return Recipe.tool(Oracle.Tool.WEBPMUX, "webp", frames, arguments.toArray(String[]::new));
    }

    private static Recipe pages(int width) {
        var pages = new ArrayList<Recipe>();
        var arguments = new ArrayList<String>();
        for (var page = 0; page < PICTURES; page++) {
            // the pages differ in what they show and in size
            pages.add(Recipe.ffmpeg("tiff", "-f", "lavfi", "-i", source(width + 6 * page), "-vf", "select=eq(n\\,"
                    + page + ")", "-frames:v", "1", "-pix_fmt", "rgb24"));
            arguments.add("{" + page + "}");
        }
        arguments.add("{out}");
        return Recipe.tool(Oracle.Tool.TIFFCP, "tiff", pages, arguments.toArray(String[]::new));
    }

    private static Recipe smalt(ImageFormat format, String extension, int width) {
        return Recipe.java(format + " of " + PICTURES + " frames", extension, List.of(animation("apng", width, "rgba",
                "apng")), (inputs, output) -> {
            try (var reader = Images.openAnimation(MediaSource.of(inputs.getFirst()));
                 var sink = MediaSink.of(output);
                 var writer = Images.openAnimationWriter(format, reader.width(), reader.height(), sink)) {
                for (var frame = reader.read(); frame != null; frame = reader.read()) {
                    RgbaPicture picture = ImageOps.toRgba(frame.picture());
                    writer.write(picture, frame.durationMicros());
                }
                writer.finish();
                sink.finish();
            }
        });
    }
}
