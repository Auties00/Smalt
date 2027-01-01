package com.github.auties00.smalt.harness.privacy;

import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.ExifTool;
import com.github.auties00.smalt.testkit.harness.Parts;
import com.github.auties00.smalt.testkit.harness.Planted;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.DoubleSummaryStatistics;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * The maker notes of a picture. Their formats belong to the vendors, and ExifTool names only what it knows, so a position
 * is also looked for as bytes, in every form in which a program writes a number of degrees.
 */
final class MakerNotes {
    /**
     * The distance in degrees at which two numbers are the same: 11 m, a tenth of the last digit of the coarsest forms
     * below, and far more than the rounding of a 32-bit float.
     */
    private static final double SAME = 1e-4;

    /** The distance at which they are the same beyond doubt: 1 m, the rounding of a 32-bit float at 180 degrees. */
    private static final double CLOSE = 1e-5;

    /** The distance at which a 64-bit float is the number itself: no other bytes of a file come so near by chance. */
    private static final double EXACT = 1e-9;

    /** The same for degrees, minutes and whole seconds, of which one is 1/3600 of a degree. */
    private static final double SAME_SECOND = 1.0 / 3600;

    /**
     * The bytes within which a latitude and a longitude belong together: the two of an Exif GPS directory, as three
     * rationals each, with an entry of a directory between them, take fewer. One number alone is found by chance.
     */
    private static final int TOGETHER = 64;

    /** The same for two numbers that are {@link #CLOSE}: a record of a vendor is seldom longer. */
    private static final int RECORD = 1024;

    /**
     * What an integer counts in one degree: 1/100000, 1/1000000 and 1/10000000 of a degree, 1/10000 of a minute, 1/100 and
     * 1/1000 of a second, the semicircles of satellite receivers, and the 16.16 fixed point of ISO base media files.
     */
    private static final double[] SCALES = {1e5, 1e6, 1e7, 60 * 1e4, 3600 * 1e2, 3600 * 1e3, 0x1p31 / 180, 0x1p16};

    /** The same for degrees and minutes in one integer: {@code dddmm.mmmm} times these. */
    private static final double[] MINUTE_SCALES = {1e4, 1e5};

    /** The form of a number in a text. The others are counted from 1 for one byte order and from 101 for the other. */
    private static final int AS_TEXT = 0;

    /** The forms of a number that is exact as a 64-bit float: degrees, or degrees and minutes, and radians. */
    private static final int DOUBLE = 12;
    private static final int RADIAN_DOUBLE = 15;

    /** What is added to a form for the other byte order. */
    private static final int LITTLE = 100;

    /**
     * A number as text with a decimal point or a decimal comma, or degrees with minutes, with or without seconds, whatever
     * separates them.
     */
    private static final Pattern TEXT = Pattern.compile("(?<![\\d.])(?:(\\d{1,5}),(\\d{3,})(?!\\d|\\.\\d)|(\\d{1,3})[^\\d.]{1,5}(\\d{1,2}(?:\\.\\d+)?)"
            + "(?:[^\\d.]{1,5}(\\d{1,2}(?:\\.\\d+)?))?|(\\d{1,5}\\.\\d{3,}))");

    /** The name of a place as text: shorter values are codes that any table holds. */
    private static final Pattern NAME = Pattern.compile("(?U)(?=.*\\p{L}{3}).{4,}", Pattern.DOTALL);

    /** The path of a maker note in the parts of any format. */
    private static final String PATH = "IFD0-Exif/927C";

    /** A number of degrees found in a file: where, in which form, and how far from the one looked for. */
    private record Found(int at, int form, double error) {
    }

    /** A position, without its hemisphere, which some forms keep elsewhere. */
    record Position(double latitude, double longitude) {
    }

    private MakerNotes() {
        throw new AssertionError();
    }

    /** {@return where each maker note of a file starts and ends, those of the images inside it included} */
    static List<int[]> of(byte[] file) {
        var notes = new ArrayList<int[]>();
        for (var signature : List.of("II*\0", "MM\0*")) {
            var bytes = signature.getBytes(StandardCharsets.ISO_8859_1);
            for (var at = Planted.indexOf(file, bytes, 0); at >= 0; at = Planted.indexOf(file, bytes, at + 4)) {
                notes.addAll(Parts.locateAll(file, at, "IFD0-Exif", 0x927C));
            }
        }
        return notes;
    }

