package com.github.auties00.smalt.harness.privacy;

import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Differences;
import com.github.auties00.smalt.testkit.harness.ExifTool;
import com.github.auties00.smalt.testkit.harness.Parts;
import com.github.auties00.smalt.testkit.harness.Planted;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Asks ExifTool which places and which other metadata files hold, the files inside them included, and states what an edit
 * left. A report names tags and files, never a value: the files of cameras hold the places of real people.
 */
final class PrivacyJudge {
    /**
     * The words by which a tag names a place, where ExifTool does not file it under {@code Location} itself. A word ends
     * where the next begins, so that {@code ISOSpeedLatitudeyyy} is none.
     */
    private static final Pattern WORDS = Pattern.compile("(GPS|Gps|Latitude|Longitude|Altitude|City|State|Province|Country"
            + "|[Ll]ocation|Landmark)(?![a-z])"
            // the map data of GeoTIFF, and the older one of Intergraph: where each pixel lies on the ground
            + "|^(PixelScale|ModelTiePoint|ModelTransform|Intergraph(Matrix|PacketData|FlagRegisters)"
            + "|GeoTiff(Directory|DoubleParams|AsciiParams))$");

    /** The same as numbers of the entries, which a walk finds where ExifTool reads no more of the keys. */
    private static final Pattern MAP = Pattern.compile(".*IFD\\d+(-Sub\\d*)*/(830E|847E|847F|8480|8482|85D8|87AF|87B0|87B1)");

    /** The tags to ask ExifTool for: its own category, and the names above. */
    static final String[] PLACES = {"-Location:all", "-*GPS*", "-*Latitude*", "-*Longitude*", "-*Altitude*", "-*City*",
            "-*State*", "-*Province*", "-*Country*", "-*Location*", "-*Landmark*", "-GeoTiff:all", "-PixelScale",
            "-ModelTiePoint", "-ModelTransform", "-Intergraph*", "-GeoTiff*"};

    /** Values that name no place: nothing, zeros, and the words ExifTool gives for a field a camera left unset. */
    private static final Pattern UNSET = Pattern.compile("|[0\\s.,:/+-]*|Unknown \\(0\\)|undef|inf|n/a",
            Pattern.CASE_INSENSITIVE);

    /**
     * Tags that say how a record about the place is written, not what it holds: a camera without a position writes them
     * too.
     */
    private static final Set<String> RECORD = Set.of("GPSVersionID", "LocationInfoVersion", "BarometerInfoVersion",
            "TextEncoding", "POILevel");

    /** The data sets of IIM 4.2 that name the place of a picture: its codes and names, city, sublocation, state, country. */
    private static final Set<Integer> PLACE_SETS = Set.of(26, 27, 90, 92, 95, 100, 101);

    /** The files whose names a message lists, the others being counted. */
    private static final int NAMED = 6;

    /**
     * What a maker note says that has the name of a place and is none: the state of a battery, and the point of focus in
     * the picture.
     */
    private static final Pattern CAMERA = Pattern.compile("\\w*BatteryState|FocusLocation\\d*"
            + "|FocalPlaneAFPointLocation\\d*");

    /** The city a clock is set to, in the maker notes of Canon, Casio and Pentax and of the cameras that copy them. */
    private static final Pattern CLOCK_CITY = Pattern.compile("(TimeZone|Hometown|Destination)City(Code)?");

    /** The settings of the clock: a city, or, with Panasonic and Pentax, whether that of home or of abroad is chosen. */
    private static final Pattern CLOCK = Pattern.compile(CLOCK_CITY + "|WorldTimeLocation");

    private PrivacyJudge() {
        throw new AssertionError();
    }

    /**
     * The groups ExifTool files under {@code Location} as a whole, the attitude, lens and serial number of a drone or the
     * pose of a camera with its position: only the names tell them apart.
     */
    private static final Set<String> WHOLESALE = Set.of("XMP-drone-dji", "XMP-Device");

