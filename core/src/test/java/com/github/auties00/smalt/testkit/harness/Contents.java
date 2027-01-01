package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Oracle;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Everything the outside tools and the structural walk say about a file, compared with what they say after an edit: only
 * what the edit declares may differ. Each difference breaks a rule named after the thing that differs ({@code part:},
 * {@code tag:}, {@code stream:} and so on), so that a listed difference covers that thing and no other.
 */
public final class Contents {
    /**
     * What every edit may change: positions of data that moves, sizes that follow from other changes, and free space. The
     * walk of the parts looks up what a position locates, and ffprobe the packets, so a stale one still shows.
     */
    private static final Pattern MECHANICAL_PARTS = Pattern.compile(".*/(stco|co64|iloc|sidx|tfra|mfro|free|skip|wide"
            + "|Void|CRC-32|SeekHead.*|JUNK|PADDING|pad |FLLR)|(free|skip|wide|sidx)|flac/block 1|.*/MPF/kind");

    /**
     * The same for the tags of ExifTool, which gives positions and lengths as tags, and the digest that names
     * the second part of an XMP packet too long for one segment. It also lists the level of a Matroska
     * tag only where the file writes it, default or not; the walk of the parts judges that one.
     */
    private static final Pattern MECHANICAL_TAGS = Pattern.compile(".*:(.*Offsets?|PreviewImageStart|MPImageStart"
            + "|MPImageLength|MediaDataSize|ID3Size|TargetTypeValue|HasExtendedXMP|NextTrackID"
            + "|JpgFromRawStart|OtherImageStart|DirectoryItemLength|ExifByteOrder)");

    /** Streams are listed by ffprobe with these fields, which describe the file on the disk or derive from its size. */
    private static final Pattern DERIVED = Pattern.compile("format/(filename|size|bit_rate|probe_score)"
            + "|streams/\\d+/(bit_rate|extradata_size)");

    private static final Pattern FRAMES = Pattern.compile("packets/0|streams/0/(nb_read_packets|duration.*)"
            + "|format/duration");

    /** ExifTool gives up on a directory at such an entry, and does not list the entries after it. */
    private static final Pattern GIVEN_UP = Pattern.compile("Bad format \\(\\d+\\) for \\w+ entry \\d+");

    /** The directories that ExifTool then leaves out. */
    private static final Pattern EXIF = Pattern.compile("(IFD\\d|ExifIFD|InteropIFD|GPS):.*");

    private final Path file;
    private final Map<String, List<String>> tags = new TreeMap<>();
    private final Parts parts;
    private final Map<String, String> streams = new TreeMap<>();
    private final List<String> warnings;
    private List<String> misplaced;