    /**
     * Returns the positions that tags give, a latitude with the longitude of the same group.
     *
     * @param places the tags that hold a place
     * @return the positions in the order of the file; one within 0.01 degrees of the equator or the prime meridian is
     *         left out, or within 0.1 of both, as files are full of small numbers
     */
    static List<Position> positions(List<ExifTool.Tag> places) {
        var latitudes = new LinkedHashMap<String, Double>();
        var longitudes = new LinkedHashMap<String, Double>();
        for (var tag : places) {
            var value = tag.value().strip().split("\\s+")[0];
            if (!value.matches("[-+]?\\d+(\\.\\d+)?")) {
                continue;
            }
            for (var side : Map.of("Latitude", latitudes, "Longitude", longitudes).entrySet()) {
                if (tag.name().endsWith(side.getKey())) {
                    side.getValue().put(tag.path() + " " + tag.group() + ":" + tag.name().replace(side.getKey(), "") + " "
                            + tag.document() + " " + tag.copy(), Math.abs(Double.parseDouble(value)));
                }
            }
        }
        return latitudes.entrySet().stream().filter(latitude -> longitudes.containsKey(latitude.getKey()))
                .map(latitude -> new Position(latitude.getValue(), longitudes.get(latitude.getKey())))
                .filter(position -> Math.min(position.latitude(), position.longitude()) > 0.01
                        && Math.max(position.latitude(), position.longitude()) > 0.1).distinct().toList();
    }

    /**
     * Searches a file for positions, each as
     * <ul>
     *   <li>32-bit and 64-bit floats of degrees, of degrees and minutes in one number (NMEA 0183) and of radians;
     *   <li>32-bit integers of the usual parts of a degree, and 64-bit integers of 1/1000000000 of a degree;
     *   <li>one rational of degrees, two of degrees and minutes, or three with the seconds;
     *   <li>variable-length integers of protocol buffers of 1/10000000 of a degree, with or without zigzag;
     *   <li>text of one or two bytes a character, with a decimal point or a decimal comma.
     * </ul>
     * The binary forms are searched in both byte orders. {@link Packed} has what a file holds compressed or as Base64.
     * Forms that no known program writes are left out: binary-coded decimals, floats of 16 bits (one step is 3 km), and
     * tables that keep latitudes and longitudes more than 1024 bytes apart, where chance would find a pair in each large
     * file.
     *
     * <p>Bytes that are a position by chance are kept out thus. A number alone counts only as a 64-bit float that is
     * exact, which 8 random bytes are once in 10^13. Any other needs both numbers, in the same form and byte order:
     * within 11 m and 64 bytes, or within 1 m and 1024 bytes. Four random bytes are within 11 m of a given number of
     * degrees about once in a million times in the forms with the finest steps, so a megabyte of compressed pictures
     * holds such a pair by chance about once in 1,300 files. {@link #decoys} measures how often it happens.
     *
     * @param file the bytes
     * @param positions the positions
     * @return for each position where its latitude is, wherever its longitude is near, and where one of the two is
     *         exactly
     */
    static List<List<Integer>> search(byte[] file, List<Position> positions) {
        var latitudes = new ArrayList<List<Found>>();
        var longitudes = new ArrayList<List<Found>>();
        positions.forEach(position -> {
            latitudes.add(new ArrayList<>());
            longitudes.add(new ArrayList<>());
        });
        numbers(file, (at, form, degrees, limit) -> {
            for (var i = 0; i < positions.size(); i++) {
                add(latitudes.get(i), at, form, degrees, positions.get(i).latitude(), limit);
                add(longitudes.get(i), at, form, degrees, positions.get(i).longitude(), limit);
            }
        });
        var all = new ArrayList<List<Integer>>();
        for (var i = 0; i < positions.size(); i++) {
            all.add(pairs(latitudes.get(i), longitudes.get(i)));
        }
        return all;
    }

    /** {@return where one position is, as {@link #search(byte[], List)} finds it} */
    static List<Integer> search(byte[] file, Position position) {
        return search(file, List.of(position)).getFirst();
    }

