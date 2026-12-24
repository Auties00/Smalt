package com.github.auties00.smalt.harness.quality;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.avif.AvifEncoder;
import com.github.auties00.smalt.image.avif.AvifEncoderOptions;
import com.github.auties00.smalt.image.heic.HeicEncoder;
import com.github.auties00.smalt.image.heic.HeicEncoderOptions;
import com.github.auties00.smalt.image.jpeg.JpegEncoder;
import com.github.auties00.smalt.image.jpeg.JpegEncoderOptions;
import com.github.auties00.smalt.image.jxl.JxlEncoder;
import com.github.auties00.smalt.image.jxl.JxlEncoderOptions;
import com.github.auties00.smalt.image.webp.WebpEncoder;
import com.github.auties00.smalt.image.webp.WebpEncoderOptions;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoderSpeed;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.IntFunction;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Every lossy still encoder against the reference encoder of its format, both decoded by the same outside decoder. */
@Tag("harness")
@Tag("harness-quality")
@DisplayName("Quality: still pictures")
class StillQualityTest {
    /**
     * One mode of an encoder and the reference encoder it is compared with.
     *
     * @param format the format and the mode, the format part of the case ids
     * @param planar whether both encoders take the same 4:2:0 samples; otherwise RGB
     * @param settings the settings of both encoders, coarsest first
     * @param engine encodes a picture with Smalt at a setting
     * @param tool the reference encoder
     * @param arguments its arguments at a setting, with <code>{0}</code> for the picture
     */
    private record Coder(String format, boolean planar, List<Integer> settings, Engine engine, Oracle.Tool tool,
                         IntFunction<List<String>> arguments) {
        String extension() {
            return format.substring(0, format.indexOf('/'));
        }

        Recipe reference(Recipe picture, int setting) {
            return Recipe.tool(tool, extension(), List.of(picture), arguments.apply(setting).toArray(String[]::new));
        }
    }

    @FunctionalInterface
    private interface Engine {
        byte[] encode(Picture picture, int setting) throws Exception;
    }

    private record Input(Coder coder, String id, Recipe picture) {
    }

    private record Same(Recipe picture, Throwing.Function<Picture, byte[]> ours, Recipe reference) {
    }

    private static final List<Integer> QUALITIES = List.of(30, 50, 70, 85);

    private static List<Coder> coders() {
        var coders = new ArrayList<Coder>();
        for (var speed : List.of(6, 8)) {
            coders.add(new Coder("avif/speed-" + speed, true, QUALITIES, (picture, quality) -> AvifEncoder.encode(
                    picture, AvifEncoderOptions.lossy(quality).toBuilder().speed(speed).build()), Oracle.Tool.AVIFENC,
                    quality -> List.of("-s", speed.toString(), "-q", Integer.toString(quality), "-j", "1", "-c", "aom",
                            "{0}", "{out}")));
        }
        for (var speed : List.of(HevcEncoderSpeed.BALANCED, HevcEncoderSpeed.FAST)) {
            var fast = speed == HevcEncoderSpeed.FAST;
            coders.add(new Coder("heic/" + (fast ? "fast" : "balanced"), true, QUALITIES, (picture, quality) ->
                    HeicEncoder.encode(picture, HeicEncoderOptions.ofQuality(quality).toBuilder().speed(speed)
                            .build()), Oracle.Tool.HEIF_ENC,
                    quality -> List.of("-q", Integer.toString(quality), "-p", "preset=" + (fast ? "veryfast"
                            : "medium"), "-o", "{out}", "{0}")));
        }
        // the settings are ten times the distance
        coders.add(new Coder("jxl/effort-7", false, List.of(60, 30, 15, 7), (picture, distance) -> JxlEncoder.encode(
                picture, JxlEncoderOptions.ofDistance(distance / 10f).toBuilder().effort(7).build()), Oracle.Tool.CJXL,
                distance -> List.of("{0}", "{out}", "-d", Float.toString(distance / 10f), "-e", "7", "--quiet")));
        return coders;
    }

    @TestFactory
    @DisplayName("at equal quality a picture is not much larger than the reference encoder's")
    Stream<DynamicTest> curves() throws Exception {
        var cases = new ArrayList<Case<Input>>();
        for (var coder : coders()) {
            for (var picture : Clips.pictures().entrySet()) {
                cases.add(new Case<>(coder.format, picture.getKey(), new Input(coder, "still:" + coder.format + "/"
                        + picture.getKey(), coder.planar ? planar(picture.getValue()) : picture.getValue())));
            }
        }
        return Check.of(StillQualityTest.class).cases("still", cases, (input, run) -> {
            var coder = input.coder;
            var source = Corpus.file(input.picture);
            var picture = coder.planar ? Clips.frames(source).getFirst() : Images.decode(source).picture();
            var directory = Scratch.directory("quality");
            var original = png(source, directory.resolve("original.png"), run);
            var ours = SideBySide.map(coder.settings, setting -> {
                var file = directory.resolve("still-" + setting + "." + coder.extension());
                Files.write(file, coder.engine.encode(picture, setting));
                return point(coder, file, source, original, "ours-" + setting, run);
            });
            var references = new ArrayList<Path>();
            for (var setting : coder.settings) {
                references.add(Corpus.file(coder.reference(input.picture, setting)));
            }
            var theirs = SideBySide.map(references, file -> point(coder, file, source, original,
                    file.getFileName().toString(), run));
            Rules.rates(run, input.id, new Curve(ours), new Curve(theirs), "psnr", "ssimulacra2");
        });
    }

    private static Recipe planar(Recipe picture) {
        return Recipe.tool(Oracle.Tool.FFMPEG, "y4m", List.of(picture), "-v", "error", "-y", "-i", "{0}", "-vf",
                "scale=out_color_matrix=bt601:out_range=tv:flags=accurate_rnd+bitexact", "-pix_fmt", "yuv420p",
                "-fflags", "+bitexact", "{out}");
    }

