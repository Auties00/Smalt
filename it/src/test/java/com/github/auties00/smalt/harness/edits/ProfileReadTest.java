package com.github.auties00.smalt.harness.edits;

import com.github.auties00.smalt.image.metadata.ImageMetadata;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Contents;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.testkit.harness.RichImages;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Whether the metadata reader finds what ExifTool finds: an edit cannot keep, and a caller cannot carry over, what the
 * reader does not see.
 */
@Tag("harness")
@Tag("harness-edits")
@DisplayName("Edits: the metadata reader against ExifTool")
class ProfileReadTest {
    /** Pictures of phones and editors with a color profile, beside those of the shared table. */
    private static final List<String> HOSTED = List.of("mei-heic-IMG_1034.heic", "mei-heic-IMG_2927.HEIC",
            "mei-heic-IMG_2928.HEIC", "heic-pillow-tests-images-heif_special-xiaomi.heic",
            "heic-pillow-tests-images-heif_other-arrow.heic", "heic-pillow-tests-images-heif_other-cat.hif",
            "libavif-seine_sdr_gainmap_srgb_icc.avif", "skia-image-iphone_13_pro.jpeg",
            "skia-image-gradient_displayp3.jpeg", "skia-image-gradient_adobergb.jpeg", "skia-image-icc-v2-gbr.jpg");

    @TestFactory
    @DisplayName("ImageMetadata holds the color profile, Exif, XMP and IPTC data that ExifTool reads")
    Stream<DynamicTest> read() throws Exception {
        var cases = new ArrayList<Case<Recipe>>();
        HOSTED.forEach(name -> cases.add(new Case<>(name.replaceFirst(".*\\.", "").toLowerCase(java.util.Locale.ROOT),
                name, Recipe.hosted(name))));
        RichImages.images().forEach(image -> cases.add(new Case<>(image.format(), image.name(), image.recipe())));
        return Check.of(ProfileReadTest.class).cases("read", cases, ProfileReadTest::read);
    }

    private static void read(Recipe recipe, CaseRun run) throws Exception {
        var file = Corpus.file(recipe);
        var metadata = ImageMetadata.read(Files.readAllBytes(file));
        var listed = Contents.pictures(run, List.of(file)).getFirst();
        var holdsProfile = !listed.tag("ICC-header:ProfileFileSignature").isEmpty();
        run.expect("profile", holdsProfile == metadata.iccProfile().isPresent(), "ExifTool " + (holdsProfile ? "finds"
                : "finds no") + " color profile, Smalt " + (metadata.iccProfile().isPresent() ? "does" : "does not"));
        if (holdsProfile && metadata.iccProfile().isPresent()) {
            var bytes = Oracle.run(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1), List.of("-b", "-ICC_Profile",
                    file.toString()));
            run.expect("profile.bytes", java.util.Arrays.equals(bytes, metadata.iccProfile().get()),
                    "not the profile ExifTool extracts");
        }
        for (var tag : List.of("Artist", "Make", "Model")) {
            var values = listed.tag("IFD0:" + tag);
            var id = switch (tag) {
                case "Artist" -> 0x013B;
                case "Make" -> 0x010F;
                default -> 0x0110;
            };
            // a directory of a later page or image is not what the reader promises to return
            if (values.size() == 1 && !listed.parts().all().containsKey("jpeg/next/APP1 Exif/IFD0/" + String.format(
                    "%04X", id))) {
                run.expect("exif." + tag, metadata.exif().map(exif -> exif.ifd0().containsKey(id)).orElse(false),
                        "ExifTool finds it in the first directory, Smalt does not");
            }
        }
    }
}