    private static List<Integer> pairs(List<Found> latitudes, List<Found> longitudes) {
        var found = new TreeSet<Integer>();
        for (var latitude : latitudes) {
            if (longitudes.stream().anyMatch(longitude -> longitude.form() == latitude.form() && Math.abs(longitude.at() - latitude.at())
                    <= (Math.max(latitude.error(), longitude.error()) < CLOSE ? RECORD : TOGETHER))) {
                found.add(latitude.at());
            }
        }
        java.util.stream.Stream.concat(latitudes.stream(), longitudes.stream()).filter(number -> number.error() < 0)
                .forEach(number -> found.add(number.at()));
        return List.copyOf(found);
    }

    /**
     * Searches a file for every position of a route at once, in the forms of {@link #search}. As a route has many
     * positions, any of which may be there by chance, both numbers must be within 1 m and 64 bytes, which leaves out the
     * 16.16 fixed point, whose steps are 1.7 m.
     *
     * @param file the bytes
     * @param way the positions
     * @return the indices of those found
     */
    static Set<Integer> route(byte[] file, List<Position> way) {
        var search = new Route(way);
        numbers(file, (at, form, degrees, limit) -> search.degrees(at, form, degrees));
        return search.found;
    }

    /** Takes a number of degrees that a file holds, in one of the forms; it is the one looked for within a limit. */
    private interface Sink {
        void degrees(int at, int form, double degrees, double limit);
    }

    /** The state of a search for a route. */
    private static final class Route {
        private final List<Position> way;
        private final DoubleSummaryStatistics latitudes;
        private final DoubleSummaryStatistics longitudes;
        private final Map<Integer, ArrayDeque<Near>> recent = new HashMap<>();
        private final Set<Integer> found = new TreeSet<>();

        /** A number in the range of the latitudes or of the longitudes of the route. */
        private record Near(int at, double degrees) {
        }

        private Route(List<Position> way) {
            this.way = way;
            latitudes = way.stream().mapToDouble(Position::latitude).summaryStatistics();
            longitudes = way.stream().mapToDouble(Position::longitude).summaryStatistics();
        }

        private void degrees(int at, int form, double degrees) {
            if (!within(latitudes, degrees) && !within(longitudes, degrees)) {
                return;
            }
            var before = recent.computeIfAbsent(form, key -> new ArrayDeque<>());
            // the texts are read again from the start for each size of a character
            while (!before.isEmpty() && Math.abs(at - before.getFirst().at()) > TOGETHER) {
                before.removeFirst();
            }
            for (var other : before) {
                for (var i = 0; i < way.size(); i++) {
                    if (is(way.get(i), degrees, other.degrees()) || is(way.get(i), other.degrees(), degrees)) {
                        found.add(i);
                    }
                }
            }
            before.addLast(new Near(at, degrees));
        }

        private static boolean within(DoubleSummaryStatistics range, double degrees) {
            return degrees > range.getMin() - CLOSE && degrees < range.getMax() + CLOSE;
        }

        private static boolean is(Position position, double latitude, double longitude) {
            return Math.abs(position.latitude() - latitude) < CLOSE && Math.abs(position.longitude() - longitude) < CLOSE;
        }
    }

    /**
     * Returns made-up positions, one beside each that a file really holds, to measure how often {@link #search} finds one
     * that nobody wrote. They have as many digits as the real ones.
     */
    static List<Position> decoys(Position position) {
        return java.util.stream.Stream.of(7.1234567, 13.7654321, 19.2468013, 23.9753102).map(shift -> new Position(
                (position.latitude() + shift) % 90, (position.longitude() + 2 * shift) % 180)).toList();
    }

