package com.github.auties00.smalt.desktop.harness.edits;

import com.github.auties00.smalt.desktop.imageio.SmaltImageIo;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Contents;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.testkit.harness.RichImages;
import com.github.auties00.smalt.testkit.harness.Survival;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import javax.imageio.IIOException;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/** Which metadata survives reading a file through ImageIO and writing it with one of Smalt's writers. */
@Tag("harness")
@Tag("harness-edits")
@DisplayName("Edits: writing pictures through ImageIO")
class ImageIoSurvivalTest {
    /** The writers Smalt adds, by their ImageIO names, with the extension of their files. */
    private static final List<List<String>> WRITERS = List.of(List.of(SmaltImageIo.TIFF, "tiff"),
            List.of(SmaltImageIo.BMP, "bmp"), List.of(SmaltImageIo.GIF, "gif"), List.of("apng", "png"),
            List.of("webp", "webp"), List.of("jxl", "jxl"), List.of("avif", "avif"), List.of("heic", "heic"),
            List.of("ico", "ico"));

    private record Input(Recipe source, String format, String writer, String extension) {
    }

    @TestFactory
    @DisplayName("the metadata of a picture survives, or the writer warns of what its format cannot hold")
    Stream<DynamicTest> stills() throws Exception {
        var cases = new ArrayList<Case<Input>>();
        for (var source : Survival.sources()) {
            for (var writer : WRITERS) {
                cases.add(new Case<>(writer.getLast().equals("png") ? "apng" : writer.getLast(), "from-" + source.name(),
                        new Input(source.recipe(), source.format(), writer.getFirst(), writer.getLast())));
            }
        }
        return Check.of(ImageIoSurvivalTest.class).cases("imageio-write", cases, (input, run) -> written(input, run,
                (source, target, warnings) -> {
            var lost = Survival.compare(run, source, target);
            run.expect("warned", lost.isEmpty() || !warnings.isEmpty(), lost + " are lost without a warning");
        }));
    }

    @TestFactory
    @DisplayName("the pages of a file keep their order and densities, or the writer warns")
    Stream<DynamicTest> pages() throws Exception {
        return Check.of(ImageIoSurvivalTest.class).cases("imageio-pages", List.of(
                new Case<>("tiff", "three-densities", new Input(RichImages.pages(), "tiff", SmaltImageIo.TIFF, "tiff")),
                new Case<>("ico", "three-densities", new Input(RichImages.pages(), "tiff", "ico", "ico"))),
                (input, run) -> written(input, run, (source, target, warnings) -> {
            var after = Contents.pictures(run, List.of(target)).getFirst();
            run.expect("count", input.extension().equals("ico") ? after.tag("File:ImageCount").equals(List.of("3"))
                    : !after.tag("IFD2:ImageWidth").isEmpty() && after.tag("IFD3:ImageWidth").isEmpty(),
                    "not three pages");
            var kept = List.of(after.tag("IFD0:XResolution"), after.tag("IFD1:XResolution"), after.tag(
                    "IFD2:XResolution")).equals(List.of(List.of("100"), List.of("200"), List.of("300")));
            run.expect("survives.density", kept, "the densities 100, 200 and 300 became " + after.tagNamed(
                    "XResolution"));
            run.expect("warned", kept || !warnings.isEmpty(), "the densities are lost without a warning");
        }));
    }

    /** Four frames shown for 0.1, 0.3, 0.5 and 0.5 s, played three times; every format can hold these times. */
    private static final Recipe FRAMES = Recipe.ffmpeg("png", "-f", "lavfi", "-i", "testsrc2=size=64x48:rate=10",
            "-vf", "select=eq(n\\,0)+eq(n\\,1)+eq(n\\,4)+eq(n\\,9)", "-fps_mode", "vfr", "-frames:v", "4", "-f",
            "apng", "-plays", "3");

