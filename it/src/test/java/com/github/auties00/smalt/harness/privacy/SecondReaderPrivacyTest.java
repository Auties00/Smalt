package com.github.auties00.smalt.harness.privacy;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.metadata.ImageMetadata;
import com.github.auties00.smalt.image.metadata.ImageMetadataEditor;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.RichImages;
import com.github.auties00.smalt.testkit.image.RasterTesting;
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
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * What exiv2 finds after a removal of the location: a second reader, whose tables of tags and maker notes are not
 * ExifTool's, so that the check does not rest on what one of them knows.
 */
@Tag("harness")
@Tag("harness-privacy")
@DisplayName("Privacy: exiv2 as a second reader")
class SecondReaderPrivacyTest {
    /** One line of exiv2: the file, the key of the tag, its type, the number of its values, and the value. */
    private static final Pattern LINE = Pattern.compile("(\\d+)\\.\\w+\\s+((Exif|Iptc|Xmp)\\.(\\S+?)\\.(\\S+))\\s*(.*)");

    /** The groups of TIFF directories and of the Exif standard; a tag of another group is in a maker note. */
    private static final Pattern STANDARD = Pattern.compile("(Sub)?(Image|Thumb)\\d*|Photo|GPSInfo|Iop|Thumbnail");

    /** A picture with a place in its Exif block. */
    private static final com.github.auties00.smalt.testkit.harness.Recipe CONTROL = RichImages.images().stream()
            .filter(image -> image.name().equals("exif-gps") && image.format().equals("jpeg")).findFirst().orElseThrow()
            .recipe();

    /** The files exiv2 gets at a time, which keeps the command within the length Windows allows. */
    private static final int BATCH = 200;

    @TestFactory
    @DisplayName("stripLocation leaves nothing that exiv2 reads as a place")
    Stream<DynamicTest> location() throws Exception {
        var cases = new ArrayList<Case<Map<String, String>>>();
        for (var make : CameraPrivacyTest.MAKES) {
            cases.add(new Case<>("jpeg", make, Map.of("make", make)));
        }
        for (var image : RichImages.images()) {
            // exiv2 reads neither the packet of a GIF nor the compressed boxes of JPEG XL
            if (!image.format().equals("gif") && !image.format().startsWith("jxl")) {
                cases.add(new Case<>(image.format(), image.name(), Map.of("image", image.format() + "/"
                        + image.name())));
            }
        }
        return Check.of(SecondReaderPrivacyTest.class).cases("strip-location-exiv2", cases,
                SecondReaderPrivacyTest::strip);
    }

    private static void strip(Map<String, String> input, CaseRun run) throws Exception {
        Oracle.assume("exiv2");
        var files = new LinkedHashMap<String, byte[]>();
        if (input.containsKey("make")) {
            for (var file : RasterTesting.untarGz(Conformance.vector("exiftool-samples-" + input.get("make")
                    + ".tar.gz")).entrySet()) {
                if (file.getKey().toLowerCase(Locale.ROOT).endsWith(".jpg") && file.getValue().length > 0) {
                    files.put(file.getKey().substring(file.getKey().lastIndexOf('/') + 1), file.getValue());
                }
            }
        } else {
            for (var image : RichImages.images()) {
                if ((image.format() + "/" + image.name()).equals(input.get("image"))) {
                    files.put(image.name(), Files.readAllBytes(Corpus.file(image.recipe())));
                }
            }
        }
        var outcome = new PrivacyJudge.Outcome();
        var names = new ArrayList<String>();
        var paths = new ArrayList<Path>();
        var directory = Files.createTempDirectory(Scratch.directory("privacy"), "exiv2");
        try {
            for (var file : files.entrySet()) {
                try {
                    ImageMetadata.read(file.getValue());
                } catch (MediaException unreadable) {
                    // the check against ExifTool reports it
                    continue;
                }
                try {
                    var edited = ImageMetadataEditor.stripLocation(file.getValue());
                    paths.add(Files.write(directory.resolve(names.size() + ".img"), edited));
                    names.add(file.getKey());
                } catch (MediaException refusal) {
                    outcome.refused.put(file.getKey(), CameraPrivacyTest.reason(refusal));
                }
            }
            var unread = new TreeSet<String>();
            for (var from = 0; from < paths.size(); from += BATCH) {
                ask(paths.subList(from, Math.min(paths.size(), from + BATCH)), names, outcome, unread);
            }
            run.measure("judge", "exiv2");
            run.measure("files", names.size());
            // ExifTool judges these alone
            run.measure("files exiv2 cannot read", List.copyOf(unread));
        } finally {
            for (var path : paths) {
                Files.delete(path);
            }
            Files.delete(directory);
        }
        outcome.state(run);
    }

