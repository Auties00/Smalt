package com.github.auties00.smalt.harness.privacy;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.metadata.TagWriteOptions;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.ExifTool;
import com.github.auties00.smalt.testkit.harness.HasLocation;
import com.github.auties00.smalt.testkit.harness.Planted;
import com.github.auties00.smalt.testkit.harness.RichMedia;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.util.List;
import java.util.stream.Stream;

/**
 * What {@link TagEditor#stripLocation} leaves in audio and video files that hold a place, in their tags or in a track:
 * the route a camera logs (gpmd, camm) and texts with a position must go too, and hasLocation must report them.
 */
@Tag("harness")
@Tag("harness-privacy")
@DisplayName("Privacy: the tags of audio and video files")
public class MediaPrivacyTest {
    private static final MakerNotes.Position POSITION = new MakerNotes.Position(Planted.DEGREES[0], Planted.DEGREES[1]);

    @TestFactory
    @DisplayName("stripLocation leaves no tag that names a place, and hasLocation agrees with ExifTool")
    Stream<DynamicTest> location() throws Exception {
        return Check.of(MediaPrivacyTest.class).cases("strip-media-location", RichMedia.cases(RichMedia.places(
                ExifTool.known().stream().filter(tag -> PrivacyJudge.isPlace(tag.group(), tag.category(), tag.name()))
                        .toList())),
                MediaPrivacyTest::strip);
    }

    /** {@return the first, the middle and the last of the positions a camera logged on its way, for the full search} */
    private static List<MakerNotes.Position> some(List<MakerNotes.Position> way) {
        return List.of(way.getFirst(), way.get(way.size() / 2), way.getLast()).stream().distinct().toList();
    }

    /** Searches an edited file, or something it holds packed, for the place, and for made-up routes. */
    private static void search(byte[] file, String where, List<MakerNotes.Position> way, PrivacyJudge.Outcome outcome) {
        var forms = new java.util.ArrayList<>(Planted.placeIn(file));
        var positions = some(way);
        var wanted = new java.util.ArrayList<>(positions);
        wanted.addAll(MakerNotes.decoys(positions.getFirst()));
        var found = MakerNotes.search(file, wanted);
        if (found.subList(0, positions.size()).stream().anyMatch(one -> !one.isEmpty())
                || !MakerNotes.route(file, way).isEmpty()) {
            forms.add("the bytes of a position");
        }
        found.subList(positions.size(), wanted.size()).forEach(decoy -> outcome.chance(!decoy.isEmpty()));
        // the whole route, moved to four other places
        var moved = way.stream().map(MakerNotes::decoys).toList();
        for (var i = 0; i < moved.getFirst().size(); i++) {
            var shift = i;
            outcome.chance(!MakerNotes.route(file, moved.stream().map(decoys -> decoys.get(shift)).toList()).isEmpty());
        }
        for (var form : forms) {
            outcome.breaks("bytes", form + where);
            outcome.holds("edited");
        }
    }

    private static void strip(RichMedia.Rich media, CaseRun run) throws Exception {
        var file = Corpus.file(media.recipe());
        if (!judge(run, media.name(), file, original -> TagEditor.stripLocation(original, TagWriteOptions.defaults()))) {
            throw new IllegalStateException("the input holds no place");
        }
    }

    /** Removes the places of a file. */
    @FunctionalInterface
    public interface Strip {
        byte[] apply(byte[] original) throws Exception;
    }

    /**
     * States that no place is left in a file whose places were removed, and that Smalt says of it before and after whether
     * it holds one.
     *
     * @param run the run
     * @param name the name of the file, which for a file of a GoPro starts with {@link RichMedia#GOPRO}; the places of
     *        others are those of {@link Planted}
     * @param file the file
     * @param strip removes the places
     * @return whether the file holds a place at all; if not, only what Smalt says of it was judged
     */
    public static boolean judge(CaseRun run, String name, java.nio.file.Path file, Strip strip) throws Exception {
        var original = Files.readAllBytes(file);
        var extension = file.getFileName().toString().replaceFirst(".*\\.", ".");
        boolean any;
        var noPlaces = PrivacyJudge.noPlaces();
        var outcome = new PrivacyJudge.Outcome();
        run.measure("has-location.asks", HasLocation.way());
        try (var files = new PrivacyJudge.Folder("media")) {
            files.add("original", extension, original);
            var output = new byte[1][];
            var claims = new java.util.ArrayList<Boolean>();
            var said = new Boolean[1];
            try {
                said[0] = HasLocation.inMedia(original);
                var edited = strip.apply(original);
                files.add("edited", extension, edited);
                output[0] = edited;
                claims.add(HasLocation.inMedia(edited));
            } catch (MediaException refusal) {
                outcome.refused.put(name, CameraPrivacyTest.reason(refusal));
            }
            var listed = files.tags(run, PrivacyJudge.PLACES);
            var places = PrivacyJudge.places(listed.get("original")).stream().filter(tag -> !noPlaces.contains(
                    tag.key())).toList();
            var planted = new java.util.ArrayList<>(Planted.placeIn(original));
            var way = name.startsWith(RichMedia.GOPRO) ? MakerNotes.positions(places) : List.of(POSITION);
            if (way.isEmpty()) {
                throw new IllegalStateException("ExifTool reads no position in the input");
            }
            var positions = some(way);
            var logged = MakerNotes.route(original, way);
            var held = !logged.isEmpty();
            for (var position : positions) {
                held = held || !MakerNotes.search(original, position).isEmpty();
            }
            if (held) {
                planted.add("the bytes of a position");
            }
            if (output[0] != null) {
                search(output[0], "", way, outcome);
                var packed = Packed.of(output[0]);
                outcome.whole("edited", packed);
                for (var content : packed.parts()) {
                    search(content, " in a packed part", way, outcome);
                }
            }
            outcome.searched(held);
            outcome.reach(run);
            run.measure("tags", places.stream().map(ExifTool.Tag::key).distinct().toList());
            run.measure("bytes", planted);
            if (way.size() > 1) {
                run.measure("positions of the route", way.size());
                run.measure("positions of the route found in the bytes of the original", logged.size());
            }
            any = !places.isEmpty() || !planted.isEmpty();
            // a file that is refused says nothing
            if (said[0] != null && any != said[0]) {
                outcome.breaks(any ? "has-location.before" : "has-location.false-alarm", "original");
            }
            claims.forEach(claim -> outcome.left("edited", PrivacyJudge.places(listed.get("edited")), claim, noPlaces));
        }
        outcome.state(run, "bytes", "has-location.before", "has-location.after", "has-location.false-alarm");
        return any;
    }
}
