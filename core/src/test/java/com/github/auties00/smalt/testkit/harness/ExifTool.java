package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Oracle;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Asks ExifTool for the tags of many files in one process, embedded documents and duplicates included.
 */
public final class ExifTool {
    /** The options that name a tag by every group it is in, so that two tags of a file never share a name. */
    private static final List<String> OPTIONS = List.of("-charset", "filename=utf8", "-m", "-a", "-ee3", "-n", "-s", "-j",
            "-api", "LargeFileSupport=1", "-G:0:1:2:3:4:5");

    /**
     * One tag of a file.
     *
     * @param type the kind of metadata, ExifTool's family 0, for example {@code EXIF} or {@code MakerNotes}
     * @param group the specific location, family 1, for example {@code IFD0} or {@code XMP-dc}
     * @param category what the tag is about, family 2, for example {@code Location}
     * @param document the embedded document, family 3, {@code Main} for the file itself
     * @param copy the number of the copy, family 4, empty for the first
     * @param path where in the file it is, family 5, for example {@code JPEG-APP1-IFD0-GPS}
     * @param name the name
     * @param value the value, without print conversion
     */
    public record Tag(String type, String group, String category, String document, String copy, String path, String name,
                      String value) {
        /** {@return the group and the name, for example {@code XMP-dc:Title}} */
        public String key() {
            return group + ":" + name;
        }

        /** {@return whether the tag is in the maker note of an Exif directory} */
        public boolean inMakerNote() {
            return type.equals("MakerNotes") && path.contains("ExifIFD");
        }
    }

    private ExifTool() {
        throw new AssertionError();
    }

    /**
     * Lists the tags of files.
     *
     * @param run the run, which records ExifTool as its judge
     * @param files the files
     * @param selection the tags to list, for example {@code -Location:all}; every tag if empty
     * @return the tags of each file, in the order of the files
     * @throws IllegalStateException if ExifTool does not answer for every file, or cannot read one
     */
    public static Map<Path, List<Tag>> list(CaseRun run, List<Path> files, String... selection) throws IOException {
        var tags = new LinkedHashMap<Path, List<Tag>>();
        if (files.isEmpty()) {
            return tags;
        }
        var arguments = new ArrayList<>(OPTIONS);
        arguments.addAll(List.of(selection));
        if (selection.length > 0) {
            // what ExifTool could not read is asked for too: a file it gives up on would look clean
            arguments.add("-ExifTool:Error");
            arguments.add("-ExifTool:Warning");
        }
        // ExifTool does not read CAF; what ffprobe and the walk of the parts say stands alone there
        var unread = files.stream().filter(file -> file.toString().endsWith(".caf")).toList();
        unread.forEach(file -> tags.put(file, List.of()));
        files = files.stream().filter(file -> !unread.contains(file)).toList();
        if (files.isEmpty()) {
            return tags;
        }
        files.forEach(file -> arguments.add(file.toAbsolutePath().toString().replace('\\', '/')));
        var list = Files.createTempFile("exiftool-", ".args");
        try {
            Files.write(list, arguments);
            var answer = Json.list(run.judgeJson(Oracle.Tool.EXIFTOOL, "-@", list.toString()));
            if (answer.size() != files.size()) {
                throw new IllegalStateException("ExifTool answers for " + answer.size() + " of " + files.size()
                        + " files");
            }
            for (var i = 0; i < files.size(); i++) {
                var entry = (Map<?, ?>) answer.get(i);
                var file = files.get(i);
                if (!Path.of(entry.get("SourceFile").toString()).equals(file.toAbsolutePath())) {
                    throw new IllegalStateException("ExifTool answers for " + entry.get("SourceFile") + ", not " + file);
                }
                tags.put(file, tags(file, entry));
            }
        } finally {
            Files.delete(list);
        }
        return tags;
    }

    /**
     * Returns which files ExifTool gives up on.
     *
     * @param files the files
     * @return those it cannot read
     */
    public static List<Path> unreadable(List<Path> files) throws IOException {
        var list = Files.createTempFile("exiftool-", ".args");
        try {
            var arguments = new ArrayList<>(List.of("-charset", "filename=utf8", "-j", "-ExifTool:Error"));
            files.forEach(file -> arguments.add(file.toAbsolutePath().toString().replace('\\', '/')));
            Files.write(list, arguments);
            var answer = Json.list(Json.parse(new String(Oracle.execute(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(5), null,
                    List.of("-@", list.toString())).stdout(), java.nio.charset.StandardCharsets.UTF_8)));
            var unreadable = new ArrayList<Path>();
            for (var i = 0; i < answer.size(); i++) {
                if (Json.at(answer.get(i), "Error") != null) {
                    unreadable.add(files.get(i));
                }
            }
            return unreadable;
        } finally {
            Files.delete(list);
        }
    }

