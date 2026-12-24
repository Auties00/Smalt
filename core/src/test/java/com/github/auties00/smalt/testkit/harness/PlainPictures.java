package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;

import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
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
     * How well a picture coded with loss has to agree, in decibels: every sample off by one, as the rounding of a
     * transform and of a color conversion leaves it, is 48 dB, and some are off by two.
     */
    private static final double AGREES = 45;

    /**
     * How well a frame agrees with the picture it was coded from, in decibels, where ffmpeg cannot read the file. The
     * noise in the pictures is another in each, which keeps two of them below 20 dB.
     */
    private static final double RESEMBLES = 20;

    /** Makes ffmpeg interpolate color as the other decoders do, and round what it computes. */
    private static final String EXACT = "bilinear+accurate_rnd+full_chroma_int+full_chroma_inp";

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
        var album = image.options().startsWith("six-");
        var webp = album && image.format().equals("webp");
        var first = shown.getFirst();
        var count = album ? Albums.PICTURES : 1;
        var theirs = new ByteArrayOutputStream();
        if (webp) {
            // ffmpeg reads no animated WebP: its frames are held to what they were coded from
            theirs.writeBytes(decode(run, Corpus.file(Albums.original(first.width())), count));
        } else if (album && image.format().equals("tiff")) {
            for (var page = 0; page < count; page++) {
                // ffmpeg reads the first page: tiffcp takes each out into a file of its own
                var single = Scratch.directory("ways").resolve(file.getFileName() + "." + page + ".tiff");
                Oracle.run(Oracle.Tool.TIFFCP, Duration.ofMinutes(1), List.of(file + "," + page, single.toString()));
                theirs.writeBytes(decode(run, single, 1));
            }
        } else {
            theirs.writeBytes(decode(run, file, count));
        }
        // the pages of an album differ in size
        var offsets = new int[count + 1];
        for (var index = 0; index < count; index++) {
            var picture = shown.get(Math.min(index, shown.size() - 1));
            offsets[index + 1] = offsets[index] + picture.width() * picture.height() * 4;
        }
        run.expect("plain.shown", shown.size() >= count, "Smalt shows " + shown.size() + " pictures of " + count);
        run.expect("plain.size", theirs.size() == offsets[count], "ffmpeg shows " + theirs.size() / 4 + " pixels, not "
                + offsets[count] / 4);
        if (theirs.size() != offsets[count]) {
            return;
        }
        var pixels = theirs.toByteArray();
        var exact = List.of("png", "apng", "gif", "bmp", "tiff").contains(image.format()) || image.options()
                .equals("lossless");
        var worst = Double.POSITIVE_INFINITY;
        for (var index = 0; index < Math.min(count, shown.size()); index++) {
            var ratio = ratio(shown.get(index).pixels(), pixels, offsets[index]);
            worst = Math.min(worst, ratio);
            var enough = exact ? Double.POSITIVE_INFINITY : webp ? RESEMBLES : AGREES;
            run.expect("plain.pictures", ratio >= enough, "picture " + index + " agrees with ffmpeg's by " + ratio
                    + " dB");
        }
        run.measure("plain.decibels", worst == Double.POSITIVE_INFINITY ? 999 : worst);
    }

    private static byte[] decode(CaseRun run, Path file, int count) throws Exception {
        var name = file.getFileName().toString();
        var animation = count > 1 && (name.endsWith(".avif") || name.endsWith(".heic"));
        var arguments = new ArrayList<>(List.of("-v", "error"));
        // the first stream of these is the picture a reader of stills shows
        arguments.addAll(List.of("-i", file.toString(), "-map", animation ? "0:v:1" : "0:v:0", "-frames:v",
                Integer.toString(count), "-fps_mode", "passthrough", "-sws_flags", EXACT, "-f", "rawvideo", "-pix_fmt",
                "rgba", "-"));
        return run.judge(Oracle.Tool.FFMPEG, arguments.toArray(String[]::new));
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
