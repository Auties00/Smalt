package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Oracle;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** What an outside decoder makes of a picture, as digests of its samples, before any orientation an Exif block asks for. */
public final class Pixels {
    private static final Duration TIMEOUT = Duration.ofMinutes(1);

    private Pixels() {
        throw new AssertionError();
    }

    /**
     * Decodes a picture: JPEG XL with djxl, HEIC and AVIF with heif-dec, which writes every picture of the file, the
     * others with ffmpeg.
     *
     * @param file the picture
     * @return the digests of its pictures or frames, with their sizes
     * @throws IllegalStateException if the decoder refuses the file
     */
    public static List<String> of(Path file) throws IOException {
        var name = file.getFileName().toString();
        if (!name.matches(".*\\.(jxl|heic|avif)")) {
            return List.of(digest(file));
        }
        prove(name.endsWith(".jxl"));
        return decode(file);
    }

    private static final java.util.Set<Boolean> PROVEN = new java.util.HashSet<>();

    /** Has a decoder that writes files show once that it tells two pictures apart: one that does nothing says nothing. */
    private static synchronized void prove(boolean jxl) throws IOException {
        if (PROVEN.contains(jxl)) {
            return;
        }
        var format = jxl ? "jxl" : "heic";
        try {
            // the JPEG and the hosted picture are not the same samples as the plain ones
            var other = Corpus.file(jxl ? RichImages.plain("jxl-from-jpeg") : Recipe.hosted("c2pa-c2patool-input.heic"));
            if (decode(Corpus.file(RichImages.plain(format))).equals(decode(other))) {
                throw new IllegalStateException("the decoder of " + format + " gives the same samples for two pictures");
            }
        } catch (IOException | RuntimeException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
        PROVEN.add(jxl);
    }

    private static List<String> decode(Path file) throws IOException {
        var name = file.getFileName().toString();
        var directory = Files.createTempDirectory(com.github.auties00.smalt.testkit.Scratch.directory("pixels"),
                "decoded").toAbsolutePath();
        try {
            var target = directory.resolve("decoded.png").toString();
            if (name.endsWith(".jxl")) {
                Oracle.run(Oracle.Tool.DJXL, TIMEOUT, List.of(file.toString(), target));
            } else {
                Oracle.run(Oracle.Tool.HEIF_DEC, TIMEOUT, List.of(file.toString(), target));
            }
            var digests = new ArrayList<String>();
            for (var picture : pictures(directory)) {
                digests.add(digest(picture));
            }
            if (digests.isEmpty()) {
                throw new IllegalStateException("the decoder wrote no picture of " + name);
            }
            return digests;
        } finally {
            for (var picture : pictures(directory)) {
                Files.delete(picture);
            }
            Files.delete(directory);
        }
    }

    private static List<Path> pictures(Path directory) throws IOException {
        try (var files = Files.list(directory)) {
            return files.sorted().toList();
        }
    }

    /** Returns a line for each frame, with its size in bytes and the digest of its samples. */
    private static String digest(Path file) throws IOException {
        var lines = new String(Oracle.run(Oracle.Tool.FFMPEG, TIMEOUT, List.of("-v", "error", "-noautorotate", "-i",
                file.toString(), "-map", "0:v:0", "-c:v", "rawvideo", "-f", "framemd5", "-")), StandardCharsets.UTF_8);
        var frames = lines.lines().filter(line -> !line.startsWith("#tb") && !line.startsWith("#software")).toList();
        if (frames.stream().allMatch(line -> line.startsWith("#"))) {
            throw new IllegalStateException("ffmpeg decodes no frame of " + file.getFileName());
        }
        return String.join("\n", frames);
    }
}
