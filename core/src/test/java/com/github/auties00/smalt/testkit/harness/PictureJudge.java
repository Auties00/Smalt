package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.testkit.Oracle;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** The pictures of a file as an outside tool finds them, with 16 bits for a sample. */
public final class PictureJudge {
    private PictureJudge() {
        throw new AssertionError();
    }

    /**
     * Decodes a file with the library of its format where it has a tool, and with ffmpeg elsewhere.
     *
     * @param run the run
     * @param file the file
     * @param format its format
     * @param count the pictures it holds, more than one for an animation
     * @param alpha whether they have alpha
     * @param deep whether its samples have more than 8 bits: ffmpeg rounds when it widens the others
     * @param width the width of each
     * @param height the height of each
     * @return the pictures, in the order they are shown
     */
    public static List<Samples16> decode(CaseRun run, Path file, ImageFormat format, int count, boolean alpha, boolean deep,
                                         int width, int height) throws Exception {
        var plain = file.resolveSibling(file.getFileName() + ".plain.png");
        Files.deleteIfExists(plain);
        var animated = count > 1;
        var from = file;
        try {
            switch (format) {
                case JXL -> {
                    from = animated ? plain.resolveSibling(file.getFileName() + ".plain.apng") : plain;
                    Files.deleteIfExists(from);
                    Oracle.run(Oracle.Tool.DJXL, Duration.ofMinutes(1), List.of(file.toString(), from.toString(),
                            "--bits_per_sample", deep ? "16" : "8"));
                }
                case AVIF -> {
                    var frames = new ArrayList<Samples16>();
                    var arguments = new ArrayList<>(List.of("-d", deep ? "16" : "8"));
                    if (animated) {
                        arguments.addAll(List.of("--index", "all"));
                    }
                    arguments.addAll(List.of(file.toString(), plain.toString()));
                    Oracle.run(Oracle.Tool.AVIFDEC, Duration.ofMinutes(1), arguments);
                    for (var frame = 0; animated && frame <= count; frame++) {
                        // it numbers the files itself
                        var single = plain.resolveSibling(plain.getFileName().toString().replace(".png", "-%010d.png".formatted(frame)));
                        if (Files.exists(single)) {
                            frames.addAll(raw(run, single, deep, width, height));
                            Files.delete(single);
                        }
                    }
                    if (animated) {
                        return frames;
                    }
                    from = plain;
                }
                case JPEG -> {
                    // libjpeg-turbo, whose widening of chroma the others copy; ffmpeg 8.0 widened it otherwise on another machine
                    from = plain.resolveSibling(file.getFileName() + ".plain.ppm");
                    Files.write(from, run.judge(Oracle.Tool.DJPEG, "-rgb", "-pnm", file.toString()));
                }
                case HEIC -> {
                    // heif-dec widens chroma by repeating it at the edges of blocks, ffmpeg as the others do, but it cuts odd sides
                    if (!animated && (width % 2 != 0 || height % 2 != 0)) {
                        Oracle.run(Oracle.Tool.HEIF_DEC, Duration.ofMinutes(1), List.of("-C", "bilinear", file.toString(), plain
                                .toString()));
                        from = plain;
                    }
                }
                case WEBP -> {
                    if (animated) {
                        return frames(run, file, count, width, height);
                    }
                    Oracle.run(Oracle.Tool.DWEBP, Duration.ofMinutes(1), List.of(file.toString(), "-o",
                            plain.toString()));
                    from = plain;
                }
                default -> {
                }
            }
            var arguments = new ArrayList<>(List.of("-v", "error", "-xerror"));
            if (format != ImageFormat.TIFF) {
                // there an entry that ffmpeg does not know, such as the unit of the resolution, is a fault too
                arguments.addAll(List.of("-err_detect", "explode"));
            }
            arguments.addAll(List.of("-i", from.toString()));
            if (from == file && format == ImageFormat.HEIC) {
                // the pictures of a sequence are a track of their own, and their alpha one more; the still picture is none
                var answer = run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-select_streams", "v", "-show_entries",
                        "stream=index,nb_frames", "-of", "json", file.toString());
                var tracks = Json.list(answer, "streams").stream().filter(stream -> !animated || Json.at(stream, "nb_frames") != null
                        && Integer.parseInt(Json.at(stream, "nb_frames").toString()) == count).map(stream -> "0:" + Json.at(stream, "index")).toList();
                if (tracks.size() != (alpha ? 2 : 1)) {
                    throw new IllegalStateException(tracks.size() + " tracks of " + count + " pictures: " + answer);
                }
                // straight from YUV to rgba64 ffmpeg 8.0.1 leaves rows of zeros
                var planar = deep ? ",format=gbrap16le" : "";
                arguments.addAll(alpha ? List.of("-filter_complex", "sws_flags=bilinear+accurate_rnd+full_chroma_int+full_chroma_inp;[" + tracks
                        .getFirst() + "][" + tracks.getLast() + "]alphamerge" + planar)
                        : List.of("-map", tracks.getFirst(), "-vf", "setpts=N" + planar));
            } else {
                // the times are for other rules, and some are more than ffmpeg can write
                arguments.addAll(List.of("-vf", "setpts=N"));
            }
            arguments.addAll(List.of("-fps_mode", "passthrough", "-sws_flags",
                    "bilinear+accurate_rnd+full_chroma_int+full_chroma_inp", "-f", "rawvideo", "-pix_fmt", deep ? "rgba64le" : "rgba",
                    "-"));
            var bytes = run.judge(Oracle.Tool.FFMPEG, arguments.toArray(String[]::new));
            return Samples16.of(deep ? bytes : widened(bytes), width, height);
        } finally {
            Files.deleteIfExists(plain);
            if (from != file) {
                Files.deleteIfExists(from);
            }
        }
    }

    private static List<Samples16> raw(CaseRun run, Path still, boolean deep, int width, int height) throws Exception {
        var bytes = run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-xerror", "-i", still.toString(), "-f", "rawvideo", "-pix_fmt", deep
                ? "rgba64le" : "rgba", "-");
        return Samples16.of(deep ? bytes : widened(bytes), width, height);
    }

    private static List<Samples16> frames(CaseRun run, Path file, int count, int width, int height) throws Exception {
        return Samples16.of(widened(WebpFrames.decode(run, file, false)), width, height);
    }

    /** {@return samples of 8 bits with 16: 255 becomes 65535} */
    private static byte[] widened(byte[] bytes) {
        var wide = new byte[bytes.length * 2];
        for (var at = 0; at < bytes.length; at++) {
            wide[2 * at] = bytes[at];
            wide[2 * at + 1] = bytes[at];
        }
        return wide;
    }
}
