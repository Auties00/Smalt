package com.github.auties00.smalt.harness.privacy;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.metadata.ImageMetadata;
import com.github.auties00.smalt.image.metadata.ImageMetadataEditor;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.ExifTool;
import com.github.auties00.smalt.testkit.harness.HasLocation;
import com.github.auties00.smalt.testkit.harness.Parts;
import com.github.auties00.smalt.testkit.harness.Planted;
import com.github.auties00.smalt.testkit.harness.RichImages;
import com.github.auties00.smalt.testkit.image.RasterTesting;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * What the two removals leave in the pictures of real cameras: the sample files of ExifTool, from 31 makes, and the
 * metadata of those that hold a place moved by ExifTool into the other formats Smalt edits.
 */
@Tag("harness")
@Tag("harness-privacy")
@DisplayName("Privacy: the pictures of real cameras")
class CameraPrivacyTest {
    static final List<String> MAKES = List.of("Apple", "Canon", "Casio", "DJI", "FLIR", "FujiFilm", "GE",
            "GoPro", "Google", "HP", "Hasselblad", "Huawei", "JVC", "Kodak", "Kyocera", "Leica", "Microsoft", "Minolta",
            "Motorola", "Nikon", "Nintendo", "Olympus", "Panasonic", "Pentax", "Reconyx", "Ricoh", "Samsung", "Sanyo",
            "Sigma", "Sony", "Xiaomi");

    /**
     * The formats Smalt edits beside JPEG. BMP is not among them: it holds no metadata but a color profile.
     */
    private static final List<String> FORMATS = List.of("png", "webp", "tiff", "heic", "avif", "gif", "jxl",
            "jxl-from-jpeg");

    /** Of the files without a place, one in this many is moved too: a removal must accept a file it need not change. */
    private static final int OTHERS = 25;

    /** A decimal degree with the precision of a street, which no other number in a file has by chance. */
    private static final Pattern DEGREES = Pattern.compile("\\d{1,3}\\.\\d{5,}");

    /** An input: a make, and the format its metadata is moved into. */
    record Input(String make, String format) {
    }

    private static List<Case<Input>> cases() {
        var cases = new ArrayList<Case<Input>>();
        for (var make : MAKES) {
            cases.add(new Case<>("jpeg", make, new Input(make, "jpeg")));
            FORMATS.forEach(format -> cases.add(new Case<>(format, make, new Input(make, format))));
        }
        return cases;
    }

    @TestFactory
    @DisplayName("stripLocation leaves no tag that names a place, and hasLocation agrees with ExifTool")
    Stream<DynamicTest> location() throws Exception {
        return Check.of(CameraPrivacyTest.class).cases("strip-location", cases(), CameraPrivacyTest::location);
    }

    @TestFactory
    @DisplayName("stripAll leaves the structure of the file and its color profile")
    Stream<DynamicTest> all() throws Exception {
        return Check.of(CameraPrivacyTest.class).cases("strip-all", cases(), CameraPrivacyTest::all);
    }

    private static void location(Input input, CaseRun run) throws Exception {
        var noPlaces = PrivacyJudge.noPlaces();
        var outcome = new PrivacyJudge.Outcome();
        run.measure("has-location.asks", HasLocation.pictureWay());
        var secrets = new LinkedHashMap<String, List<byte[]>>();
        try (var before = new PrivacyJudge.Folder(input.make()); var after = new PrivacyJudge.Folder(input.make())) {
            var originals = originals(input, run, outcome);
            for (var original : originals.entrySet()) {
                before.add(original.getKey(), extension(input.format()), original.getValue());
            }
            var held = before.tags(run, PrivacyJudge.PLACES);
            var claims = new LinkedHashMap<String, Boolean>();
            var moved = new LinkedHashMap<String, byte[][]>();
            var withPlace = 0;
            for (var original : originals.entrySet()) {
                var name = original.getKey();
                var file = original.getValue();
                var named = PrivacyJudge.positions(held.get(name)).stream().filter(tag -> !noPlaces.contains(tag.key()))
                        .toList();
                // whether hasLocation reports the city of a clock is not decided
                var places = named.stream().filter(tag -> !PrivacyJudge.isSetting(tag)).toList();
                withPlace += places.isEmpty() ? 0 : 1;
                boolean says;
                try {
                    says = HasLocation.inPicture(file);
                } catch (MediaException unreadable) {
                    outcome.breaks("read", name + " (" + unreadable.getClass().getSimpleName() + ")");
                    continue;
                }
                if (!places.isEmpty() && !says) {
                    outcome.breaks("has-location.before", name);
                }
                secrets.put(name, secrets(file, places));
                try {
                    var edited = ImageMetadataEditor.stripLocation(file);
                    claims.put(name, HasLocation.inPicture(edited));
                    after.add(name, extension(input.format()), edited);
                    outcome.search(name, edited, secrets.get(name));
                    outcome.unlisted(name, edited);
                    if (input.format().equals("jxl-from-jpeg")) {
                        // the boxes of the file are compressed: only the JPEG shows the bytes of the maker note
                        var rebuilt = rebuilt(edited, after.directory());
                        var source = rebuilt(file, after.directory());
                        if (MakerNotes.judge(name + " rebuilt", source, rebuilt, named, outcome)) {
                            moved.put(name + " rebuilt", new byte[][]{source, rebuilt});
                        }
                        outcome.search(name + " rebuilt", rebuilt, secrets(source, places));
                        after.add(name + " rebuilt", ".jpg", rebuilt);
                        claims.put(name + " rebuilt", HasLocation.inPicture(Files.readAllBytes(after.first(name + " rebuilt"))));
                    } else if (MakerNotes.judge(name, file, edited, named, outcome)) {
                        moved.put(name, new byte[][]{file, edited});
                    }
                } catch (MediaException refusal) {
                    outcome.refused.put(name, reason(refusal));
                }
            }
            MakerNotes.damaged(moved, input.format().equals("jxl-from-jpeg") ? ".jpg" : extension(input.format()),
                    outcome, run);
            run.measure("files with a maker note edited or moved", moved.size());
            after.tags(run, PrivacyJudge.PLACES).forEach((name, tags) -> {
                outcome.left(name, PrivacyJudge.positions(tags), claims.get(name), noPlaces);
                if (PrivacyJudge.truncated(tags) > PrivacyJudge.truncated(held.get(name.replaceFirst(" rebuilt$",
                        "")))) {
                    outcome.breaks("inside-readable", name);
                }
            });
            readable(after, originals, input, outcome);
            run.measure("files", originals.size());
            outcome.reach(run);
            run.measure("files with a place", withPlace);
            run.measure("files searched for coordinates", secrets.values().stream().filter(list -> !list.isEmpty())
                    .count());
        }
        outcome.state(run, "read", "bytes", "maker-note", "maker-note.dropped", "maker-note.changed", "clock-city",
                "has-location.before", "has-location.after", "has-location.false-alarm");
    }

