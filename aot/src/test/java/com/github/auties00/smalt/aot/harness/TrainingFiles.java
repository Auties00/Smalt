package com.github.auties00.smalt.aot.harness;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.ContentDigest;
import com.github.auties00.smalt.testkit.harness.Differences;
import com.github.auties00.smalt.testkit.harness.PictureJudge;
import com.github.auties00.smalt.testkit.harness.PlainSound;
import com.github.auties00.smalt.testkit.harness.Samples16;
import com.github.auties00.smalt.testkit.harness.VideoContent;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoReader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** The files of the training workloads, and what was shown to be right of the answers that are no files. */
final class TrainingFiles {
    /** What the table says of an answer whose correctness nothing outside Smalt has shown. */
    static final String OPEN = "open";

    private TrainingFiles() {
        throw new AssertionError();
    }

    /**
     * Returns the table: for each workload and place the answer that was shown to be right from outside, or {@link #OPEN}.
     * Its fourth column names the proof, or why there is none; a row with an answer and no proof is an error.
     */
    static Map<String, String> stored() throws IOException {
        var stored = new HashMap<String, String>();
        for (var line : Files.readAllLines(Differences.repositoryRoot().resolve("tools").resolve("harness").resolve("training.tsv"))) {
            var fields = line.split("\t");
            if (fields.length >= 3 && !line.startsWith("#")) {
                if (!fields[2].equals(OPEN) && (fields.length < 4 || fields[3].isBlank())) {
                    throw new IllegalStateException("no proof from outside: " + line);
                }
                stored.put(fields[0] + "\t" + fields[1], fields[2]);
            }
        }
        return stored;
    }

    /** {@return the extension of a file by its first bytes, or {@code null} for bytes that are no file} */
    static String extension(byte[] bytes) {
        if (bytes.length < 24) {
            return null;
        }
        var text = new String(bytes, 0, 16, StandardCharsets.ISO_8859_1);
        var brand = text.startsWith("ftyp", 4) ? text.substring(8, 12) : "";
        return text.startsWith("\u0089PNG") ? new String(bytes, 0, Math.min(200, bytes.length), StandardCharsets.ISO_8859_1).contains("acTL")
                ? "apng" : "png"
                : text.startsWith("GIF8") ? "gif" : text.startsWith("\u00FF\u00D8\u00FF") ? "jpg"
                : text.startsWith("RIFF") || text.startsWith("RF64") ? text.startsWith("WEBP", 8) ? "webp" : "wav"
                : text.startsWith("II*\0") || text.startsWith("MM\0*") ? "tiff" : text.startsWith("\u00FF\n") || text.startsWith("JXL ", 4) ? "jxl"
                : List.of("avif", "avis").contains(brand) ? "avif" : List.of("heic", "heix", "hevc", "mif1", "msf1", "avci", "avcs").contains(
                        brand) ? "heic" : !brand.isEmpty() ? "mp4" : text.startsWith("\u001AE\u00DF\u00A3") ? "mkv" : text.startsWith("OggS") ? "ogg"
                : text.startsWith("fLaC") ? "flac" : text.startsWith("caff") ? "caf" : text.startsWith("FORM") ? "aiff" : text.startsWith("#!AMR")
                ? "amr" : text.startsWith("ID3") ? "mp3" : text.startsWith("BM") ? "bmp" : bytes.length >= 376 && bytes[0] == 0x47
                && bytes[188] == 0x47 ? "ts" : null;
    }

    /** States for every file that Smalt finds in it what an outside tool finds. */
    static void judge(CaseRun run, List<Path> files) throws Exception {
        var unjudged = new TreeMap<String, String>();
        var judged = new TreeMap<String, Integer>();
        // what the answers of the workloads may be held to from now on: the bytes of a right file, and what it shows
        var proven = new TreeMap<String, String>();
        for (var file : files) {
            var name = file.getFileName().toString();
            try {
                var broken = run.failures();
                if (name.matches(".*\\.(apng|png|gif|jpg|webp|tiff|jxl|avif|heic|bmp)") && Images.detect(file).isPresent()) {
                    picture(run, file);
                } else {
                    media(run, file);
                }
                judged.merge(name.replaceFirst(".*\\.", ""), 1, Integer::sum);
                if (run.failures().equals(broken)) {
                    prove(proven, file);
                } else {
                    keep(file);
                }
            } catch (UnsupportedOperationException | IOException | IllegalStateException | MediaException.Unsupported refused) {
                keep(file);
                unjudged.put(name, refused.toString().lines().findFirst().orElse(""));
            }
        }
        run.reached("files");
        run.measure("proven", proven);
        run.measure("judged", judged);
        run.measure("unjudged", unjudged);
    }

