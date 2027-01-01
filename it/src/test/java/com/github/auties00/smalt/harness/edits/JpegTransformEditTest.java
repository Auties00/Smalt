package com.github.auties00.smalt.harness.edits;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.jpeg.JpegTransforms;
import com.github.auties00.smalt.image.jxl.JxlDecoder;
import com.github.auties00.smalt.image.jxl.JxlEncoder;
import com.github.auties00.smalt.image.ops.Region;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.MemoryMediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Contents;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Parts;
import com.github.auties00.smalt.testkit.harness.Planted;
import com.github.auties00.smalt.testkit.harness.RichImages;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

/** What the lossless transforms of a JPEG change besides the picture they are asked to turn, cut or code again. */
@Tag("harness")
@Tag("harness-edits")
@DisplayName("Edits: the lossless transforms of a JPEG")
class JpegTransformEditTest {
    /**
     * The coded picture, with the JFIF header, which a coder writes itself: jpegtran too adds one to a picture that has
     * neither it nor an Exif block. ExifTool compares what a header says that was there. The picture: quantization and
     * Huffman tables, frame and scan headers, restart intervals and scans.
     */
    private static final String CODED = "jpeg(/next)*/((C|D)[0-9A-F]|scan|APP0 JFIF)";

    /** The thumbnail of the Exif block shows the picture, so it is transformed too. */
    private static final String THUMBNAIL = "jpeg(/next)*/APP1 Exif/IFD1/.*";

    /** The lengths of the images after the first are in the index and in the container directory of the XMP packet. */
    private static final String DIRECTORY = "jpeg/(MPF/.*|APP1 http://ns.adobe.com/xap/1.0/)";

    private static final String TAGS = "Google:GainMapImage|(File|IFD1):.*|MPF\\d*:.*|MPImage\\d:.*"
            + "|XMP-GContainer:ContainerDirectoryItemLength|XMP-x:XMPToolkit|JPEG:.*|.*:(ThumbnailImage|PreviewImage"
            + "|ExifImageWidth|ExifImageHeight)";

    /**
     * A transform with what it changes besides the coded picture, and the options with which jpegtran does the same; none
     * where that depends on the file.
     */
    private record Transform(String name, Operation operation, String parts, String tags, List<String> jpegtran) {
    }

    @FunctionalInterface
    private interface Operation {
        byte[] apply(MemoryMediaSource source) throws MediaException, InterruptedException;
    }

    private static final List<Transform> TRANSFORMS = List.of(
            new Transform("rotate", source -> JpegTransforms.rotate(source, 90), THUMBNAIL + "|" + DIRECTORY
                    + "|jpeg(/next)*/APP1 Exif/IFD0-Exif/A00[23]", TAGS, List.of("-rotate", "90", "-trim")),
            new Transform("flip", JpegTransforms::flipVertical, THUMBNAIL + "|" + DIRECTORY, TAGS, List.of("-flip",
                    "vertical", "-trim")),
            new Transform("crop", source -> JpegTransforms.crop(source, new Region(0, 0, 32, 32)), THUMBNAIL + "|"
                    + DIRECTORY + "|jpeg(/next)*/APP1 Exif/IFD0-Exif/A00[23]", TAGS, List.of("-crop", "32x32+0+0")),
            new Transform("progressive", JpegTransforms::progressive, THUMBNAIL + "|" + DIRECTORY, TAGS,
                    List.of("-progressive")),
            new Transform("sequential", JpegTransforms::sequential, THUMBNAIL + "|" + DIRECTORY, TAGS,
                    List.of("-optimize")),
            new Transform("orient", JpegTransforms::autoOrient, THUMBNAIL + "|" + DIRECTORY
                    + "|jpeg(/next)*/APP1 Exif/(IFD0/0112|IFD0-Exif/A00[23])", TAGS + "|IFD0:Orientation", List.of()));

    private static List<RichImages.Rich> pictures() {
        return RichImages.images().stream().filter(image -> image.format().equals("jpeg")).toList();
    }

