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
    /** The bytes that hold the headers and the metadata of these files, with the buffers around them. */
    private static final long HEADERS = 1L << 20;

    private static final String REASON = "a twentieth of a full read: every format keeps its size, metadata and"
            + " thumbnails outside the coded pixels";

    @TestFactory
    @DisplayName("size, metadata and thumbnail count come without decoding the pixels")
    Stream<DynamicTest> describe() throws Exception {
        return Check.of(ImageIoCostTest.class).cases("imageio-describe", Stills.cases().stream()
                // the JDK reads these, and Smalt offers no reader of its own
                .filter(image -> !image.format().equals("png") && !image.format().equals("gif")).toList(),
                ImageIoCostTest::describe);
    }

    private static void describe(Stills.Image image, CaseRun run) throws Exception {
        var file = Corpus.file(image.width(Stills.LARGE));
        var probed = run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-show_entries",
                "stream=width,height", file.toString());
        var width = Integer.parseInt(Json.at(probed, "streams", 0, "width").toString());
        try (var meter = Meter.of(List.of())) {
            // the classes load, and their tables are built, before anything is measured
            cost(meter, image, file, reader -> reader.read(0));
            var whole = cost(meter, image, file, reader -> assertEquals(width, reader.read(0).getWidth())).allocated();
            run.measure("read", whole);
            judge(run, "size", cost(meter, image, file, reader -> assertEquals(width, reader.getWidth(0))), whole);
            judge(run, "metadata", cost(meter, image, file, reader -> assertNotNull(reader.getImageMetadata(0))),
                    whole);
            judge(run, "thumbnails", cost(meter, image, file, reader -> reader.getNumThumbnails(0)), whole);
        }
    }

    private static void judge(CaseRun run, String name, Meter.Cost cost, long whole) {
        run.atMost(name, cost.allocated(), whole / 20, REASON);
        run.atMost(name + ".bytes", cost.fileRead(), HEADERS, "headers and metadata, without the pixels");
    }

    private static Meter.Cost cost(Meter meter, Stills.Image image, Path file, Throwing.Consumer<ImageReader> operation)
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
        });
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
