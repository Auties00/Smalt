package com.github.auties00.smalt.harness.privacy;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.metadata.ImageMetadataEditor;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.ExifTool;
import com.github.auties00.smalt.testkit.harness.HasLocation;
import com.github.auties00.smalt.testkit.harness.Parts;
import com.github.auties00.smalt.testkit.harness.Pixels;
import com.github.auties00.smalt.testkit.harness.Planted;
import com.github.auties00.smalt.testkit.harness.RichImages;
import com.github.auties00.smalt.testkit.harness.RichRules;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * What the two removals leave in pictures that hold a place where a reader of the first Exif block and XMP packet does
 * not look: further images and pages, videos, trailers, thumbnails, nested resources and compressed text.
 */
@Tag("harness")
@Tag("harness-privacy")
@DisplayName("Privacy: places inside further parts of a picture")
class InsidePrivacyTest {
    /** The position planted in videos, and the one in Exif blocks and XMP packets. */
    private static final List<MakerNotes.Position> POSITIONS = List.of(new MakerNotes.Position(Planted.DEGREES[0],
            Planted.DEGREES[1]), new MakerNotes.Position(47 + 23 / 60.0 + 45.821 / 3600, 8 + 32 / 60.0 + 17.339 / 3600));

    @TestFactory
    @DisplayName("stripLocation removes the place of every part")
    Stream<DynamicTest> location() throws Exception {
        return Check.of(InsidePrivacyTest.class).cases("strip-location", cases(), (image, run) ->
                strip(image, run, false));
    }

    @TestFactory
    @DisplayName("stripAll removes the metadata of every part")
    Stream<DynamicTest> all() throws Exception {
        return Check.of(InsidePrivacyTest.class).cases("strip-all", cases(), (image, run) ->
                strip(image, run, true));
    }

    /** The pictures of the table, which have nothing listed that must stay, and those made for the owner's decisions. */
    private static List<Case<RichRules.Ruled>> cases() {
        return Stream.concat(RichImages.images().stream().map(image -> new RichRules.Ruled(image, List.of(), List.of(),
                true)), RichRules.images().stream()).map(ruled -> new Case<>(ruled.image().format(), ruled.image().name(),
                ruled)).toList();
    }

    /** Compares what an outside decoder makes of a picture before and after an edit. */
    private static void pixels(PrivacyJudge.Folder files, String name, Path original, PrivacyJudge.Outcome outcome)
            throws IOException {
        var before = Pixels.of(original);
        try {
            if (!Pixels.of(files.first(name)).equals(before)) {
                outcome.breaks("pixels", name + " (not the same samples)");
            }
        } catch (IllegalStateException refusal) {
            outcome.breaks("pixels", name + " (the decoder refuses it)");
        }
    }

    private static List<String> values(List<ExifTool.Tag> tags, String key) {
        return tags.stream().filter(tag -> tag.key().equals(key)).map(ExifTool.Tag::value).toList();
    }

    private static boolean tracks(List<ExifTool.Tag> tags) {
        return tags.stream().anyMatch(tag -> tag.group().startsWith("Track"));
    }

    /** Searches an edited file, and what it holds packed, for the place and the author. */
    private static void search(String name, byte[] edited, boolean all, PrivacyJudge.Outcome outcome)
            throws IOException {
        var packed = Packed.of(edited);
        outcome.whole(name, packed);
        var files = new ArrayList<>(packed.parts());
        files.addFirst(edited);
        // the positions, and behind them the made-up ones
        var wanted = new ArrayList<>(POSITIONS);
        POSITIONS.forEach(position -> wanted.addAll(MakerNotes.decoys(position)));
        for (var file : files) {
            var where = file == edited ? "" : " in a packed part";
            var forms = new ArrayList<>(Planted.placeIn(file));
            var found = MakerNotes.search(file, wanted);
            if (found.subList(0, POSITIONS.size()).stream().anyMatch(one -> !one.isEmpty())) {
                forms.add("the bytes of a position");
            }
            found.subList(POSITIONS.size(), wanted.size()).forEach(decoy -> outcome.chance(!decoy.isEmpty()));
            for (var form : forms) {
                outcome.breaks("bytes", form + where);
                outcome.holds(name);
            }
            if (all && Planted.authorIn(file)) {
                outcome.breaks("bytes", "author" + where);
            }
        }
    }