    /** Gives every number of a file to a sink, in each form in which it may be one of degrees. */
    private static void numbers(byte[] file, Sink sink) {
        for (var order : List.of(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)) {
            var first = order == ByteOrder.BIG_ENDIAN ? 0 : LITTLE;
            var data = ByteBuffer.wrap(file).order(order);
            for (var at = 0; at + 4 <= file.length; at++) {
                var number = data.getInt(at);
                var form = first + 1;
                floating(sink, at, form++, Float.intBitsToFloat(number));
                for (var scale : SCALES) {
                    degrees(sink, at, form++, Math.abs(number / scale));
                }
                for (var scale : MINUTE_SCALES) {
                    degrees(sink, at, form++, minutes(Math.abs(number / scale)));
                }
                radians(sink, at, first + 14, Float.intBitsToFloat(number));
                if (at + 8 > file.length) {
                    continue;
                }
                var wide = data.getDouble(at);
                floating(sink, at, first + DOUBLE, wide);
                radians(sink, at, first + RADIAN_DOUBLE, wide);
                degrees(sink, at, first + 16, Math.abs(data.getLong(at) / 1e9));
                var whole = rational(data, at);
                if (!(whole <= 180)) {
                    continue;
                }
                degrees(sink, at, first + 17, whole);
                if (at + 16 <= file.length) {
                    var minutes = whole + rational(data, at + 8) / 60;
                    degrees(sink, at, first + 18, minutes);
                    if (at + 24 <= file.length) {
                        degrees(sink, at, first + 13, minutes + rational(data, at + 16) / 3600);
                    }
                }
            }
        }
        for (var at = 0; at < file.length; at++) {
            variable(sink, file, at);
        }
        texts(new String(file, StandardCharsets.ISO_8859_1), 0, 1, sink);
        for (var charset : List.of(StandardCharsets.UTF_16LE, StandardCharsets.UTF_16BE)) {
            for (var start = 0; start < 2 && start < file.length; start++) {
                texts(new String(file, start, file.length - start, charset), start, 2, sink);
            }
        }
    }

    private static void add(List<Found> found, int at, int form, double degrees, double wanted, double limit) {
        var error = Math.abs(degrees - wanted);
        if (error < limit) {
            // a round number of degrees is one that files are full of
            var exact = error < EXACT && (form % LITTLE == DOUBLE || form % LITTLE == RADIAN_DOUBLE)
                    && Math.abs(wanted * 1000 - Math.rint(wanted * 1000)) > EXACT;
            found.add(new Found(at, form, exact ? -1 : error));
        }
    }

    /** Takes a number that may be one of degrees; the comparison leaves out what is no number. */
    private static void degrees(Sink sink, int at, int form, double degrees) {
        if (degrees <= 180 + SAME) {
            sink.degrees(at, form, degrees, SAME);
        }
    }

    /** Takes a number that may be one of degrees, or of degrees and minutes ({@code dddmm.mmmm}). */
    private static void floating(Sink sink, int at, int form, double number) {
        var value = Math.abs(number);
        degrees(sink, at, form, value);
        if (value > 100) {
            degrees(sink, at, form, minutes(value));
        }
    }

    private static void radians(Sink sink, int at, int form, double number) {
        degrees(sink, at, form, Math.toDegrees(Math.abs(number)));
    }

    /** {@return the degrees of a number that is {@code dddmm.mmmm}} */
    private static double minutes(double value) {
        return Math.floor(value / 100) + value % 100 / 60;
    }

    /** {@return the value of an unsigned rational, or no number} */
    private static double rational(ByteBuffer data, int at) {
        var denominator = data.getInt(at + 4) & 0xFFFFFFFFL;
        return denominator == 0 ? Double.NaN : (double) (data.getInt(at) & 0xFFFFFFFFL) / denominator;
    }

    /** Takes a variable-length integer of protocol buffers; one of fewer than 3 bytes is less than a quarter degree. */
    private static void variable(Sink sink, byte[] file, int at) {
        var value = 0L;
        for (var i = 0; i < 10 && at + i < file.length; i++) {
            value |= (long) (file[at + i] & 0x7F) << 7 * i;
            if (file[at + i] >= 0) {
                if (i >= 2) {
                    degrees(sink, at, 19, Math.abs(((value >>> 1) ^ -(value & 1)) / 1e7));
                    degrees(sink, at, 20, Math.abs(value / 1e7));
                }
                return;
            }
        }
    }

    private static void texts(String file, int start, int width, Sink sink) {
        var text = TEXT.matcher(file);
        for (var at = 0; text.find(at); at = text.start() + 1) {
            var from = start + width * text.start();
            if (text.group(1) != null || text.group(6) != null) {
                floating(sink, from, AS_TEXT, Double.parseDouble(text.group(6) != null ? text.group(6) : text.group(1)
                        + "." + text.group(2)));
                continue;
            }
            var minutes = Integer.parseInt(text.group(3)) + Double.parseDouble(text.group(4)) / 60;
            degrees(sink, from, AS_TEXT, minutes);
            if (text.group(5) != null) {
                sink.degrees(from, AS_TEXT, minutes + Double.parseDouble(text.group(5)) / 3600, SAME_SECOND);
            }
        }
    }

    /** {@return whether a value is the name of a place, not a code or a number} */
    static boolean isName(String value) {
        return NAME.matcher(value).matches();
    }