    /** {@return whether a tag, by its category or its name, is about a place} */
    static boolean isPlace(String group, String category, String name) {
        return !RECORD.contains(name) && !CAMERA.matcher(name).matches() && (category.equals("Location") && !WHOLESALE.contains(group)
                || WORDS.matcher(name).find());
    }

    /**
     * Returns whether a tag of a maker note that {@link #isPlace} takes for a place is a setting of the camera's clock,
     * for which the picture need not be taken in that city.
     */
    static boolean isSetting(ExifTool.Tag tag) {
        return tag.inMakerNote() && isSetting(tag.name());
    }

    /** {@return whether a name in a maker note is that of a city the clock is set to, which has to go} */
    static boolean isClockCity(String name) {
        return CLOCK_CITY.matcher(name).matches();
    }

    /** {@return whether a name in a maker note is that of a setting of the clock} */
    static boolean isSetting(String name) {
        return CLOCK.matcher(name).matches();
    }

    /**
     * Returns whether a value of a maker note is none that a camera wrote for a place, though a reader lists it: a date
     * left unset, which Panasonic puts into other fields of the same offset, or bytes that are mostly no text.
     */
    static boolean isNoise(String value) {
        return value.matches("[\\d:]*99:99( [0:]*)?")
                || 4 * value.chars().filter(Character::isISOControl).count() >= value.length();
    }

    /**
     * Returns whether a tag says nothing. Number 0 in Pentax's table of cities is Pago Pago (ExifTool, Pentax.pm): a clock there
     * is set to a city as any other, and a city that an edit overwrites with 0 is none that was removed.
     */
    static boolean unset(ExifTool.Tag tag) {
        return unset(tag.value()) && !(tag.group().startsWith("Pentax") && isClockCity(tag.name()) && tag.value().strip().equals("0"));
    }

    /** {@return whether a value is one that a camera without a position writes} */
    static boolean unset(String value) {
        return UNSET.matcher(value).matches();
    }

    /** {@return how often ExifTool says that a part of a file ends early} */
    static long truncated(List<ExifTool.Tag> tags) {
        return tags.stream().filter(tag -> tag.name().equals("Warning") && tag.value().contains("Truncated")).count();
    }

    /** Tags that only qualify a position; a camera without one writes the datum and the references all the same. */
    private static final Pattern QUALIFIER = Pattern.compile(".*(Ref|MapDatum|Valid|Status|MeasureMode|DOP)");

    /**
     * Returns the tags of a camera's file that hold a place: none if all it has are those that qualify a position.
     *
     * @param tags the tags of a file
     * @return those that hold a place
     */
    static List<ExifTool.Tag> positions(List<ExifTool.Tag> tags) {
        var places = places(tags);
        var settings = places.stream().filter(PrivacyJudge::isSetting).toList();
        return places.stream().allMatch(tag -> isSetting(tag) || QUALIFIER.matcher(tag.name()).matches()) ? settings
                : places;
    }

    /**
     * Returns the tags that hold a place. Composite tags are left out: ExifTool computes them from the others.
     *
     * @param tags the tags of a file
     * @return those that hold a place
     */
    static List<ExifTool.Tag> places(List<ExifTool.Tag> tags) {
        return tags.stream().filter(tag -> !tag.type().equals("Composite") && !ExifTool.OUTSIDE.contains(tag.group())
                && isPlace(tag.group(), tag.category(), tag.name()) && !unset(tag)
                && !(tag.inMakerNote() && isNoise(tag.value()))).toList();
    }

    /** {@return the names of the tags that a listed difference says are no place of the picture} */
    static Set<String> noPlaces() throws IOException {
        return Differences.committed().stream().filter(entry -> entry.check().equals("privacy")
                && entry.rule().startsWith("place:")).map(entry -> entry.rule().substring("place:".length()))
                .collect(Collectors.toSet());
    }

    /** The files of a case on the disk, each with the files found inside it. */
    static final class Folder implements AutoCloseable {
        private final Path directory;
        private final Map<String, List<Path>> files = new LinkedHashMap<>();
        private final List<String> unread = new ArrayList<>();