    private static void strip(RichRules.Ruled ruled, CaseRun run, boolean all) throws Exception {
        var image = ruled.image();
        var original = Files.readAllBytes(Corpus.file(image.recipe()));
        var noPlaces = PrivacyJudge.noPlaces();
        var outcome = new PrivacyJudge.Outcome();
        run.measure("has-location.asks", HasLocation.pictureWay());
        try (var files = new PrivacyJudge.Folder("inside")) {
            files.add("original", CameraPrivacyTest.extension(image.format()), original);
            var claims = new java.util.HashMap<String, Boolean>();
            try {
                var edited = all ? ImageMetadataEditor.stripAll(original) : ImageMetadataEditor.stripLocation(original);
                files.add("edited", CameraPrivacyTest.extension(image.format()), edited);
                claims.put("edited", HasLocation.inPicture(edited));
                var rebuilt = edited;
                if (image.format().equals("jxl-from-jpeg")) {
                    rebuilt = CameraPrivacyTest.rebuilt(edited, files.directory());
                    files.add("rebuilt", ".jpg", rebuilt);
                    claims.put("rebuilt", HasLocation.inPicture(rebuilt));
                }
                if (all) {
                    outcome.parts("edited", edited);
                    outcome.parts("edited", rebuilt);
                    var before = Parts.of(original).all();
                    var after = Parts.of(edited).all();
                    for (var part : ruled.parts()) {
                        if (!before.containsKey(part)) {
                            throw new IllegalStateException("the input has no part " + part);
                        }
                        if (!before.get(part).equals(after.get(part))) {
                            outcome.breaks("neighbour:" + part, "edited");
                        }
                    }
                } else {
                    outcome.unlisted("edited", edited);
                    outcome.unlisted("edited", rebuilt);
                }
                if (ruled.displayable()) {
                    pixels(files, "edited", files.first("original"), outcome);
                    if (rebuilt != edited) {
                        // the decoder of JPEG XL rounds in another way than that of JPEG: like is compared with like
                        pixels(files, "rebuilt", Files.write(files.directory().resolve("source.jpg"),
                                CameraPrivacyTest.rebuilt(original, files.directory())), outcome);
                    }
                }
                search("edited", edited, all, outcome);
                if (rebuilt != edited) {
                    search("rebuilt", rebuilt, all, outcome);
                }
            } catch (MediaException refusal) {
                if (!ruled.displayable()) {
                    // whoever does not know a part that a picture needs may refuse it, but not drop the part
                    run.measure("refused", CameraPrivacyTest.reason(refusal));
                    run.reached("kept-or-refused");
                    return;
                }
                outcome.refused.put(image.name(), CameraPrivacyTest.reason(refusal));
            }
            outcome.searched(true);
            outcome.reach(run);
            // every tag of every file, in one run of ExifTool
            var listed = files.tags(run);
            outcome.require("inside-readable", files.unread().contains("original") ? List.of() : files.unread());
            var places = PrivacyJudge.places(listed.get("original"));
            // ExifTool reads no broken packet and no thumbnail's metadata, the byte search nothing compressed
            if (image.place() && (places.isEmpty() && Planted.placeIn(original).isEmpty()
                    || Planted.placeIn(original).isEmpty() && !image.format().equals("jxl-from-jpeg")
                    && !image.name().equals("raw-profiles"))) {
                throw new IllegalStateException("the input does not hold the place it is made for: " + places.size()
                        + " tags, " + Planted.placeIn(original));
            }
            // a note with the city of a clock may be dropped, one without may not
            var clock = places.stream().anyMatch(tag -> tag.inMakerNote() && PrivacyJudge.isClockCity(tag.name()));
            for (var key : all ? List.<String>of() : ruled.tags()) {
                var before = values(listed.get("original"), key);
                if (before.isEmpty()) {
                    throw new IllegalStateException("the input has no tag " + key);
                }
                var note = listed.get("original").stream().anyMatch(tag -> tag.key().equals(key) && tag.inMakerNote());
                if (note && clock && listed.get("edited").stream().noneMatch(ExifTool.Tag::inMakerNote)) {
                    outcome.gaveUp(image.name());
                    continue;
                }
                claims.keySet().stream().filter(name -> !values(listed.get(name), key).equals(before))
                        .forEach(name -> outcome.breaks("neighbour:" + key, name));
            }
            if (!all && places.stream().anyMatch(tag -> !PrivacyJudge.isSetting(tag) && !noPlaces.contains(tag.key()))
                    && !HasLocation.inPicture(original)) {
                outcome.breaks("has-location.before", "original");
            }
            claims.forEach((name, claim) -> {
                // a video that is still there must still have its tracks
                if (tracks(listed.get("original")) && !tracks(listed.get(name)) && listed.get(name).stream().anyMatch(tag ->
                        tag.name().equals("MajorBrand") && tag.path().matches("(MP4|MOV).*"))) {
                    outcome.breaks("inside-readable", name);
                }
                if (PrivacyJudge.truncated(listed.get(name)) > PrivacyJudge.truncated(listed.get("original"))) {
                    outcome.breaks("inside-readable", name);
                }
                if (all) {
                    listed.get(name).stream().filter(tag -> !Structure.allows(tag)).forEach(tag -> outcome.breaks(
                            "identity:" + tag.key(), name));
                } else {
                    outcome.left(name, PrivacyJudge.places(listed.get(name)), claim, noPlaces);
                }
            });
        }
        if (all) {
            outcome.state(run, "bytes", "pixels");
        } else {
            outcome.state(run, "bytes", "pixels", "clock-city", "has-location.before", "has-location.after", "has-location.false-alarm");
        }
    }
}
