package com.github.auties00.smalt.harness.structured;

import com.github.auties00.smalt.harness.ways.Contents;
import com.github.auties00.smalt.harness.ways.SequenceTest;
import com.github.auties00.smalt.harness.ways.WaysTest;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.testkit.fuzz.FuzzMedia;
import com.github.auties00.smalt.testkit.harness.Albums;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.PlainPictures;
import com.github.auties00.smalt.testkit.harness.Stills;
import com.github.auties00.smalt.testkit.harness.Ways;

import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Picture files of the shared tables, stills, animations, pages and icons, in any width, opened in any way and read by
 * programs of operations.
 */
final class PictureDomain {
    private static final List<Stills.Image> IMAGES = Stream.concat(Stills.stills().stream(), Albums.cases().stream()
            .map(input -> input.input())).toList();

    static final Domain DOMAIN = new Domain("picture", List.of(
            new Field("image", IMAGES.stream().map(PictureDomain::name).toList()),
            // 300 is the width of the tables; the others are odd, or not whole blocks of any size
            Field.of("width", 300, 99, 102, 129, 151, 201, 258),
            Field.of("kind", "all", "way", "program", "judge"),
            new Field("open", Arrays.stream(Ways.Way.values()).map(Ways.Way::id).toList()),
            Field.upTo("seed", 256)), PictureDomain::settle, PictureDomain::run);

    private PictureDomain() {
        throw new AssertionError();
    }

    private static String name(Stills.Image image) {
        return image.format() + "/" + image.options();
    }

    private static Description settle(Description description) {
        var settled = description;
        if (!settled.get("kind").equals("way")) {
            settled = settled.with("open", 0);
        }
        return settled.get("kind").equals("program") ? settled : settled.with("seed", 0);
    }

    private static ImageFormat format(Stills.Image image) {
        return image.format().equals("apng") ? ImageFormat.PNG : ImageFormat.valueOf(image.format().toUpperCase(
                Locale.ROOT));
    }

    private static void run(Description description, Trial trial) throws Exception {
        var image = IMAGES.get(description.choice("image"));
        var file = Corpus.file(image.width(description.number("width")));
        switch (description.get("kind")) {
            case "way" -> trial.step("way", name(image), "ways", "image:" + name(image), run ->
                    WaysTest.pictures(run, file, image, List.of(
                    Ways.Way.values()[description.choice("open")])));
            case "program" -> trial.step("program", name(image), "ways", "image-sequence:" + name(image), run ->
                    SequenceTest.program(run, file, image.format(),
                    description.number("seed"), 6));
            case "judge" -> trial.step("judge", name(image), "ways", "image:" + name(image), run ->
                    PlainPictures.judge(run, file, image,
                    Contents.shown(file, image.options())));
            default -> trial.target("all", name(image), true, () -> FuzzMedia.image(format(image), Files
                    .readAllBytes(file)));
        }
    }
}