    private static void all(Input input, CaseRun run) throws Exception {
        var outcome = new PrivacyJudge.Outcome();
        try (var after = new PrivacyJudge.Folder(input.make())) {
            var originals = originals(input, run, outcome);
            for (var original : originals.entrySet()) {
                var name = original.getKey();
                try {
                    ImageMetadata.read(original.getValue());
                } catch (MediaException unreadable) {
                    // the case of stripLocation reports it
                    continue;
                }
                try {
                    var edited = ImageMetadataEditor.stripAll(original.getValue());
                    outcome.parts(name, edited);
                    after.add(name, extension(input.format()), edited);
                    if (input.format().equals("jxl-from-jpeg")) {
                        after.add(name + " rebuilt", ".jpg", rebuilt(edited, after.directory()));
                    }
                } catch (MediaException refusal) {
                    outcome.refused.put(name, reason(refusal));
                }
            }
            after.tags(run).forEach((name, tags) -> tags.stream().filter(tag -> !Structure.allows(tag))
                    .forEach(tag -> outcome.breaks("identity:" + tag.key(), name)));
            readable(after, originals, input, outcome);
            run.measure("files", originals.size());
        }
        outcome.state(run);
    }

    /** Checks that a part inside an edited file which ExifTool cannot read was as unreadable in the original. */
    private static void readable(PrivacyJudge.Folder after, Map<String, byte[]> originals, Input input,
                                 PrivacyJudge.Outcome outcome) throws IOException {
        var broken = new ArrayList<String>();
        for (var name : new java.util.TreeSet<>(after.unread())) {
            try (var original = new PrivacyJudge.Folder("unread")) {
                original.add(name, extension(input.format()), originals.get(name.replaceFirst(" rebuilt$", "")));
                if (java.util.Collections.frequency(after.unread(), name) > original.cut()) {
                    broken.add(name);
                }
            }
        }
        outcome.require("inside-readable", broken);
    }

    /** Returns the files of a case by name: those of the make, or carriers of their metadata. */
    private static Map<String, byte[]> originals(Input input, CaseRun run, PrivacyJudge.Outcome outcome)
            throws Exception {
        var files = new LinkedHashMap<String, byte[]>();
        for (var file : RasterTesting.untarGz(Conformance.vector("exiftool-samples-" + input.make() + ".tar.gz"))
                .entrySet()) {
            // an entry of the archives has no bytes, and is no file of a camera
            if (file.getKey().toLowerCase(Locale.ROOT).endsWith(".jpg") && file.getValue().length > 0) {
                files.put(file.getKey().substring(file.getKey().lastIndexOf('/') + 1), file.getValue());
            }
        }
        if (input.format().equals("jpeg")) {
            return files;
        }
        try (var sources = new PrivacyJudge.Folder("sources")) {
            for (var file : files.entrySet()) {
                sources.add(file.getKey(), "", file.getValue());
            }
            var places = sources.tags(run, PrivacyJudge.PLACES);
            var chosen = new ArrayList<String>();
            var index = 0;
            for (var name : files.keySet()) {
                if (!PrivacyJudge.positions(places.get(name)).isEmpty() || index++ % OTHERS == 0) {
                    chosen.add(name);
                }
            }
            return input.format().equals("jxl-from-jpeg") ? recompressed(chosen, sources, outcome)
                    : moved(chosen, input.format(), sources, run);
        }
    }

