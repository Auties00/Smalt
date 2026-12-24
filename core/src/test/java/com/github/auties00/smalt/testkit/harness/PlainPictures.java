package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/** The pictures of an image file as ffmpeg decodes them. */
public final class PlainPictures {
    /**
     * A picture as an application sees it.
     *
     * @param width the width
     * @param height the height
     * @param pixels the pixels, row by row, as {@code 0xAARRGGBB}
     */
    public record Shown(int width, int height, int[] pixels) {
    }

    /**
     * How well a picture coded with loss has to agree, in decibels. Two decoders give the same samples or nearly so,
     * and then turn half as many of color as of brightness into pixels, each with its own filter, which the noise in
     * these pictures makes the most of. A picture turned, moved by a pixel or taken for the one beside it is below 20
     * dB.
     */
    private static final double AGREES = 24;

    private PlainPictures() {
        throw new AssertionError();
    }

    /**
     * States that ffmpeg shows the same pictures. A picture coded without loss has to be the same in every pixel.
     *
     * @param run the run
     * @param file the file
     * @param image its row
     * @param shown the pictures Smalt shows
     */
    public static void judge(CaseRun run, Path file, Stills.Image image, List<Shown> shown) throws Exception {
        var input = file;
        var count = switch (image.format()) {
            // ffmpeg reads the first page
            case "tiff", "ico" -> 1;
            default -> image.options().startsWith("six-") ? Albums.PICTURES : 1;
        };
        // the first stream of these is the picture a reader of stills shows
        var stream = image.options().startsWith("six-") && List.of("avif", "heic").contains(image.format()) ? "0:v:1"
                : "0:v:0";
        if (image.format().equals("webp") && count > 1) {
            // it reads no animated WebP: the first frame, which covers the canvas, is taken out
            input = Scratch.directory("ways").resolve(file.getFileName() + ".first.webp");
            run.judge(Oracle.Tool.WEBPMUX, "-info", file.toString());
            Oracle.run(Oracle.Tool.WEBPMUX, Duration.ofMinutes(1), List.of("-get", "frame", "1",
                    file.toString(), "-o", input.toString()));
            count = 1;
        }
        var first = shown.getFirst();
        var size = first.width() * first.height() * 4;
        var theirs = run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", input.toString(), "-map", stream,
                "-frames:v", Integer.toString(count), "-fps_mode", "passthrough", "-f", "rawvideo", "-pix_fmt", "rgba",
                "-");
        run.expect("plain.count", theirs.length == (long) size * count, theirs.length / (double) size + " pictures of "
                + first.width() + "x" + first.height());
        run.expect("plain.shown", shown.size() >= count, "Smalt shows " + shown.size() + " pictures of " + count);
        var exact = List.of("png", "apng", "gif", "bmp", "tiff").contains(image.format()) || image.options()
                .equals("lossless");
        var worst = Double.POSITIVE_INFINITY;
        for (var index = 0; index < Math.min(Math.min(count, shown.size()), theirs.length / size); index++) {
            var ratio = ratio(shown.get(index).pixels(), theirs, index * size);
            worst = Math.min(worst, ratio);
            run.expect("plain.pictures", exact ? ratio == Double.POSITIVE_INFINITY : ratio >= AGREES, "picture " + index
                    + " agrees with ffmpeg's by " + ratio + " dB");
        }
        run.measure("plain.decibels", worst == Double.POSITIVE_INFINITY ? 999 : worst);
    }

    private static double ratio(int[] ours, byte[] theirs, int offset) {
        var noise = 0.0;
        for (var pixel = 0; pixel < ours.length; pixel++) {
            var at = offset + pixel * 4;
            var alpha = ours[pixel] >>> 24;
            var difference = alpha - (theirs[at + 3] & 0xFF);
            noise += difference * difference;
            // what a transparent pixel hides is nobody's concern
            for (var channel = 0; channel < 3 && alpha != 0; channel++) {
                difference = (ours[pixel] >> 16 - 8 * channel & 0xFF) - (theirs[at + channel] & 0xFF);
                noise += difference * difference;
            }
        }
        return noise == 0 ? Double.POSITIVE_INFINITY : 10 * Math.log10(255.0 * 255 * 4 * ours.length / noise);
    }
}
