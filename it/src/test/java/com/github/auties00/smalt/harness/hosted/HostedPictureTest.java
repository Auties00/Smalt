package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.testkit.harness.ExifTool;
import com.github.auties00.smalt.image.metadata.ImageMetadataEditor;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.Skip;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

/** The hosted pictures of other makers look as in the decoder of their format, on every way to them. */
@Tag("harness")
@Tag("harness-hosted")
@DisplayName("Hosted pictures")
class HostedPictureTest {
    @TestFactory
    @DisplayName("pictures of every format")
    Stream<DynamicTest> pictures() throws Exception {
        return Check.of(HostedPictureTest.class).cases("image", PictureSet.cases(), (shot, run) -> PictureSet.judge(run, shot));
    }

    /** HEIC files of Samsung phones, which keep the time and the country behind the picture. */
    private static final List<String> PHONES = List.of("heic-pillow-tests-images-heif_special-200MP.heic",
            "heic-pillow-tests-images-heif_special-aux_YCbCr.heic", "mei-heic-Issue_487.heic");

    @TestFactory
    @DisplayName("the trailer of Samsung behind a JPEG goes with the metadata")
    Stream<DynamicTest> trailers() throws Exception {
        return Check.of(HostedPictureTest.class).cases("trailer", PHONES.stream().map(name -> new Case<>("jpeg", name, name)).toList(), (name, run) -> {
            // no hosted JPEG has one, so the block that a phone wrote into HEIC, which is the same, goes behind a JPEG as the phone puts it there
            var source = Files.readAllBytes(Conformance.vector(name));
            var block = Beside.of(source).stream().filter(region -> region.name().equals("sefd")).findFirst().orElseThrow();
            var picture = Files.readAllBytes(Conformance.vector("c2pa-c2patool-input.jpg"));
            var file = Arrays.copyOf(picture, picture.length + block.end() - block.start());
            System.arraycopy(source, block.start(), file, picture.length, block.end() - block.start());
            var directory = Files.createTempDirectory(Scratch.directory("hosted"), "trailer");
            var whole = Files.write(directory.resolve("whole.jpg"), file);
            run.measure("exiftool", ExifTool.list(run, List.of(whole), "-MCCData", "-Samsung:TimeStamp"));
            Skip.unless(Beside.of(file).stream().anyMatch(region -> region.name().equals("SEFT")), "input:no-trailer", "the block is no trailer");
            for (var all : new boolean[]{false, true}) {
                var rule = all ? "strip-all" : "strip-location";
                var stripped = all ? ImageMetadataEditor.stripAll(file) : ImageMetadataEditor.stripLocation(file);
                PictureSet.camera(run, rule, file, stripped, all);
                var tags = ExifTool.list(run, List.of(Files.write(directory.resolve(rule + ".jpg"), stripped)), "-MCCData").values();
                run.expect(rule + ".exiftool", tags.stream().flatMap(List::stream).noneMatch(tag -> tag.name().equals("MCCData")),
                        "ExifTool still reads the country: " + tags);
            }
        });
    }
}