    /** Has ExifTool copy every tag it can into a picture of another format. */
    private static Map<String, byte[]> moved(List<String> names, String format, PrivacyJudge.Folder sources, CaseRun run)
            throws Exception {
        var carrier = Corpus.file(RichImages.plain(format));
        var arguments = new ArrayList<String>();
        var targets = new LinkedHashMap<String, Path>();
        for (var name : names) {
            var target = sources.directory().resolve("moved-" + targets.size() + extension(format));
            targets.put(name, target);
            arguments.addAll(List.of("-q", "-q", "-m", "-tagsFromFile", sources.first(name).toString(), "-all:all",
                    "-unsafe", "-o", target.toString(), carrier.toString(), "-execute"));
        }
        ExifTool.write(arguments);
        var files = new LinkedHashMap<String, byte[]>();
        for (var target : targets.entrySet()) {
            if (Files.isRegularFile(target.getValue())) {
                files.put(target.getKey(), Files.readAllBytes(target.getValue()));
            }
        }
        // a GIF holds XMP and nothing else, so most files have nothing that could be moved into it
        run.measure("files with nothing to move", names.size() - files.size());
        if (files.isEmpty()) {
            throw com.github.auties00.smalt.testkit.Skip.now("input:no-metadata-to-move",
                    "none of the files has metadata that " + format + " can hold");
        }
        return files;
    }

    private static Map<String, byte[]> recompressed(List<String> names, PrivacyJudge.Folder sources,
                                                    PrivacyJudge.Outcome outcome) throws IOException {
        var files = new LinkedHashMap<String, byte[]>();
        for (var name : names) {
            var target = sources.directory().resolve("recompressed.jxl");
            Oracle.run(Oracle.Tool.CJXL, Duration.ofMinutes(1), List.of(sources.first(name).toString(),
                    target.toString(), "--lossless_jpeg=1"));
            files.put(name, Files.readAllBytes(target));
        }
        return files;
    }

    /** Has libjxl rebuild the JPEG of a JPEG XL file, which fails unless it is a rebuilt one. */
    static byte[] rebuilt(byte[] jxl, Path directory) throws IOException {
        var source = directory.resolve("to-rebuild.jxl");
        var target = directory.resolve("rebuilt.jpg");
        Files.write(source, jxl);
        Files.deleteIfExists(target);
        Oracle.assume(Oracle.Tool.DJXL);
        var result = Oracle.execute(Oracle.Tool.DJXL, Duration.ofMinutes(1), null, List.of(source.toString(),
                target.toString()));
        if (result.exitCode() != 0 || !result.stderr().contains("econstructed to JPEG")) {
            throw new IllegalStateException("djxl did not rebuild the JPEG: " + result.stderr());
        }
        return Files.readAllBytes(target);
    }

    static String extension(String format) {
        return switch (format) {
            case "jpeg" -> ".jpg";
            case "jxl-from-jpeg" -> ".jxl";
            default -> "." + format;
        };
    }

    static String reason(MediaException refusal) {
        return refusal.getClass().getSimpleName() + ": " + refusal.getMessage();
    }

    /**
     * Returns the coordinates of a file as its bytes hold them: the rationals of the GPS directory, and the decimal
     * degrees that ExifTool reads and the file holds as text.
     */
    private static List<byte[]> secrets(byte[] file, List<ExifTool.Tag> places) {
        var secrets = new ArrayList<byte[]>();
        for (var tiff : List.of("Exif\0\0II*\0", "Exif\0\0MM\0*")) {
            var at = Planted.indexOf(file, tiff.getBytes(StandardCharsets.ISO_8859_1), 0);
            if (at < 0) {
                continue;
            }
            for (var tag : new int[]{2, 4}) {
                var value = Parts.locate(file, at + 6, "IFD0-GPS", tag);
                if (value != null && value[1] - value[0] == 24 && distinct(file, value[0])) {
                    secrets.add(Arrays.copyOfRange(file, value[0], value[1]));
                }
            }
        }
        for (var tag : places) {
            var matcher = DEGREES.matcher(tag.value());
            while (tag.name().matches(".*(Latitude|Longitude)") && matcher.find()) {
                var text = matcher.group().getBytes(StandardCharsets.US_ASCII);
                if (Planted.indexOf(file, text, 0) >= 0 && !matcher.group().matches("[0.]*")) {
                    secrets.add(text);
                }
            }
        }
        return secrets;
    }

    /** Returns whether 24 bytes have enough of a value that they cannot be found by chance. */
    private static boolean distinct(byte[] file, int at) {
        return java.util.stream.IntStream.range(at, at + 24).map(i -> file[i]).filter(value -> value != 0).distinct()
                .count() >= 4;
    }
}