    @TestFactory
    @DisplayName("the frames of an animation keep their number, times and loop count")
    Stream<DynamicTest> animations() throws Exception {
        var cases = new ArrayList<Case<Input>>();
        for (var writer : WRITERS) {
            if (!List.of("tiff", "bmp", "ico").contains(writer.getLast())) {
                cases.add(new Case<>(writer.getLast().equals("png") ? "apng" : writer.getLast(), "four-frames",
                        new Input(FRAMES, "apng", writer.getFirst(), writer.getLast())));
            }
        }
        return Check.of(ImageIoSurvivalTest.class).cases("imageio-animation", cases, (input, run) -> written(input,
                run, (source, target, warnings) -> {
            var after = Contents.pictures(run, List.of(target)).getFirst();
            var loops = java.util.stream.Stream.of("PNG:AnimationPlays", "GIF:AnimationIterations",
                    "RIFF:AnimationLoopCount").flatMap(name -> after.tag(name).stream()).toList();
            if (List.of("png", "gif", "webp").contains(input.extension())) {
                // the extension of GIF counts the repetitions after the first showing, which browsers and ffmpeg read
                // so for any number; both readings of three are accepted
                run.expect("loops", loops.equals(List.of("3")) || input.extension().equals("gif") && loops.equals(
                        List.of("2")), "three times became " + loops);
            }
            if (input.extension().equals("webp")) {
                // ffmpeg does not read animated WebP
                var frames = after.parts().all().getOrDefault("WEBP/ANMF", List.of()).size();
                run.expect("frames", frames == 4, frames + " frames");
                run.expect("times", after.tag("RIFF:Duration").equals(List.of("1.4")), "1.4 s became " + after.tag(
                        "RIFF:Duration"));
                return;
            }
            var answer = run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-show_frames",
                    target.toString());
            // the primary picture of a HEIF sequence is a stream of its own, with one frame
            var streams = new java.util.TreeMap<String, List<Double>>();
            for (var frame : Json.list(answer, "frames")) {
                var time = Json.at(frame, "best_effort_timestamp_time");
                streams.computeIfAbsent(Json.at(frame, "stream_index").toString(), key -> new ArrayList<>())
                        .add(time == null ? Double.NaN : Double.parseDouble(time.toString()));
            }
            var times = streams.values().stream().max(java.util.Comparator.comparingInt(List::size)).orElse(List.of())
                    .stream().sorted().toList();
            run.expect("frames", times.size() == 4, times.size() + " frames");
            var expected = List.of(0.0, 0.1, 0.4, 0.9);
            for (var i = 0; i < Math.min(times.size(), 4); i++) {
                run.expect("times", Math.abs(times.get(i) - times.getFirst() - expected.get(i)) < 0.001, "frame " + i
                        + " is shown at " + times.get(i));
            }
        }));
    }

    @FunctionalInterface
    private interface Judge {
        void compare(Path source, Path target, List<String> warnings) throws Exception;
    }

    /** Reads every image of a file with its metadata and writes them, as one image or as a sequence. */
    private static void written(Input input, CaseRun run, Judge judge) throws Exception {
        var source = Corpus.file(input.source());
        var directory = Files.createTempDirectory(Scratch.directory("edits"), "imageio");
        var target = directory.resolve("out." + input.extension());
        var warnings = new ArrayList<String>();
        var refused = false;
        var reader = reader(input.format());
        var writer = ImageIO.getImageWritersByFormatName(input.writer()).next();
        writer.addIIOWriteWarningListener((from, index, warning) -> warnings.add(warning));
        try (var in = ImageIO.createImageInputStream(source.toFile());
             var out = ImageIO.createImageOutputStream(target.toFile())) {
            reader.setInput(in);
            writer.setOutput(out);
            var count = reader.getNumImages(true);
            if (count == 1) {
                writer.write(null, new IIOImage(reader.read(0), null, reader.getImageMetadata(0)), null);
            } else {
                writer.prepareWriteSequence(reader.getStreamMetadata());
                for (var i = 0; i < count; i++) {
                    writer.writeToSequence(new IIOImage(reader.read(i), null, reader.getImageMetadata(i)), null);
                }
                writer.endWriteSequence();
            }
        } catch (IIOException refusal) {
            run.expect("written", false, "the writer refuses what the reader gives: " + refusal.getMessage());
            refused = true;
        } finally {
            reader.dispose();
            writer.dispose();
        }
        try {
            if (refused) {
                return;
            }
            run.measure("warnings", warnings);
            judge.compare(source, target, warnings);
        } finally {
            Files.delete(target);
            Files.delete(directory);
        }
    }

    /** Returns Smalt's reader of a format, or the JDK's where Smalt offers none. */
    private static ImageReader reader(String format) {
        var name = switch (format) {
            case "tiff" -> SmaltImageIo.TIFF;
            default -> format;
        };
        return ImageIO.getImageReadersByFormatName(name).next();
    }
}