        Folder(String name) throws IOException {
            directory = Files.createTempDirectory(Scratch.directory("privacy"), name);
        }

        /**
         * Writes a file, and next to it every picture and video that starts inside it, which ExifTool does not open.
         *
         * @param name the name of the file
         * @param extension its extension, or an empty string to keep that of the name
         * @param data the contents
         */
        void add(String name, String extension, byte[] data) throws IOException {
            var written = new ArrayList<Path>();
            var file = directory.resolve(files.size() + "-" + name.replaceAll("[^A-Za-z0-9._-]", "_") + extension);
            Files.write(file, data);
            written.add(file);
            for (var inner : inside(data)) {
                var part = directory.resolve(files.size() + "-inside-" + written.size() + (data[inner] == (byte) 0xFF
                        ? ".jpg" : ".mp4"));
                Files.write(part, Arrays.copyOfRange(data, inner, data.length));
                written.add(part);
            }
            if (files.put(name, written) != null) {
                throw new IllegalStateException("two files are named " + name);
            }
        }

        /** Asks ExifTool for the tags of every file and what is inside it. */
        Map<String, List<ExifTool.Tag>> tags(CaseRun run, String... selection) throws IOException {
            Map<Path, List<ExifTool.Tag>> listed;
            try {
                listed = ExifTool.list(run, paths(), selection);
            } catch (IllegalStateException failure) {
                // a preview cut out of a segment may end early; the file it was in must be readable
                var cut = ExifTool.unreadable(paths());
                if (cut.isEmpty() || cut.stream().anyMatch(part -> !part.toString().contains("-inside-"))) {
                    throw failure;
                }
                files.forEach((name, parts) -> cut.stream().filter(parts::contains).forEach(part -> unread.add(name)));
                files.values().forEach(parts -> parts.removeAll(cut));
                run.measure("parts ExifTool cannot read", cut.size());
                listed = ExifTool.list(run, paths(), selection);
            }
            var found = listed;
            var tags = new LinkedHashMap<String, List<ExifTool.Tag>>();
            files.forEach((name, parts) -> tags.put(name, parts.stream().flatMap(part -> found.get(part).stream())
                    .toList()));
            return tags;
        }

        /** {@return the names of the files with a part inside that ExifTool could not read, once for each part} */
        List<String> unread() {
            return unread;
        }

        /** {@return the number of parts inside the files that ExifTool cannot read} */
        int cut() throws IOException {
            return (int) ExifTool.unreadable(paths()).stream().filter(part -> part.toString().contains("-inside-"))
                    .count();
        }

        private List<Path> paths() {
            return files.values().stream().flatMap(List::stream).toList();
        }

        Path directory() {
            return directory;
        }

        /** {@return where a file is, without what is inside it} */
        Path first(String name) {
            return files.get(name).getFirst();
        }