    @TestFactory
    @DisplayName("a transform keeps every part of the file that is not the picture")
    Stream<DynamicTest> transforms() throws Exception {
        return Check.of(JpegTransformEditTest.class).cases("transform", pictures().stream().map(image -> new Case<>(
                "jpeg", image.name(), image)).toList(), (image, run) -> {
            var original = Files.readAllBytes(Corpus.file(image.recipe()));
            // what is not a picture of the file is not the transform's business: found by its own bytes, which no
            // parser of a trailer has to agree with
            var video = Planted.indexOf(original, "ftyp".getBytes(StandardCharsets.US_ASCII), 8);
            var directory = Files.createTempDirectory(Scratch.directory("edits"), "transform");
            try {
                var files = new ArrayList<>(List.of(Files.write(directory.resolve("original.jpg"), original)));
                // a crop documents that it leaves out images, and what follows them, that it cannot cut at whole pixels
                var transforms = TRANSFORMS.stream().filter(transform -> !transform.name().equals("crop")
                        || !Parts.of(original).all().containsKey("jpeg/next/SOI")).toList();
                for (var transform : transforms) {
                    var transformed = transform.operation().apply(MediaSource.of(original));
                    if (video >= 0) {
                        run.expect(transform.name() + "/video", Planted.indexOf(transformed, Arrays.copyOfRange(
                                original, video - 4, original.length), 0) >= 0, "the video of the motion photo is gone");
                    }
                    files.add(Files.write(directory.resolve(transform.name() + ".jpg"), transformed));
                }
                var contents = Contents.pictures(run, files);
                for (var i = 0; i < transforms.size(); i++) {
                    var header = contents.getFirst().tag("JFIF:JFIFVersion").isEmpty();
                    contents.getFirst().sameBut(run, contents.get(i + 1), Contents.Declared.of(CODED + "|"
                            + transforms.get(i).parts(), transforms.get(i).tags() + (header ? "|JFIF:.*" : ""), ""),
                            transforms.get(i).name(), "");
                    var parts = Parts.of(Files.readAllBytes(files.get(i + 1))).all().keySet();
                    // Exif 2.3, 4.5.4: the Exif block is the first segment, and jpegtran leaves it there
                    run.expect(transforms.get(i).name() + "/header", !header || !parts.contains("jpeg/APP0 JFIF")
                            || parts.stream().noneMatch(part -> part.startsWith("jpeg/APP1 Exif")),
                            "a JFIF header before the Exif block that was first");
                    described(contents.getFirst(), contents.get(i + 1), transforms.get(i), image.name(), run);
                }
            } finally {
                Folders.delete(directory);
            }
        });
    }

    /** Judges what a transform declares that it changes: the picture by jpegtran, and what the Exif block says of it. */
    private static void described(Contents before, Contents after, Transform transform, String image, CaseRun run)
            throws java.io.IOException {
        var turned = image.equals("orientation-6");
        if (transform.name().equals("orient")) {
            var orientation = after.tag("IFD0:Orientation");
            run.expect("orient/orientation", orientation.isEmpty() || orientation.equals(List.of("1")),
                    "the picture is turned and the Exif block still says " + orientation);
        }
        var options = transform.name().equals("orient") ? turned ? List.of("-rotate", "90", "-trim")
                : List.of("-optimize")
                : transform.jpegtran();
        // the other pictures of the table have no orientation, or one that says upright
        if (!transform.name().equals("orient") || turned
                || before.tag("IFD0:Orientation").stream().allMatch("1"::equals)) {
            var expected = before.file().resolveSibling("jpegtran.jpg");
            var arguments = new ArrayList<>(options);
            arguments.addAll(List.of("-copy", "none", "-outfile", expected.toString(), before.file().toString()));
            Oracle.run(Oracle.Tool.JPEGTRAN, Duration.ofMinutes(1), arguments);
            var samples = decoded(after.file());
            run.expect(transform.name() + "/pixels", Arrays.equals(decoded(expected), samples),
                    "not the samples of jpegtran's picture");
            if (List.of("rotate", "flip", "crop").contains(transform.name()) && Arrays.equals(decoded(before.file()),
                    samples)) {
                throw new IllegalStateException("djpeg gives the same samples for a picture and the turned one");
            }
            if (turned && !transform.name().equals("crop")) {
                thumbnail(before.file(), after.file(), options, transform.name(), run);
            }
        }
        for (var side : List.of("Width", "Height")) {
            var exif = before.tag("ExifIFD:ExifImage" + side);
            var real = before.tag("File:Image" + side);
            if (!exif.isEmpty() && exif.getFirst().equals(real.getFirst())) {
                run.expect(transform.name() + "/exif-size", after.tag("ExifIFD:ExifImage" + side).equals(List.of(
                        after.tag("File:Image" + side).getFirst())), "the Exif block gives the " + side + " "
                        + after.tag("ExifIFD:ExifImage" + side) + " of a picture of " + after.tag("File:Image" + side));
            }
        }
    }