    /** Copies a file that was not shown to be right into the directory SMALT_HARNESS_KEEP names, as the run deletes its own. */
    private static void keep(Path file) throws IOException {
        var directory = System.getenv("SMALT_HARNESS_KEEP");
        if (directory != null && !directory.isBlank()) {
            Files.copy(file, Files.createDirectories(Path.of(directory)).resolve(file.getFileName()), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void prove(Map<String, String> proven, Path file) throws Exception {
        var bytes = Files.readAllBytes(file);
        var extension = file.getFileName().toString().replaceFirst(".*\\.", "");
        proven.put(Long.toHexString(ContentDigest.of(bytes)), "every sample of this " + extension + " file, by an outside decoder");
        if (Images.detect(bytes).isPresent() && !Images.probe(bytes).animated()) {
            for (var options : List.of(ImageDecoderOptions.defaults(), ImageDecoderOptions.builder().highBitDepth(true).build())) {
                var image = Images.decode(bytes, options);
                for (var answer : List.of(image, image.picture())) {
                    proven.putIfAbsent(Long.toHexString(ContentDigest.of(answer)), "the picture of a " + extension
                            + " file, by an outside decoder");
                }
            }
        }
    }

    private static void picture(CaseRun run, Path file) throws Exception {
        var info = Images.probe(file);
        var ours = new ArrayList<Samples16>();
        var depth = 0;
        var options = ImageDecoderOptions.builder().highBitDepth(true).build();
        if (info.animated()) {
            try (var source = MediaSource.of(file); var reader = Images.openAnimation(source, options)) {
                for (var frame = reader.read(); frame != null; frame = reader.read()) {
                    depth = frame.picture().bitDepth();
                    ours.add(Samples16.of(frame.picture()));
                }
            }
        } else {
            var picture = Images.decode(file, options).picture();
            depth = picture.bitDepth();
            ours.add(Samples16.of(picture));
        }
        var theirs = PictureJudge.decode(run, file, info.format(), ours.size(), info.hasAlpha(), depth > 8, ours.getFirst().width(), ours
                .getFirst().height());
        run.expect("picture.count", theirs.size() == ours.size(), file.getFileName() + ": the judge finds " + theirs.size()
                + " pictures, Smalt " + ours.size());
        var exact = List.of(ImageFormat.PNG, ImageFormat.GIF, ImageFormat.BMP).contains(info.format());
        for (var frame = 0; frame < Math.min(ours.size(), theirs.size()); frame++) {
            var agrees = ours.get(frame).agrees(theirs.get(frame));
            // 45 dB is what the rounding of a transform and of colors leaves (PlainPictures)
            run.expect("picture.samples", exact ? ours.get(frame).differs(theirs.get(frame), 0) == null : agrees >= 45, file.getFileName() + " "
                    + info + ": picture " + frame + " agrees with the judge's by " + agrees + " dB");
        }
    }

    private static void media(CaseRun run, Path file) throws Exception {
        var kinds = new ArrayList<TrackKind>();
        var format = "";
        VideoTrack video = null;
        try (var source = MediaSource.of(file); var demuxer = Containers.openDemuxer(source)) {
            for (var track : demuxer.tracks()) {
                kinds.add(track.kind());
                if (track.kind() == TrackKind.AUDIO && format.isEmpty()) {
                    format = file.getFileName().toString().replaceFirst(".*\\.", "").replace("mkv", "matroska").replace("ts", "mpegts") + "/"
                            + track.codec().name().toLowerCase(Locale.ROOT);
                }
                if (track instanceof VideoTrack some && video == null) {
                    video = some;
                }
            }
        }
        if (kinds.contains(TrackKind.AUDIO)) {
            try (var source = MediaSource.of(file); var reader = AudioReader.open(source)) {
                PlainSound.of(reader).judge(run, file, format);
            }
        }
        if (video != null) {
            var format8 = Json.at(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-select_streams", "v:0", "-show_entries", "stream=pix_fmt",
                    "-of", "json", file.toString()), "streams", 0, "pix_fmt");
            if (!List.of("yuv420p", "yuvj420p").contains(String.valueOf(format8))) {
                // both would round to 8 bits, each in its own way
                throw new UnsupportedOperationException("pictures of " + format8);
            }
            var ours = new ArrayList<byte[]>();
            var exact = video.codec() != com.github.auties00.smalt.track.Codec.MJPEG;
            try (var source = MediaSource.of(file); var reader = VideoReader.open(source)) {
                for (var frame = reader.read(); frame != null; frame = reader.read()) {
                    if (!(frame.picture() instanceof YuvPicture yuv) || yuv.chromaFormat() != ChromaFormat.YUV420) {
                        throw new UnsupportedOperationException(frame.picture().getClass().getSimpleName() + " of " + video.codec());
                    }
                    ours.add(VideoContent.planes(yuv));
                }
            }
            var theirs = VideoContent.ffmpeg(run, file, video.width(), video.height());
            run.expect("video.count", ours.size() == theirs.size(), file.getFileName() + " of " + video.codec() + ": Smalt decodes " + ours.size()
                    + " pictures, ffmpeg " + theirs.size());
            for (var frame = 0; frame < Math.min(ours.size(), theirs.size()); frame++) {
                var at = exact ? Arrays.mismatch(ours.get(frame), theirs.get(frame)) : -1;
                run.expect("video.samples", at < 0, file.getFileName() + " of " + video.codec() + ": picture " + frame + " differs from sample " + at);
            }
        }
        if (kinds.isEmpty() || !kinds.contains(TrackKind.AUDIO) && video == null) {
            throw new UnsupportedOperationException("tracks " + kinds);
        }
    }
}