    /** Counts how often a text is in a file, as UTF-8 and as UTF-16 in both orders, in capitals or not. */
    private static long count(byte[] file, String text, List<int[]> within) {
        var count = 0L;
        var bytes = lower(file);
        for (var charset : List.of(StandardCharsets.UTF_8, StandardCharsets.UTF_16LE, StandardCharsets.UTF_16BE)) {
            var name = lower(text.getBytes(charset));
            for (var at = bytes.indexOf(name); at >= 0; at = bytes.indexOf(name, at + 1)) {
                var start = at;
                count += within == null || within.stream().anyMatch(note -> start >= note[0] && start < note[1]) ? 1 : 0;
            }
        }
        return count;
    }

    /** {@return bytes as a text that has a character for each, the letters of ASCII in lower case} */
    private static String lower(byte[] bytes) {
        var lower = bytes.clone();
        for (var i = 0; i < lower.length; i++) {
            lower[i] += (byte) (lower[i] >= 'A' && lower[i] <= 'Z' ? 'a' - 'A' : 0);
        }
        return new String(lower, StandardCharsets.ISO_8859_1);
    }

    /**
     * Judges what a removal of the location did to the maker notes of a file, and searches the bytes of the file for the
     * places the original holds. A note that holds a place or the city of a clock may be edited, or dropped if that cannot be
     * done safely, which is reported with the camera; any other must stay as it is.
     *
     * @param name the name of the file
     * @param before the original
     * @param after the edited file
     * @param places the tags of the original that hold a place
     * @param outcome where what is wrong is recorded
     * @return whether a note was edited or moved, so that {@link #damaged} has to compare what it says
     */
    static boolean judge(String name, byte[] before, byte[] after, List<ExifTool.Tag> places,
                         PrivacyJudge.Outcome outcome) throws IOException {
        var notes = of(before);
        var left = of(after);
        var held = places.stream().anyMatch(tag -> tag.inMakerNote() && !PrivacyJudge.isSetting(tag));
        var clock = places.stream().anyMatch(tag -> tag.inMakerNote() && PrivacyJudge.isClockCity(tag.name()));
        // the notes in which something of it is found, by index
        var holding = new java.util.TreeSet<Integer>();
        var positions = positions(places);
        outcome.searched(!positions.isEmpty());
        // the positions, and behind them the made-up ones
        var wanted = new ArrayList<>(positions);
        positions.forEach(position -> wanted.addAll(decoys(position)));
        if (!positions.isEmpty()) {
            for (var at : search(before, positions).stream().flatMap(List::stream).toList()) {
                java.util.stream.IntStream.range(0, notes.size()).filter(i -> at >= notes.get(i)[0]
                        && at < notes.get(i)[1]).forEach(holding::add);
            }
            for (var i = 0; i < notes.size(); i++) {
                var note = notes.get(i);
                var inside = Packed.of(Arrays.copyOfRange(before, note[0], note[1]));
                outcome.whole(name + ", its maker note before the edit", inside);
                for (var content : inside.parts()) {
                    if (search(content, positions).stream().anyMatch(found -> !found.isEmpty())) {
                        holding.add(i);
                    }
                }
            }
            var found = search(after, wanted);
            for (var at : found.subList(0, positions.size()).stream().flatMap(List::stream).toList()) {
                outcome.breaks(left.stream().anyMatch(note -> at >= note[0] && at < note[1]) ? "maker-note" : "bytes",
                        name + " (the bytes of a position)");
                outcome.holds(name);
            }
            found.subList(positions.size(), wanted.size()).forEach(decoy -> outcome.chance(!decoy.isEmpty()));
            var parts = Packed.of(after);
            outcome.whole(name, parts);
            for (var content : parts.parts()) {
                var packed = search(content, wanted);
                if (packed.subList(0, positions.size()).stream().anyMatch(one -> !one.isEmpty())) {
                    outcome.breaks("bytes", name + " (a position in a packed part)");
                    outcome.holds(name);
                }
                packed.subList(positions.size(), wanted.size()).forEach(decoy -> outcome.chance(!decoy.isEmpty()));
            }
        }
        for (var tag : places) {
            var text = tag.value().strip();
            var city = tag.inMakerNote() && PrivacyJudge.isClockCity(tag.name());
            if (!isName(text) || PrivacyJudge.isSetting(tag) && !city) {
                continue;
            }
            if (city) {
                if (count(after, text, left) > 0) {
                    outcome.breaks("clock-city", name + " (the text of " + tag.key() + ")");
                }
                continue;
            }
            for (var i = 0; i < notes.size(); i++) {
                if (count(before, text, List.of(notes.get(i))) > 0) {
                    holding.add(i);
                }
            }
            // what is outside the notes may be a caption that keeps the word; the tags outside them ExifTool judges
            if (count(after, text, left) > 0 || tag.inMakerNote()
                    && count(after, text, null) > count(before, text, null) - count(before, text, notes)) {
                outcome.breaks("maker-note", name + " (the text of " + tag.key() + ")");
                outcome.holds(name);
            }
        }
        var original = Parts.of(before);
        var kept = Parts.of(after);
        var missing = parts(original, PATH).size() - parts(kept, PATH).size();
        // of several notes, those without a place stay; where the bytes do not tell which one holds it, any may
        var free = clock || held && holding.isEmpty() ? parts(original, PATH).size() : holding.size();
        if (missing > 0 && missing <= free) {
            outcome.gaveUp(name);
        } else if (missing > 0) {
            // a note whose bytes are not in the file cannot be kept: the list of differences names these files
            outcome.breaks(missing <= original.malformed().entrySet().stream().filter(entry -> entry.getKey().endsWith(
                    PATH)).mapToInt(Map.Entry::getValue).sum() ? "malformed-entry:" + name.replaceFirst(" rebuilt$", "")
                    + "/" + PATH : "maker-note.dropped", name);
        }
        var changed = new ArrayList<>(parts(kept, PATH));
        parts(original, PATH).forEach(changed::remove);
        if (!changed.isEmpty() && changed.size() + Math.max(0, missing) > free) {
            outcome.breaks("maker-note.changed", name);
        }
        if (missing > 0) {
            return false;
        }
        var same = parts(original, PATH).equals(parts(kept, PATH));
        return !same || !parts(original, PATH + " position").equals(parts(kept, PATH + " position"));
    }

