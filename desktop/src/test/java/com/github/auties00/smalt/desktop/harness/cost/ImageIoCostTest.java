package com.github.auties00.smalt.desktop.harness.cost;

import com.github.auties00.smalt.desktop.imageio.SmaltImageIo;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.Meter;
import com.github.auties00.smalt.testkit.harness.Stills;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * What the ImageIO readers allocate to describe a picture, against a full read of it in the same JVM.
 */
@Tag("harness")
@Tag("harness-cost")
@DisplayName("Cost: describing pictures through ImageIO")
class ImageIoCostTest {
    private static final String REASON = "a twentieth of a full read: every format keeps its size, metadata and"
            + " thumbnails outside the coded pixels";

    @TestFactory
    @DisplayName("size, metadata and thumbnail count come without decoding the pixels")
    Stream<DynamicTest> describe() throws Exception {
        return Check.of(ImageIoCostTest.class).cases("imageio-describe", Stills.cases().stream()
                // the JDK reads these, and Smalt offers no reader of its own
                .filter(image -> !image.format().equals("png") && !image.format().equals("gif")).toList(), ImageIoCostTest::describe);
    }

    private static void describe(Stills.Image image, CaseRun run) throws Exception {
        var file = Corpus.file(image.width(Stills.LARGE));
        var probed = run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-show_entries",
                "stream=width,height", file.toString());
        var width = Integer.parseInt(Json.at(probed, "streams", 0, "width").toString());
        try (var meter = Meter.of(List.of())) {
            // the classes load, and their tables are built, before anything is measured
            allocated(meter, image, file, reader -> reader.read(0));
            var whole = allocated(meter, image, file, reader -> assertEquals(width, reader.read(0).getWidth()));
            run.measure("read", whole);
            run.atMost("size", allocated(meter, image, file, reader -> assertEquals(width, reader.getWidth(0))),
                    whole / 20, REASON);
            run.atMost("metadata", allocated(meter, image, file, reader ->
                    assertNotNull(reader.getImageMetadata(0))), whole / 20, REASON);
            run.atMost("thumbnails", allocated(meter, image, file, reader -> reader.getNumThumbnails(0)), whole / 20,
                    REASON);
        }
    }

    private static long allocated(Meter meter, Stills.Image image, Path file, Throwing.Consumer<ImageReader> operation)
            throws Exception {
        return meter.measure(() -> {
            try (var input = ImageIO.createImageInputStream(file.toFile())) {
                var reader = reader(image.format());
                try {
                    reader.setInput(input);
                    operation.accept(reader);
                } finally {
                    reader.dispose();
                }
            }
        }).allocated();
    }

    /** Returns Smalt's reader of a format, which the JDK's own reader shadows for some. */
    private static ImageReader reader(String format) {
        var name = switch (format) {
            case "jpeg" -> SmaltImageIo.JPEG;
            case "tiff" -> SmaltImageIo.TIFF;
            case "bmp" -> SmaltImageIo.BMP;
            default -> format;
        };
        var readers = ImageIO.getImageReadersByFormatName(name);
        while (readers.hasNext()) {
            var reader = readers.next();
            if (reader.getClass().getName().startsWith("com.github.auties00.smalt.")) {
                return reader;
            }
        }
        throw new IllegalStateException("Smalt has no reader named " + name);
    }
}
