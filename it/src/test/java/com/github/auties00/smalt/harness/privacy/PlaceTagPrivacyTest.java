package com.github.auties00.smalt.harness.privacy;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.metadata.ImageMetadataEditor;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.ExifTool;
import com.github.auties00.smalt.testkit.harness.HasLocation;
import com.github.auties00.smalt.testkit.harness.Planted;
import com.github.auties00.smalt.testkit.harness.RichImages;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * One picture for every tag that ExifTool can write into it and that is about a place, by ExifTool's own list of tags:
 * the list of what a removal must find does not come from Smalt.
 */
@Tag("harness")
@Tag("harness-privacy")
@DisplayName("Privacy: every tag that is about a place")
class PlaceTagPrivacyTest {
    private static final List<String> FORMATS = List.of("jpeg", "png", "webp", "tiff", "heic", "avif", "gif", "jxl",
            "jxl-from-jpeg");

    /** The kinds of metadata ExifTool writes into pictures; the others are those of video and of its own format. */
    private static final Set<String> TYPES = Set.of("EXIF", "IPTC", "XMP", "Photoshop");

    /**
     * A structure ExifTool writes only by its fields, which are tested, the time of a position, and the list of the keys
     * of GeoTIFF, which must fit together and are tested with a file made for them.
     */
    private static final Set<String> UNTESTED = Set.of("XMP-dwc:DCTermsLocation", "GPS:GPSTimeStamp",
            "IFD0:GeoTiffDirectory");

    /** The kinds of metadata ExifTool writes into each format. */
    private static boolean holds(String format, String type) {
        return switch (type) {
            case "XMP" -> true;
            case "EXIF" -> !format.equals("gif");
            case "IPTC" -> List.of("jpeg", "png", "tiff").contains(format);
            default -> List.of("jpeg", "tiff").contains(format);
        };
    }

    /** What to write, by the type ExifTool gives the tag: the first value it accepts is the one that is tested. */
    private static List<String> values(ExifTool.Known tag) {
        if (tag.format().matches("(int|rational|float|double|real|integer).*")) {
            return List.of("47.38461", "43", "43 44", "43 44 45", "43 44 45 46 47 48", "43 44 45 46 47 48 49 50 51 52 53 54 55 56"
                    + " 57 58");
        }
        return List.of(Planted.CITY, "47.38461", "ZQX", "N", "T", "K", "43", "2021:03:04 05:06:07", "{LocationName="
                + Planted.CITY + "}");
    }

    @TestFactory
    @DisplayName("stripLocation removes each of them")
    Stream<DynamicTest> tags() throws Exception {
        return Check.of(PlaceTagPrivacyTest.class).cases("strip-location", FORMATS.stream()
                .map(format -> new Case<>(format, "every-place-tag", format)).toList(), PlaceTagPrivacyTest::tags);
    }

    private static void tags(String format, CaseRun run) throws Exception {
        var noPlaces = PrivacyJudge.noPlaces();
        var wanted = new LinkedHashMap<String, ExifTool.Known>();
        for (var tag : ExifTool.known()) {
            if (tag.writable() && TYPES.contains(tag.type()) && PrivacyJudge.isPlace(tag.group(),
                    tag.category(), tag.name())) {
                wanted.putIfAbsent(tag.group() + ":" + tag.name(), tag);
            }
        }
        run.measure("tags", wanted.size());
        run.measure("has-location.asks", HasLocation.pictureWay());
        var outcome = new PrivacyJudge.Outcome();
        try (var before = new PrivacyJudge.Folder("tags"); var after = new PrivacyJudge.Folder("tags")) {
            var files = files(format, wanted, before.directory(), run);
            for (var file : files.entrySet()) {
                before.add(file.getKey(), CameraPrivacyTest.extension(format), file.getValue());
            }
            var held = before.tags(run, PrivacyJudge.PLACES);
            var absent = new TreeSet<>(wanted.keySet());
            var claims = new LinkedHashMap<String, Boolean>();
            for (var file : files.entrySet()) {
                var name = file.getKey();
                var places = PrivacyJudge.places(held.get(name));
                if (places.isEmpty()) {
                    continue;
                }
                absent.remove(name);
                try {
                    if (!HasLocation.inPicture(file.getValue()) && places.stream()
                            .anyMatch(tag -> !noPlaces.contains(tag.key()))) {
                        outcome.breaks("has-location.before", name);
                    }
                    var edited = ImageMetadataEditor.stripLocation(file.getValue());
                    claims.put(name, HasLocation.inPicture(edited));
                    after.add(name, CameraPrivacyTest.extension(format), edited);
                    if (format.equals("jxl-from-jpeg")) {
                        after.add(name + " rebuilt", ".jpg", CameraPrivacyTest.rebuilt(edited, after.directory()));
                        claims.put(name + " rebuilt", HasLocation.inPicture(Files.readAllBytes(after.first(name + " rebuilt"))));
                    }
                    var city = Planted.CITY.getBytes(StandardCharsets.UTF_8);
                    outcome.unlisted(name, edited);
                    var packed = Packed.of(edited);
                    outcome.whole(name, packed);
                    if (!noPlaces.contains(name) && (Planted.indexOf(edited, city, 0) >= 0 || packed.parts().stream()
                            .anyMatch(content -> Planted.indexOf(content, city, 0) >= 0))) {
                        outcome.breaks("bytes", name);
                        outcome.holds(name);
                    }
                } catch (MediaException refusal) {
                    outcome.refused.put(name, CameraPrivacyTest.reason(refusal));
                }
            }
            after.tags(run, PrivacyJudge.PLACES).forEach((name, tags) -> outcome.left(name,
                    PrivacyJudge.places(tags), claims.get(name), noPlaces));
            // what a format has no place for, and two tags that need a value of their own kind
            absent.removeIf(tag -> UNTESTED.contains(tag) || !holds(format, wanted.get(tag).type()));
            outcome.require("tested", absent);
            run.measure("tags tested", files.size());
        }
        outcome.state(run, "bytes", "has-location.before", "has-location.after", "has-location.false-alarm");
    }