    private static List<String> parts(Parts parts, String path) {
        return parts.all().entrySet().stream().filter(part -> part.getKey().endsWith(path))
                .flatMap(part -> part.getValue().stream()).sorted().toList();
    }

    /**
     * Checks that edited and moved maker notes still say all they said besides the place, unknown tags included.
     *
     * @param pairs the original and the edited file, by name
     * @param extension the extension of the files
     * @param outcome where what is wrong is recorded
     * @param run the run, which records ExifTool as a judge
     */
    static void damaged(Map<String, byte[][]> pairs, String extension, PrivacyJudge.Outcome outcome, CaseRun run)
            throws IOException {
        var directory = Files.createTempDirectory(Scratch.directory("privacy"), "note");
        var files = new ArrayList<Path>();
        try {
            for (var pair : pairs.values()) {
                for (var file : pair) {
                    files.add(Files.write(directory.resolve(files.size() + extension), file));
                }
            }
            var listed = ExifTool.list(run, files, "-u", "-MakerNotes:all");
            var index = 0;
            for (var name : pairs.keySet()) {
                var original = files.get(index++);
                var edited = rest(listed.get(files.get(index++)));
                List<String> misplaced = null;
                for (var tag : rest(listed.get(original)).entrySet()) {
                    if (tag.getValue().equals(edited.get(tag.getKey()))) {
                        continue;
                    }
                    if (misplaced == null) {
                        misplaced = ExifTool.misplaced(original);
                    }
                    // where the original has a wrong offset ExifTool reads whatever is there
                    if (!misplaced.contains(tag.getKey().substring(tag.getKey().indexOf(':') + 1))) {
                        outcome.breaks("maker-note.damaged", name + " (" + tag.getKey() + ")");
                    }
                }
            }
        } finally {
            for (var file : files) {
                Files.delete(file);
            }
            Files.delete(directory);
        }
    }

    private static Map<String, List<String>> rest(List<ExifTool.Tag> tags) {
        var rest = new TreeMap<String, List<String>>();
        tags.stream().filter(tag -> tag.inMakerNote() && !PrivacyJudge.isPlace(tag.group(), tag.category(), tag.name()))
                .forEach(tag -> rest.computeIfAbsent(tag.key(), key -> new ArrayList<>()).add(tag.value()));
        return rest;
    }
}