    private static Curve.Point point(Coder coder, Path file, Path source, Path original, String name, CaseRun run)
            throws Exception {
        var directory = Scratch.directory("quality");
        var decoded = directory.resolve(name + "-decoded." + (coder.planar ? "y4m" : "png"));
        Files.deleteIfExists(decoded);
        switch (coder.extension()) {
            case "avif" -> run.judge(Oracle.Tool.AVIFDEC, file.toString(), decoded.toString());
            case "heic" -> samples(file, directory.resolve(name + "-samples.yuv"), decoded, run);
            // djxl prints nothing on its standard output
            default -> Oracle.run(Oracle.Tool.DJXL, Duration.ofMinutes(1), List.of(file.toString(),
                    decoded.toString()));
        }
        var line = new String(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", decoded.toString(), "-i",
                source.toString(), "-filter_complex", "[0:v]" + (coder.planar ? Clips.SAMPLES : "null") + "[a];[1:v]"
                        + (coder.planar ? Clips.SAMPLES : "null") + "[b];[a][b]psnr=stats_file=-", "-f", "null", "-"),
                StandardCharsets.UTF_8);
        // both weigh the chroma: 6:1:1 for the planes of a planar picture, all samples alike for RGB
        var psnr = Pattern.compile(coder.planar ? "psnr_y:(\\S+) psnr_u:(\\S+) psnr_v:(\\S+)" : "psnr_avg:(\\S+)")
                .matcher(line);
        if (!psnr.find()) {
            throw new IllegalStateException("ffmpeg compared nothing: " + line);
        }
        var score = new String(run.judge(Oracle.Tool.SSIMULACRA2, original.toString(), png(decoded,
                directory.resolve(name + "-rgb.png"), run).toString()), StandardCharsets.UTF_8).strip();
        return new Curve.Point(Files.size(file), List.of(coder.planar ? (6 * Clips.plane(psnr.group(1))
                + Clips.plane(psnr.group(2)) + Clips.plane(psnr.group(3))) / 8 : Clips.plane(psnr.group(1)),
                Double.parseDouble(score)));
    }

    /**
     * Decodes a HEIC file to the samples that were coded, whatever range the file names: heif-enc names the full one
     * for samples of the limited one, and a decoder that writes Y4M would scale them.
     */
    private static void samples(Path file, Path samples, Path decoded, CaseRun run) throws Exception {
        Files.write(samples, run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-xerror", "-i", file.toString(), "-f",
                "rawvideo", "-"));
        if (Files.size(samples) != Clips.PICTURE_WIDTH * Clips.PICTURE_HEIGHT * 3 / 2) {
            throw new IllegalStateException("not one 4:2:0 picture of 8 bits: " + Files.size(samples) + " bytes");
        }
        Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-v", "error", "-y", "-f", "rawvideo", "-pix_fmt",
                "yuv420p", "-s", Clips.PICTURE_WIDTH + "x" + Clips.PICTURE_HEIGHT, "-i", samples.toString(),
                "-color_range", "tv", decoded.toString()));
    }

    /** Converts a picture to RGB, the original and the decoded ones alike. */
    private static Path png(Path picture, Path file, CaseRun run) throws Exception {
        Files.write(file, run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", picture.toString(), "-vf",
                "scale=in_color_matrix=bt601:in_range=" + (picture.toString().endsWith("y4m") ? "tv" : "pc")
                        + ":flags=accurate_rnd+bitexact,format=rgb24", "-frames:v", "1", "-c:v", "png", "-f",
                "image2pipe", "-"));
        return file;
    }

    @TestFactory
    @DisplayName("JPEG and WebP files equal those of the reference encoders, as the README says")
    Stream<DynamicTest> same() throws Exception {
        var cases = new ArrayList<Case<Same>>();
        for (var picture : Clips.pictures().entrySet()) {
            var rgb = Recipe.tool(Oracle.Tool.FFMPEG, "ppm", List.of(picture.getValue()), "-v", "error", "-y", "-i",
                    "{0}", "-pix_fmt", "rgb24", "{out}");
            for (var quality : List.of(30, 50, 75, 90)) {
                var name = picture.getKey() + "-q" + quality;
                cases.add(new Case<>("jpeg/baseline", name, new Same(picture.getValue(),
                        source -> JpegEncoder.encode(source, JpegEncoderOptions.builder().quality(quality)
                                .chromaFormat(ChromaFormat.YUV420).optimizeHuffman(false).build()),
                        Recipe.tool(Oracle.Tool.CJPEG, "jpg", List.of(rgb), "-dct", "int", "-quality",
                                quality.toString(), "-outfile", "{out}", "{0}"))));
                cases.add(new Case<>("webp/lossy", name, new Same(picture.getValue(),
                        source -> WebpEncoder.encode(source, WebpEncoderOptions.lossy(quality)),
                        Recipe.tool(Oracle.Tool.CWEBP, "webp", List.of(picture.getValue()), "-quiet", "-q",
                                quality.toString(), "{0}", "-o", "{out}"))));
            }
        }
        return Check.of(StillQualityTest.class).cases("same", cases, (input, run) -> {
            var ours = input.ours.apply(Images.decode(Corpus.file(input.picture)).picture());
            var theirs = Files.readAllBytes(Corpus.file(input.reference));
            run.measure("size", ours.length);
            run.measure("size.reference", theirs.length);
            run.expect("identical", Arrays.equals(ours, theirs), ours.length + " bytes, the reference encoder "
                    + theirs.length + ", first different at " + Arrays.mismatch(ours, theirs));
        });
    }
}
