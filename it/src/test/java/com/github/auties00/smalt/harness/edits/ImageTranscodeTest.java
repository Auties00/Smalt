package com.github.auties00.smalt.harness.edits;

import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Survival;
import com.github.auties00.smalt.transcode.ImageTranscodeOptions;
import com.github.auties00.smalt.transcode.MetadataMode;
import com.github.auties00.smalt.transcode.Transcoder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/** Which metadata survives the image transcode that is asked to keep it. */
@Tag("harness")
@Tag("harness-edits")
@DisplayName("Edits: writing a picture in another format")
class ImageTranscodeTest {
    private record Input(Survival.Source source, ImageFormat format) {
    }

    @TestFactory
    @DisplayName("the metadata of a picture survives a transcode that keeps it")
    Stream<DynamicTest> transcode() throws Exception {
        var cases = new ArrayList<Case<Input>>();
        for (var source : Survival.sources()) {
            for (var format : List.of(ImageFormat.JPEG, ImageFormat.PNG, ImageFormat.WEBP, ImageFormat.TIFF,
                    ImageFormat.JXL, ImageFormat.AVIF, ImageFormat.HEIC, ImageFormat.BMP, ImageFormat.GIF)) {
                cases.add(new Case<>(format.name().toLowerCase(Locale.ROOT), "from-" + source.name(), new Input(source,
                        format)));
            }
        }
        return Check.of(ImageTranscodeTest.class).cases("transcode-image", cases, (input, run) -> {
            var source = Corpus.file(input.source().recipe());
            var directory = Files.createTempDirectory(Scratch.directory("edits"), "transcode");
            try {
                var target = directory.resolve("out." + input.format().name().toLowerCase(Locale.ROOT));
                Transcoder.transcodeImage(source, target, ImageTranscodeOptions.builder().format(input.format())
                        .metadata(MetadataMode.KEEP).build());
                Survival.compare(run, source, target);
            } finally {
                Folders.delete(directory);
            }
        });
    }
}