    private Contents(CaseRun run, Path file, List<ExifTool.Tag> listed, Parts parts, boolean media) throws IOException {
        this.file = file;
        this.parts = parts;
        warnings = listed.stream().filter(tag -> tag.name().equals("Warning")).map(ExifTool.Tag::value)
                // where the bytes are that it warns of moves with them
                .map(warning -> warning.replaceAll("0x[0-9a-f]+", "0x"))
                // these two are about ExifTool: it takes directories at the same offset in two chunks for a loop, and it
                // cannot tell the two ways to write some sizes of an ID3v2.4 frame apart, which mutagen judges
                .filter(warning -> !warning.contains("references previous") && !warning.equals("Invalid ID3 frame size"))
                .sorted()
                .toList();
        for (var tag : listed) {
            // a composite tag is computed from the others, and would only repeat what they show
            if (!ExifTool.OUTSIDE.contains(tag.group()) && !tag.type().equals("Composite")) {
                // ExifTool names the undetermined language where a Matroska file writes that default
                tags.computeIfAbsent(tag.key().replaceFirst("^(Matroska:.*)-und$", "$1"),
                        // an XMP container with nothing in it is empty with or without a line break between its tags,
                        // and ExifTool gives the spaces of a blank Exif text only if no zero ends it
                        key -> new ArrayList<>()).add(tag.group().matches("XMP.*|IFD\\d|ExifIFD")
                        && tag.value().isBlank() ? "" : tag.value());
            }
        }
        if (media) {
            var answer = run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-show_format",
                    "-show_streams", "-show_chapters", "-show_packets", "-show_data_hash", "sha256",
                    // what the file says of a packet, not what ffmpeg makes of its contents
                    "-fflags", "+nofillin+noparse", file.toString());
            flatten("format", Json.at(answer, "format"));
            flatten("streams", Json.at(answer, "streams"));
            flatten("chapters", Json.at(answer, "chapters"));
            var packets = new TreeMap<String, StringBuilder>();
            for (var packet : Json.list(answer, "packets")) {
                var fields = new StringBuilder();
                for (var name : List.of("pts", "dts", "duration", "flags", "data_hash", "side_data_list")) {
                    fields.append(Json.write(Json.at(packet, name))).append(' ');
                }
                packets.computeIfAbsent("packets/" + Json.at(packet, "stream_index"), key -> new StringBuilder())
                        .append(fields).append('\n');
            }
            packets.forEach((stream, list) -> streams.put(stream, list.toString()));
        }
    }

    /**
     * Describes pictures.
     *
     * @param run the run, which records the judges
     * @param files the files
     * @return their contents
     */
    public static List<Contents> pictures(CaseRun run, List<Path> files) throws IOException {
        return of(run, files, false);
    }

    /**
     * Describes audio and video files, their packets included.
     *
     * @param run the run, which records the judges
     * @param files the files
     * @return their contents
     */
    public static List<Contents> media(CaseRun run, List<Path> files) throws IOException {
        return of(run, files, true);
    }

    /** Describes a color profile in a file of its own, which has no parts here. */
    static Contents profile(CaseRun run, Path file) throws IOException {
        return new Contents(run, file, ExifTool.list(run, List.of(file)).get(file), Parts.none(), false);
    }

    private static List<Contents> of(CaseRun run, List<Path> files, boolean media) throws IOException {
        var contents = new ArrayList<Contents>();
        for (var entry : ExifTool.list(run, files).entrySet()) {
            contents.add(new Contents(run, entry.getKey(), entry.getValue(), Parts.of(Files.readAllBytes(
                    entry.getKey())), media));
        }
        return contents;
    }

    private void flatten(String path, Object value) {
        switch (value) {
            case null -> {
            }
            // the names of tags have no case (Vorbis comment specification, Matroska tags)
            case Map<?, ?> map -> map.forEach((key, item) -> flatten(path + "/" + (path.endsWith("/tags")
                    ? key.toString().toLowerCase(java.util.Locale.ROOT) : key), item));
            case List<?> list -> {
                for (var i = 0; i < list.size(); i++) {
                    flatten(path + "/" + i, list.get(i));
                }
            }
            default -> streams.put(path, value.toString());
        }
    }

    /**
     * What an edit declares that it changes.
     *
     * @param parts whether it may change the parts of a path
     * @param tags whether it may change a tag of ExifTool, given as {@code group:name}
     * @param streams whether it may change a field of ffprobe
     * @param rewritten whether it may write the bytes of a part anew, as a writer of text tags does with another
     *        character encoding or padding; the part must stay, and what it says is judged by the tools that read tags
     */
    public record Declared(Predicate<String> parts, Predicate<String> tags, Predicate<String> streams,
                           Predicate<String> rewritten) {
        /**
         * Returns what the given expressions match, each against the whole name.
         *
         * @param parts matches paths of parts
         * @param tags matches tags
         * @param streams matches fields of ffprobe
         * @return the declaration
         */
        public static Declared of(String parts, String tags, String streams) {
            return new Declared(Pattern.compile(parts).asMatchPredicate(), Pattern.compile(tags).asMatchPredicate(),
                    Pattern.compile(streams).asMatchPredicate(), path -> false);
        }
    }

    /**
     * States that a file after an edit differs from this one only by what the edit declares. Values are not repeated in
     * the messages: the files of cameras hold real people's data.
     *
     * @param run the run
     * @param after the contents after the edit
     * @param declared what the edit declares
     * @param edit the name of the edit, which starts the names of the rules, so that one case can hold several edits
     * @param name names the file in the messages, or is empty
     */
    public void sameBut(CaseRun run, Contents after, Declared declared, String edit, String name) {
        var where = name.isEmpty() ? "" : name + ": ";
        var rule = edit + "/";
        run.expect(rule + "compared", !parts.all().isEmpty() && !(tags.isEmpty() && streams.isEmpty()),
                where + "nothing to compare in " + file);
        parts.differences(after.parts).forEach((path, what) -> {
            if (!MECHANICAL_PARTS.matcher(path).matches() && !declared.parts().test(path)
                    && !(what.equals("changed") && declared.rewritten().test(path)
                    && parts.sameValues(path, after.parts))) {
                // an entry that no reader can take a value from is named with its file, for the list of differences
                var lost = parts.all().getOrDefault(path, List.of()).size()
                        - after.parts.all().getOrDefault(path, List.of()).size();
                run.expect(lost > 0 && lost <= parts.malformed().getOrDefault(path, 0) ? "malformed-entry:" + name
                        + "/" + path : rule + "part:" + path, false, where + what);
            }
        });
        var givenUp = warnings.stream().anyMatch(warning -> GIVEN_UP.matcher(warning).find());
        differences(tags, after.tags).forEach((tag, what) -> {
            // the parts, which compare the entries themselves, judge what ExifTool did not read or reads by chance
            if (!MECHANICAL_TAGS.matcher(tag).matches() && !declared.tags().test(tag)
                    && !(what.equals("new") && givenUp && EXIF.matcher(tag).matches())
                    && (what.equals("lost") || !misplaced().contains(tag.substring(tag.lastIndexOf(':') + 1)))) {
                run.expect(rule + "tag:" + tag, false, where + what);
            }
        });
        // ffmpeg takes tags after the audio of an MP3 file for frames: the frames are the same if their bytes are
        var frames = parts.all().containsKey("frames") && parts.all().get("frames").equals(after.parts.all().get(
                "frames"));
        differences(streams, after.streams).forEach((field, what) -> {
            if (!DERIVED.matcher(field).matches() && !(frames && FRAMES.matcher(field).matches())
                    && !declared.streams().test(field)) {
                run.expect(rule + "stream:" + field, false, where + what);
            }
        });
        var added = new ArrayList<>(after.warnings);
        warnings.forEach(added::remove);
        run.expect(rule + "warnings", added.isEmpty(), where + "ExifTool warns of the edited file only: " + added);
    }

    /** {@return the tags that a maker note puts where they cannot be, asked for only when one of the file differs} */
    private List<String> misplaced() {
        if (misplaced == null) {
            try {
                misplaced = ExifTool.misplaced(file);
            } catch (IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        }
        return misplaced;
    }

    private static <T> Map<String, String> differences(Map<String, T> before, Map<String, T> after) {
        var differences = new TreeMap<String, String>();
        before.forEach((key, value) -> {
            // the order of repeated tags is that in which ExifTool goes through the file and its own tables
            if (!(value instanceof List<?> list && after.get(key) instanceof List<?> other ? sorted(list).equals(sorted(
                    other)) : value.equals(after.get(key)))) {
                differences.put(key, after.containsKey(key) ? "changed" : "lost");
            }
        });
        after.keySet().stream().filter(key -> !before.containsKey(key)).forEach(key -> differences.put(key, "new"));
        return differences;
    }

    private static List<String> sorted(List<?> values) {
        return values.stream().map(Object::toString).sorted().toList();
    }

    /** {@return the values of a tag, by its group and name} */
    public List<String> tag(String key) {
        return tags.getOrDefault(key, List.of());
    }

    /** {@return the values of a tag by its name, in whatever group it is} */
    public List<String> tagNamed(String name) {
        return tags.entrySet().stream().filter(entry -> entry.getKey().endsWith(":" + name))
                .flatMap(entry -> entry.getValue().stream()).toList();
    }

    /** {@return the file} */
    public Path file() {
        return file;
    }

    /** {@return the values of every tag, by group and name} */
    public Map<String, List<String>> tags() {
        return tags;
    }

    /** {@return the fields of ffprobe by their paths} */
    public Map<String, String> fields() {
        return streams;
    }

    /** {@return a field of ffprobe by its path, or {@code null}} */
    public String field(String path) {
        return streams.get(path);
    }

    /** {@return the structural parts} */
    public Parts parts() {
        return parts;
    }
}