        @Override
        public void close() throws IOException {
            try (var all = Files.walk(directory)) {
                for (var path : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
    }

    /** What starts the metadata a JPEG has of its own. */
    private static final List<String> SIGNATURES = List.of("Exif\0\0", "http://ns.adobe.com/", "Photoshop 3.0");

    /**
     * Returns where files start inside a file: JPEG images (thumbnails, previews and the images after the first) that
     * begin with metadata of their own, and ISO base media files (the videos of motion photos).
     */
    static List<Integer> inside(byte[] data) {
        var starts = new ArrayList<Integer>();
        var image = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
        for (var at = Planted.indexOf(data, image, 2); at >= 0; at = Planted.indexOf(data, image, at + 2)) {
            var head = new String(data, at, Math.min(64, data.length - at),
                    java.nio.charset.StandardCharsets.ISO_8859_1);
            if (SIGNATURES.stream().anyMatch(head::contains)) {
                starts.add(at);
            }
        }
        var brand = new byte[]{'f', 't', 'y', 'p'};
        for (var at = Planted.indexOf(data, brand, 8); at >= 0; at = Planted.indexOf(data, brand, at + 4)) {
            var size = (data[at - 4] & 0xFF) << 24 | (data[at - 3] & 0xFF) << 16 | (data[at - 2] & 0xFF) << 8
                    | data[at - 1] & 0xFF;
            if (size >= 16 && size <= 256 && at - 4 + size <= data.length) {
                starts.add(at - 4);
            }
        }
        return starts;
    }

    /** What an edit did to the files of a case, by file name. */
    static final class Outcome {
        final Map<String, String> refused = new TreeMap<>();
        private final Map<String, Set<String>> broken = new TreeMap<>();
        private final Map<String, Set<String>> settings = new TreeMap<>();

        /**
         * Records that a rule does not hold for a file.
         *
         * @param rule the rule
         * @param file the file
         */
        void breaks(String rule, String file) {
            broken.computeIfAbsent(rule, key -> new TreeSet<>()).add(file);
        }

        /**
         * Records what ExifTool found in a file after its location was removed, by tag. A place in a maker note is a
         * rule of its own, which names the file and the tag, and so is the city of a clock; that home or abroad is chosen
         * for the clock is one that a difference lists. What Smalt says of a file with a setting of the clock alone is not
         * judged: the owner has not decided whether {@code hasLocation} reports it.
         * What {@link #holds} recorded counts for the answer of Smalt too.
         *
         * @param file the file
         * @param places the tags that hold a place
         * @param hasLocation what Smalt says of the edited file
         * @param noPlaces the tags the list of differences covers
         */
        void left(String file, List<ExifTool.Tag> places, boolean hasLocation, Set<String> noPlaces) {
            var rest = false;
            for (var tag : places) {
                if (isSetting(tag)) {
                    breaks(isClockCity(tag.name()) ? "clock-city" : "maker-note-setting", tag.key());
                    settings.computeIfAbsent(tag.key(), key -> new TreeSet<>()).add(file);
                } else if (tag.inMakerNote()) {
                    breaks("maker-note", file + " (" + tag.key() + ")");
                    rest = true;
                } else {
                    breaks("place:" + tag.key(), file);
                    rest |= !noPlaces.contains(tag.key());
                }
            }
            if ((rest || holding.contains(file)) && !hasLocation) {
                breaks("has-location.after", file);
            }
            if (hasLocation && places.isEmpty() && !holding.contains(file)) {
                breaks("has-location.false-alarm", file);
            }
        }

        private final Set<String> dropped = new TreeSet<>();

        /**
         * Records that a maker note with a place or the city of a clock was dropped as a whole, which is allowed if it
         * cannot be edited safely and Smalt reports it (owner, 2026-12-25). {@code ImageMetadataEditor} returns the picture and
         * nothing else, so it cannot have reported it: this fails until it can, and then has to ask for the report.
         */
        void gaveUp(String file) {
            breaks("maker-note.given-up", file + " (the note is gone, and Smalt reports nothing)");
            dropped.add(file.replaceFirst("(\\.jpg)?( rebuilt)?$", ""));
        }

        private final Set<String> holding = new TreeSet<>();

        /** Records that the bytes of an edited file hold a place, whatever ExifTool reads: Smalt must say so. */
        void holds(String file) {
            holding.add(file);
        }

        private int known;
        private int madeUp;
        private int byChance;

        /** Records that the bytes of a file were searched for the positions of its original, if one is known. */
        void searched(boolean knows) {
            known += knows ? 1 : 0;
        }

        /** Records a search for a made-up position, and whether it found one. */
        void chance(boolean found) {
            madeUp++;
            byChance += found ? 1 : 0;
        }

        /** Reports how far the search of the bytes reaches: it is blind for a file whose original position is unknown. */
        void reach(CaseRun run) {
            run.measure("files with a known position, searched as bytes", known);
            run.measure("made-up positions searched for", madeUp);
            run.measure("made-up positions found by chance", byChance);
        }

        /** Records a rule that holds if a list is empty. */
        void require(String rule, java.util.Collection<String> exceptions) {
            broken.computeIfAbsent(rule, key -> new TreeSet<>()).addAll(exceptions);
        }

        /** {@return the rules that do not hold for some file} */
        Set<String> broken() {
            return broken.entrySet().stream().filter(rule -> !rule.getValue().isEmpty()).map(Map.Entry::getKey)
                    .collect(Collectors.toSet());
        }

        /** Records what a file holds packed and was not unpacked: a file searched in part must not pass for a clean one. */
        void whole(String name, Packed packed) {
            require(Packed.WHOLE, packed.unsearched().stream().map(reason -> name + " (" + reason + ")").toList());
        }

        /** Records the parts of a file that its walk lists, that are not the picture and that the picture does without. */
        void parts(String name, byte[] file) {
            var needed = Structure.needed(file);
            Parts.of(file).all().keySet().stream().filter(part -> !Structure.allows(part) && !needed.contains(part))
                    .forEach(part -> breaks("identity-part:" + part, name));
        }

        /**
         * Records the places of a file that ExifTool does not read: map data in the directories, whatever it makes of the
         * keys, and the names of places in an item of a HEIF file with IPTC data.
         */
        void unlisted(String name, byte[] file) {
            var parts = Parts.of(file).all().keySet();
            parts.stream().filter(part -> MAP.matcher(part).matches()).forEach(part -> {
                breaks("geotiff:" + part.replaceFirst(".*(IFD.*)", "$1"), name);
                holds(name);
            });
            if (parts.contains("item iptc")) {
                for (var start = 0; start + 5 < file.length; start++) {
                    var at = start;
                    var length = (file[at + 3] & 0xFF) << 8 | file[at + 4] & 0xFF;
                    if (file[at] == 0x1C && file[at + 1] == 2 && PLACE_SETS.contains((int) file[at + 2]) && length > 0
                            // the longest of these fields has 64 characters
                            && length <= 64 && at + 5 + length <= file.length && java.util.stream.IntStream.range(at + 5,
                            at + 5 + length).allMatch(i -> (file[i] & 0xFF) >= ' ')) {
                        breaks("place:item iptc 2:" + file[at + 2], name);
                        holds(name);
                    }
                }
            }
        }

        /** Searches an edited file for the bytes of coordinates; those in a maker note are a rule of their own. */
        void search(String name, byte[] file, List<byte[]> secrets) {
            for (var secret : secrets) {
                for (var at = Planted.indexOf(file, secret, 0); at >= 0; at = Planted.indexOf(file, secret, at + 1)) {
                    breaks(inMakerNote(file, at) ? "maker-note" : "bytes", name);
                    holds(name);
                }
            }
        }

        private static boolean inMakerNote(byte[] file, int at) {
            return MakerNotes.of(file).stream().anyMatch(note -> at >= note[0] && at < note[1]);
        }

        /** States every rule that was recorded, and those that hold for every file. */
        void state(CaseRun run, String... rules) {
            for (var rule : rules) {
                broken.putIfAbsent(rule, new TreeSet<>());
            }
            broken.forEach((rule, files) -> run.expect(rule, files.isEmpty(), files.size() + " times: " + names(files)));
            if (!settings.isEmpty()) {
                run.measure("files with a setting of the clock", settings.entrySet().stream().collect(Collectors.toMap(
                        Map.Entry::getKey, entry -> entry.getValue().size(), (one, other) -> one, TreeMap::new)));
            }
            if (!dropped.isEmpty()) {
                run.measure("cameras whose maker note was dropped", List.copyOf(dropped));
            }
            run.expect("refused", refused.isEmpty(), refused.size() + " files: " + names(refused.entrySet().stream()
                    .map(entry -> entry.getKey() + " (" + entry.getValue() + ")").toList()));
        }

        private static String names(java.util.Collection<String> files) {
            return files.stream().limit(NAMED).collect(Collectors.joining(", ")) + (files.size() > NAMED ? ", ..." : "");
        }
    }
}