    /**
     * Returns the tags with an offset that ExifTool warns of: it reads what lies there by chance, which is
     * something else once the file is longer.
     *
     * @param file the file
     * @return their names
     */
    public static List<String> misplaced(Path file) throws IOException {
        // the listing leaves minor warnings out; the exit code only tells whether the file could be read
        var said = new String(Oracle.execute(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1), null, List.of("-charset",
                "filename=utf8", "-validate", "-a", "-s3", "-Warning", file.toString())).stdout(),
                java.nio.charset.StandardCharsets.UTF_8);
        return java.util.regex.Pattern.compile("(?:Bad offset for \\w+|Suspicious \\w+ offset for) (\\w+)")
                .matcher(said).results().map(result -> result.group(1)).toList();
    }

    private static List<Tag> tags(Path file, Map<?, ?> entry) {
        var tags = new ArrayList<Tag>();
        for (var field : entry.entrySet()) {
            var name = field.getKey().toString();
            if (name.equals("SourceFile")) {
                continue;
            }
            var groups = name.split(":", -1);
            if (groups.length != 7) {
                throw new IllegalStateException("not seven groups: " + name);
            }
            var value = field.getValue() == null ? "" : field.getValue() instanceof String text ? text
                    : Json.write(field.getValue());
            if (groups[6].equals("Error")) {
                throw new IllegalStateException("ExifTool cannot read " + file.getFileName() + ": " + value);
            }
            tags.add(new Tag(groups[0], groups[1], groups[2], groups[3], groups[4], groups[5], groups[6], value));
        }
        return tags;
    }

    /**
     * Runs ExifTool to write files and returns what it says. Its exit code tells whether every file was written, which a
     * batch that tries several values does not expect, so the caller has to look at the files.
     *
     * @param arguments the arguments, one for each line of an argument file; {@code -execute} separates commands
     * @return the messages
     */
    public static String write(List<String> arguments) throws IOException {
        Oracle.assume(Oracle.Tool.EXIFTOOL);
        var list = Files.createTempFile("exiftool-", ".args");
        try {
            var all = new ArrayList<>(List.of("-charset", "filename=utf8"));
            all.addAll(arguments);
            Files.write(list, all);
            var result = Oracle.execute(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(5), null, List.of("-@", list.toString()));
            return result.stderr();
        } finally {
            Files.delete(list);
        }
    }

    /**
     * One entry of ExifTool's list of the tags it knows.
     *
     * @param table the table, for example {@code XMP::exif}
     * @param type the family 0 group
     * @param group the family 1 group
     * @param category the family 2 group
     * @param id the identifier in the file
     * @param name the name
     * @param format the type of the value, {@code ?} where ExifTool does not say
     * @param writable whether ExifTool writes the tag
     */
    public record Known(String table, String type, String group, String category, String id, String name, String format,
                        boolean writable) {
    }

    private static final Pattern ATTRIBUTE = Pattern.compile("(\\w+)='([^']*)'");

    /** ExifTool's own list of its tags, as the XML it writes. */
    private static final Recipe KNOWN = Recipe.java("exiftool -listx", "xml", List.of(), (inputs, output) ->
            Files.write(output, Oracle.run(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(5), List.of("-listx"))));

    /** {@return every tag ExifTool knows} */
    public static List<Known> known() throws Exception {
        var known = new ArrayList<Known>();
        Map<String, String> table = Map.of();
        for (var line : Files.readAllLines(Corpus.file(KNOWN))) {
            if (line.startsWith("<table ")) {
                table = attributes(line);
            } else if (line.startsWith(" <tag ")) {
                var tag = attributes(line);
                known.add(new Known(table.get("name"), table.get("g0"), tag.getOrDefault("g1", table.get("g1")),
                        tag.getOrDefault("g2", table.get("g2")), tag.get("id"), tag.get("name"), tag.get("type"),
                        tag.get("writable").equals("true")));
            }
        }
        if (known.size() < 10_000) {
            throw new IllegalStateException("only " + known.size() + " tags in ExifTool's list");
        }
        return known;
    }

    private static Map<String, String> attributes(String line) {
        var attributes = new LinkedHashMap<String, String>();
        var matcher = ATTRIBUTE.matcher(line);
        while (matcher.find()) {
            attributes.put(matcher.group(1), matcher.group(2).replace("&lt;", "<").replace("&gt;", ">")
                    .replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&"));
        }
        return attributes;
    }

    /** The groups that describe the file on the disk and the run of ExifTool, not the contents. */
    public static final Set<String> OUTSIDE = Set.of("System", "ExifTool");
}