    /** Makes the file of each tag; one ExifTool cannot write has none. */
    private static Map<String, byte[]> files(String format, Map<String, ExifTool.Known> tags, Path directory,
                                             CaseRun run) throws Exception {
        var recompress = format.equals("jxl-from-jpeg");
        var written = recompress ? "jpeg" : format;
        var carrier = Corpus.file(RichImages.plain(written)).toString();
        var arguments = new ArrayList<String>();
        var attempts = new LinkedHashMap<Path, String>();
        for (var tag : tags.entrySet()) {
            for (var value : values(tag.getValue())) {
                var target = directory.resolve("tag-" + attempts.size() + CameraPrivacyTest.extension(written));
                attempts.put(target, tag.getKey());
                arguments.addAll(List.of("-q", "-q", "-m", "-n", "-" + tag.getKey() + "=" + value, "-o",
                        target.toString(), carrier, "-execute"));
            }
        }
        ExifTool.write(arguments);
        alone(attempts, carrier, run);
        var files = new LinkedHashMap<String, byte[]>();
        // a value ExifTool does not accept gives a plain copy, so the tag is looked for
        for (var attempt : ExifTool.list(run, attempts.keySet().stream().filter(Files::isRegularFile).toList(),
                PrivacyJudge.PLACES).entrySet()) {
            var tag = attempts.get(attempt.getKey());
            if (files.containsKey(tag) || !holds(attempt.getValue(), tag)) {
                continue;
            }
            var file = attempt.getKey();
            if (recompress) {
                var compressed = directory.resolve("recompressed.jxl");
                Oracle.run(Oracle.Tool.CJXL, Duration.ofMinutes(1), List.of(file.toString(), compressed.toString(),
                        "--lossless_jpeg=1"));
                file = compressed;
            }
            files.put(tag, Files.readAllBytes(file));
        }
        return files;
    }

    /** Whether a file has the tag it was made for; the tags of a structure start with its name. */
    private static boolean holds(List<ExifTool.Tag> tags, String wanted) {
        return PrivacyJudge.places(tags).stream().anyMatch(tag -> tag.key().startsWith(wanted));
    }

    /**
     * Makes the files again that got another tag, each in a run of its own: after many other tags ExifTool 13.59 writes
     * XMP-iptcExt:RatingRegionLocationName without the structure around it, which is a LocationName of nothing.
     */
    private static void alone(Map<Path, String> attempts, String carrier, CaseRun run)
            throws Exception {
        for (var attempt : ExifTool.list(run, attempts.keySet().stream().filter(Files::isRegularFile).toList(),
                PrivacyJudge.PLACES).entrySet()) {
            var tag = attempts.get(attempt.getKey());
            var places = PrivacyJudge.places(attempt.getValue());
            if (places.isEmpty() || holds(attempt.getValue(), tag)) {
                continue;
            }
            // the tag that was written instead has the end of the wanted name
            var value = places.stream().filter(place -> tag.endsWith(place.name())).findFirst().orElse(
                    places.getFirst()).value();
            Files.delete(attempt.getKey());
            ExifTool.write(List.of("-q", "-q", "-m", "-n", "-" + tag + "=" + value, "-o",
                    attempt.getKey().toString(), carrier));
        }
    }
}