    /** {@return the text whose bytes exiv2 gives as numbers, up to the byte that ends it} */
    private static String text(String numbers) {
        return Pattern.compile(" ").splitAsStream(numbers).filter(number -> !number.isEmpty())
                .map(Integer::parseInt).takeWhile(number -> number != 0).map(Character::toString)
                .collect(java.util.stream.Collectors.joining());
    }

    private static void ask(List<Path> files, List<String> names, PrivacyJudge.Outcome outcome, TreeSet<String> unread)
            throws Exception {
        var arguments = new ArrayList<>(List.of("-PEIXkv"));
        for (var word : List.of("GPS", "Latitude", "Longitude", "Altitude", "City", "State", "Province", "Country",
                "Location", "Landmark", "Hometown", "Destination")) {
            arguments.addAll(List.of("-g", word + "/i"));
        }
        files.forEach(file -> arguments.add(file.getFileName().toString()));
        // a file that holds a place: an exiv2 that does not find it says nothing about the others
        var control = Files.copy(Corpus.file(CONTROL), files.getFirst().resolveSibling("control-" + files.size()
                + "-" + files.getFirst().getFileName().toString().replace(".img", "") + ".jpg"));
        arguments.add(control.getFileName().toString());
        var command = new ArrayList<>(List.of(Oracle.find("exiv2").orElseThrow().toString()));
        command.addAll(arguments);
        var errors = files.getFirst().resolveSibling("errors.txt");
        var process = new ProcessBuilder(command).directory(files.getFirst().getParent().toFile())
                .redirectError(errors.toFile()).start();
        process.getOutputStream().close();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        if (!process.waitFor(Duration.ofMinutes(5))) {
            process.destroyForcibly();
            throw new IllegalStateException("exiv2 hangs");
        }
        var messages = Files.readString(errors, StandardCharsets.ISO_8859_1);
        Files.delete(errors);
        Files.delete(control);
        if (!output.lines().anyMatch(line -> line.matches(Pattern.quote(
                control.getFileName().toString()) + "\\s+Exif\\.GPSInfo\\.GPSLatitude\\s.*"))) {
            throw new IllegalStateException("exiv2 does not find the place of a file that holds one: " + messages);
        }
        // its exit code tells only whether the last file has metadata, so a crash is told by the code of a signal
        if (process.exitValue() < 0 || process.exitValue() > 255) {
            throw new IllegalStateException("exiv2 crashed: " + process.exitValue() + " " + messages);
        }
        var failure = Pattern.compile("(?:exception|Failed|error).*?(\\d+)\\.img", Pattern.CASE_INSENSITIVE).matcher(
                messages);
        while (failure.find()) {
            unread.add(names.get(Integer.parseInt(failure.group(1))));
        }
        output.lines().map(LINE::matcher).filter(java.util.regex.Matcher::matches).forEach(line -> {
            var group = line.group(4);
            var tag = line.group(5);
            var file = names.get(Integer.parseInt(line.group(1)));
            // exiv2 calls the cities of the clock of a Pentax Hometown and Destination
            var city = PrivacyJudge.isClockCity(tag) || group.startsWith("Pentax") && tag.matches("Hometown|Destination");
            if (!city && !PrivacyJudge.isPlace(group, "", tag.replaceFirst(".*/\\w+:", ""))
                    || PrivacyJudge.unset(line.group(6)) && !(line.group(6).strip().equals("0") && line.group(2).contains("Pentax")
                            && line.group(2).matches(".*\\.(Hometown|Destination)(City)?"))) {
                return;
            }
            var note = line.group(3).equals("Exif") && !STANDARD.matcher(group).matches();
            // exiv2 gives a text of a type of its own as bytes; numbers of a position are fewer or larger
            if (note && line.group(6).matches("\\d{1,3}( \\d{1,3}){4,}")) {
                var text = text(line.group(6));
                if (PrivacyJudge.unset(text) || PrivacyJudge.isNoise(text)) {
                    return;
                }
            }
            // exiv2 has a name of its own for the WorldTimeLocation of Pentax
            if (note && (city || PrivacyJudge.isSetting(tag) || group.startsWith("Pentax") && tag.equals("Location"))) {
                outcome.breaks(city ? "clock-city" : "maker-note-setting", line.group(2));
            } else if (note) {
                outcome.breaks("maker-note", file + " (" + line.group(2) + ")");
            } else {
                // without the numbers of the entries of a list
                outcome.breaks("place:" + line.group(2).replaceAll("\\[\\d+]", ""), file);
            }
        });
    }
}
