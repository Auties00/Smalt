package com.github.auties00.smalt.harness.cost;

import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.metadata.ImageMetadata;
import com.github.auties00.smalt.image.metadata.ImageMetadataEdit;
import com.github.auties00.smalt.image.metadata.ImageMetadataEditor;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.XmpPacket;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.container.CountingSource;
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

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What describing, editing and cropping a picture reads and allocates: a picture with 100 times the pixels has the same
 * metadata.
 */
@Tag("harness")
@Tag("harness-cost")
@DisplayName("Cost: picture metadata and regions")
class ImageCostTest {
    /** The bytes that hold the headers and the metadata of these files, with the buffers around them. */
    private static final long HEADERS = 1L << 20;

    /** The memory a parser may take to hold headers and metadata, and to write them again. */
    private static final long ALLOCATED = 4L << 20;

    /** The formats of which the README says that a region is decoded alone. */
    private static final Set<String> NATIVE_REGIONS = Set.of("jpeg", "tiff", "webp");

    @TestFactory
    @DisplayName("probing a picture reads its headers")
    Stream<DynamicTest> probe() throws Exception {
        return Check.of(ImageCostTest.class).cases("image-probe", Stills.cases(), (image, run) -> describe(image, run,
                Images::probe));
    }

    @TestFactory
    @DisplayName("reading the metadata of a picture leaves its pixels unread")
    Stream<DynamicTest> metadata() throws Exception {
        return Check.of(ImageCostTest.class).cases("image-metadata", Stills.cases(), (image, run) -> describe(image,
                run, ImageMetadata::read));
    }

    @TestFactory
    @DisplayName("editing the metadata of a picture copies its pixels once without holding them")
    Stream<DynamicTest> edits() throws Exception {
        return Check.of(ImageCostTest.class).cases("image-edit", Stills.cases(), ImageCostTest::edit);
    }

    @TestFactory
    @DisplayName("decoding a region allocates a small part of a full decode, where regions are native")
    Stream<DynamicTest> regions() throws Exception {
        return Check.of(ImageCostTest.class).cases("image-region", Stills.cases().stream()
                .filter(image -> NATIVE_REGIONS.contains(image.format())).toList(), ImageCostTest::region);
    }

    /** Has ffprobe confirm that a file is the picture its recipe names, and returns its bytes. */
    private static byte[] picture(Stills.Image image, int width, CaseRun run) throws Exception {
        var path = Corpus.file(image.width(width));
        var probed = run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-show_entries",
                "stream=width,height", path.toString());
        assertEquals(Integer.toString(width), Json.at(probed, "streams", 0, "width").toString());
        return Files.readAllBytes(path);
    }

    private static void describe(Stills.Image image, CaseRun run, Throwing.Consumer<MediaSource> operation)
            throws Exception {
        var grown = 0L;
        try (var meter = Meter.of(List.of())) {
            // the classes load, and build their tables, before anything is measured
            operation.accept(new CountingSource(picture(image, Stills.SMALL, run)));
            for (var width : new int[]{Stills.SMALL, Stills.LARGE}) {
                var source = new CountingSource(picture(image, width, run));
                var cost = meter.measure(() -> operation.accept(source));
                var name = width == Stills.SMALL ? "small" : "large";
                run.measure(name + ".file", source.size());
                run.atMost(name + ".bytes", source.bytes, HEADERS, "headers and metadata, without the pixels");
                run.atMost(name + ".allocated", cost.allocated(), ALLOCATED,
                        "headers and metadata, without the pixels");
                if (width == Stills.SMALL) {
                    grown = cost.allocated();
                } else {
                    // a parser that holds the file grows by its bytes, which the fixed budget could hide
                    run.atMost("growth.allocated", cost.allocated() - grown, source.size() / 10,
                            "a tenth of the file, beyond what the small picture needs");
                }
            }
        }
    }

    private static void edit(Stills.Image image, CaseRun run) throws Exception {
        var edit = image.format().equals("bmp")
                ? ImageMetadataEdit.builder().colorProfile(ColorProfile.displayP3()).build()
                : ImageMetadataEdit.builder().xmp(XmpPacket.empty().with(XmpPacket.DC, "title", "A title")).build();
        var grown = 0L;
        try (var meter = Meter.of(List.of())) {
            ImageMetadataEditor.apply(picture(image, Stills.SMALL, run), edit);
            for (var width : new int[]{Stills.SMALL, Stills.LARGE}) {
                var file = picture(image, width, run);
                var source = new CountingSource(file);
                var cost = meter.measure(() -> ImageMetadataEditor.apply(source,
                        MediaSink.of(OutputStream.nullOutputStream()), edit));
                var name = width == Stills.SMALL ? "small" : "large";
                run.measure(name + ".file", source.size());
                run.atMost(name + ".bytes", source.bytes, source.size() + 2 * HEADERS,
                        "the file once, and its headers and metadata before");
                run.atMost(name + ".allocated", cost.allocated(), 2 * ALLOCATED,
                        "the metadata read and written, and buffers");
                if (width == Stills.SMALL) {
                    grown = cost.allocated();
                } else {
                    run.atMost("growth.allocated", cost.allocated() - grown, source.size() / 10,
                            "a tenth of the file, beyond what the small picture needs");
                }
                // the edit measured is a real one
                var output = new ByteArrayOutputStream();
                ImageMetadataEditor.apply(new CountingSource(file), MediaSink.of(output), edit);
                var written = ImageMetadata.read(output.toByteArray());
                run.expect("edited", image.format().equals("bmp") ? written.iccProfile().isPresent()
                        : written.xmp().isPresent(), "the edit was not written");
            }
        }
    }

    private static void region(Stills.Image image, CaseRun run) throws Exception {
        var file = picture(image, Stills.LARGE, run);
        try (var meter = Meter.of(List.of())) {
            var whole = meter.measure(() -> Images.decode(new CountingSource(file)));
            var source = new CountingSource(file);
            var options = ImageDecoderOptions.builder().region(1500, 1000, 64, 64).build();
            var part = meter.measure(() -> assertEquals(64, Images.decode(source, options).picture().width()));
            run.measure("whole.allocated", whole.allocated());
            // the rows above the region, 4 bytes a pixel
            run.measure("held", file.length + whole.allocated() / 10 + 4L * Stills.LARGE * (1000 + 64));
            // a TIFF file names the place of every strip; the others are read up to the region
            run.atMost("bytes", source.bytes, HEADERS
                    + (image.format().equals("tiff") ? file.length / 10 : file.length),
                    image.format().equals("tiff") ? "a tenth of the file: the region crosses 3% of the rows"
                            : "the file once");
            run.atMost("allocated", part.allocated(), file.length + whole.allocated() / 10,
                    "the coded picture, and a tenth of a full decode: the region crosses 3% of the rows, and the"
                            + " rest is tables and buffers");
        }
    }
}