    /** Compares the thumbnail of the Exif block with what jpegtran makes of the original's. */
    private static void thumbnail(java.nio.file.Path before, java.nio.file.Path after, List<String> options, String name,
                                  CaseRun run) throws java.io.IOException {
        var files = new ArrayList<java.nio.file.Path>();
        for (var file : List.of(before, after)) {
            files.add(Files.write(file.resolveSibling("thumbnail-" + files.size() + ".jpg"), Oracle.run(
                    Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1), List.of("-b", "-ThumbnailImage", file.toString()))));
        }
        var expected = before.resolveSibling("thumbnail.jpg");
        var arguments = new ArrayList<>(options);
        arguments.addAll(List.of("-copy", "none", "-outfile", expected.toString(), files.getFirst().toString()));
        Oracle.run(Oracle.Tool.JPEGTRAN, Duration.ofMinutes(1), arguments);
        run.expect(name + "/thumbnail", Files.size(files.getLast()) > 0 && Arrays.equals(decoded(expected), decoded(
                files.getLast())), "the thumbnail is not turned as the picture is");
    }

    private static byte[] decoded(java.nio.file.Path jpeg) throws java.io.IOException {
        var samples = Oracle.run(Oracle.Tool.DJPEG, Duration.ofMinutes(1), List.of("-dct", "int", jpeg.toString()));
        if (samples.length < 100 || samples[0] != 'P' || samples[1] != '5' && samples[1] != '6') {
            throw new IllegalStateException("djpeg gives no picture of " + jpeg.getFileName());
        }
        return samples;
    }

    @TestFactory
    @DisplayName("a JPEG comes back byte for byte from JPEG XL, by Smalt's decoder and by libjxl's")
    Stream<DynamicTest> recompression() throws Exception {
        return Check.of(JpegTransformEditTest.class).cases("recompress", pictures().stream().map(image ->
                new Case<>("jpeg", image.name(), image)).toList(), (image, run) -> {
            var original = Files.readAllBytes(Corpus.file(image.recipe()));
            var compressed = JxlEncoder.recompressJpeg(MediaSource.of(original));
            var rebuilt = JxlDecoder.reconstructJpeg(MediaSource.of(compressed));
            run.expect("rebuilt.smalt", rebuilt.isPresent() && Arrays.equals(original, rebuilt.get()),
                    "not the same bytes");
            var directory = Files.createTempDirectory(Scratch.directory("edits"), "recompress");
            try {
                var source = Files.write(directory.resolve("a.jxl"), compressed);
                var target = directory.resolve("a.jpg");
                // djxl speaks on standard error, and decodes the pixels where it cannot rebuild the file
                Oracle.assume(Oracle.Tool.DJXL);
                var result = Oracle.execute(Oracle.Tool.DJXL, Duration.ofMinutes(1), null, List.of(source.toString(),
                        target.toString()));
                if (result.exitCode() != 0 || !result.stderr().contains("econstructed to JPEG")) {
                    throw new IllegalStateException("djxl did not rebuild the JPEG: " + result.stderr());
                }
                run.measure("judge", "djxl");
                run.expect("rebuilt.djxl", Arrays.equals(original, Files.readAllBytes(target)), "not the same bytes");
            } finally {
                Folders.delete(directory);
            }
        });
    }
}
