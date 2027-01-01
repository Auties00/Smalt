package com.github.auties00.smalt.harness.edits;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.container.AttachedPicture;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.metadata.TagWriteOptions;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Contents;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.Planted;
import com.github.auties00.smalt.testkit.harness.RichImages;
import com.github.auties00.smalt.testkit.harness.RichMedia;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** What the edits of the tags of audio and video files change besides the tag they are asked to. */
@Tag("harness")
@Tag("harness-edits")
@DisplayName("Edits: the tags of audio and video files")
public class TagEditTest {
    /**
     * One edit.
     *
     * @param name the name
     * @param change makes the new tags of the old
     * @param tag the words that name the tag in the formats' own vocabularies
     */
    private record Edit(String name, Throwing change, String tag) {
    }

    @FunctionalInterface
    private interface Throwing {
        MediaTags apply(MediaTags tags) throws Exception;
    }

    private static final List<Edit> EDITS = List.of(
            new Edit("nothing", tags -> tags, "(?!)"),
            new Edit("title", tags -> tags.toBuilder().set(StandardTag.TITLE, "A new title").build(),
                    "title|TITLE|TIT2|INAM|NAME|\u00A9nam|TT2"),
            new Edit("genre", tags -> tags.toBuilder().set(StandardTag.GENRE, "Ambient").build(),
                    "genre|GENRE|TCON|IGNR|\u00A9gen|gnre"),
            new Edit("cover", tags -> tags.toBuilder().pictures(List.of(AttachedPicture.of(
                    AttachedPicture.Type.FRONT_COVER, "image/png", "", Files.readAllBytes(Corpus.file(
                            RichImages.plain("png")))))).build(), "covr|APIC|METADATA_BLOCK_PICTURE|block 6"));

    /**
     * The parts that hold the text tags, in the forms of the formats, with the box that says what kind of list follows and
     * the version of the ID3 tag. The tables of a transport stream hold the name of the service.
     */
    private static final String TEXT = "(.*/)?(id3v2|ID3|id3)/(T...|COMM|version)|id3v1|ape/(?!Cover).*"
            + "|AIF[FC]/(NAME|AUTH|ANNO|\\(c\\))|WAVE/LIST INFO/.*|moov/udta/meta/(hdlr|ilst/(?!covr).*)|moov/udta/\u00A9..."
            + "|flac/comment/(?!METADATA).*|ogg/(OpusTags|vorbis)/(?!METADATA).*|caf/info|Segment/Info/Title"
            + "|Segment/Tags/Tag[^/]*/Simple .*|ts/0011";

    /** The names of the tags of a place, as ExifTool and ffprobe give them. */
    private static final String PLACE = "(?i:(.*[ _.-])?gps.*|((composition|recording)[ _]?)?location(-[a-z]{3}(-.*)?)?"
            + "|com\\.apple\\.quicktime\\.location\\..*)|(\\w*[a-z])?Location(Information|Name|Body|Role|Note|Date"
            + "|Accuracy.*|Coordinates|Latitude|Longitude|Altitude)?|GPS.*";

    /** The containers that have no place for a picture (README of core). */
    private static final Set<String> NO_COVER = Set.of("caf", "mpegts", "webm");

    /** A file after an edit, which either stayed in place or was written anew. */
    private record Edited(Edit edit, String plan, Path file) {
        String rule() {
            return edit.name() + "-" + plan;
        }
    }

    @TestFactory
    @DisplayName("an edit of one tag changes only that tag")
    Stream<DynamicTest> edits() throws Exception {
        return Check.of(TagEditTest.class).cases("tag", RichMedia.cases(RichMedia.files()), (media, run) -> edited(media,
                run, (before, edited) -> {
            var files = new ArrayList<>(List.of(before));
            edited.forEach(result -> files.add(result.file()));
            var contents = Contents.media(run, files);
            var matroska = media.format().equals("matroska") || media.format().equals("webm") ? matroska(before, run)
                    : null;
            for (var i = 0; i < edited.size(); i++) {
                var result = edited.get(i);
                contents.getFirst().sameBut(run, contents.get(i + 1), declared(Set.of(result.edit().name())),
                        result.rule(), "");
                if (result.edit().name().equals("cover")) {
                    cover(contents.get(i + 1), media.format(), result, run);
                }
                values(contents.getFirst(), contents.get(i + 1), Set.of(result.edit().name()), result.rule(), run);
                if (matroska != null) {
                    state(matroska, matroska(result.file(), run), declaredMatroska(result.edit()), result.rule()
                            + "/mkvtoolnix:", run);
                }
            }
        }));
    }

    /**
     * States that an edit of the tags of a file changed no part, no stream and none of the common tags but those it names.
     *
     * @param run the run
     * @param before the file before the edit
     * @param after the file after it
     * @param edited the common names of the tags that the edit is asked to change, or a name that is none of them
     * @param rule starts the names of the rules
     */
    public static void only(CaseRun run, Path before, Path after, Set<String> edited, String rule) throws Exception {
        var contents = Contents.media(run, List.of(before, after));
        var declared = declared(edited);
        // a first comment block names the library that wrote it, which has no default (RFC 9639, 8.6)
        var first = contents.getFirst().tag("Vorbis:Vendor").isEmpty();
        // ExifTool takes a bare AAC stream behind an ID3 tag for MP3; ffprobe compares what the stream is
        var renamed = contents.getFirst().tag("File:FileType").equals(List.of("AAC")) && contents.getLast().tag(
                "File:FileType").equals(List.of("MP3"));
        contents.getFirst().sameBut(run, contents.getLast(), new Contents.Declared(declared.parts(), tag -> first
                && tag.equals("Vorbis:Vendor") || renamed && tag.matches("AAC:.*|File:(FileType|FileTypeExtension"
                + "|MIMEType)") || declared.tags().test(tag), declared.streams(), declared.rewritten()), rule, "");
        // nor does it look for the encoder in the sound then
        values(contents.getFirst(), contents.getLast(), renamed ? java.util.stream.Stream.concat(edited.stream(),
                Stream.of("encoder")).collect(java.util.stream.Collectors.toSet()) : edited, rule, run);
    }

    @TestFactory
    @DisplayName("mutagen reads the same tags but the edited one")
    Stream<DynamicTest> mutagen() throws Exception {
        // the containers mutagen reads; it does not open a video of QuickTime's brand
        var formats = Set.of("mp4", "m4a", "mp3", "flac", "ogg", "wav", "aiff");
        return Check.of(TagEditTest.class).cases("tag-mutagen", RichMedia.cases(RichMedia.files().stream().filter(
                media -> formats.contains(media.format())).toList()), (media, run) -> edited(media, run,
                (before, edited) -> {
            var files = new ArrayList<>(List.of(before));
            edited.forEach(result -> files.add(result.file()));
            var listed = mutagen(files);
            run.measure("judge", "mutagen-inspect");
            for (var i = 0; i < edited.size(); i++) {
                var name = Pattern.compile(".*(" + edited.get(i).edit().tag() + ").*", Pattern.DOTALL
                        | Pattern.CASE_INSENSITIVE);
                var old = new TagValues();
                var now = new TagValues();
                var others = List.of(new TreeMap<String, String>(), new TreeMap<String, String>());
                for (var side : List.of(0, 1)) {
                    listed.get(side == 0 ? 0 : i + 1).forEach((key, value) -> {
                        for (var line : value.split("\n")) {
                            // a comment comes with its language and description in quotes before the text
                            if (!(side == 0 ? old : now).add(key, key.equals("COMM") ? line.substring(line.lastIndexOf(
                                    '=') + 1) : line)) {
                                others.get(side).merge(key.toUpperCase(java.util.Locale.ROOT), line, (a, b) -> a + "\n"
                                        + b);
                            }
                        }
                    });
                }
                state(others.getFirst(), others.getLast(), name.asMatchPredicate(), edited.get(i).rule() + "/mutagen:",
                        run);
                lost(old, now, Set.of(edited.get(i).edit().name()), edited.get(i).rule(), "mutagen", run);
            }
        }));
    }

    /**
     * Compares the pictures of the file with the one the edit asks for: as ffprobe takes them out, which reads one kind of
     * tag, and in the bytes, where each kind of tag that holds a cover has the picture once (an Ogg file in Base64).
     */
    private static void cover(Contents after, String format, Edited result, CaseRun run) throws Exception {
        var picture = Files.readAllBytes(Corpus.file(RichImages.plain("png")));
        var digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(
                picture));
        var pictures = 0;
        var others = 0;
        for (var i = 0; after.field("streams/" + i + "/index") != null; i++) {
            if ("1".equals(after.field("streams/" + i + "/disposition/attached_pic"))) {
                var packet = java.util.Objects.requireNonNullElse(after.field("packets/" + i), "");
                if (packet.toLowerCase(java.util.Locale.ROOT).contains(digest)) {
                    pictures++;
                } else {
                    others++;
                }
            }
        }
        // ffmpeg does not read the ID3 chunk of a WAV file
        run.expect(result.rule() + "/picture", others == 0 && (pictures == 1 || pictures == 0 && format.equals("wav")),
                "ffprobe finds the new picture " + pictures + " times and " + others + " others");
        if (!format.equals("ogg")) {
            var bytes = Files.readAllBytes(after.file());
            var found = 0;
            for (var at = Planted.indexOf(bytes, picture, 0); at >= 0; at = Planted.indexOf(bytes, picture, at + 1)) {
                found++;
            }
            var tags = after.parts().all().keySet().stream().filter(part -> part.matches(
                    "(.*/)?(covr/data|APIC)|ape/Cover Art.*|flac/block 6|Segment/Attachments/File .*\\.png/465c")).count();
            run.expect(result.rule() + "/picture-bytes", found == tags && found > 0, "the picture is there whole "
                    + found + " times, in " + tags + " tags");
        }
    }

    /**
     * Compares the values of the common tags as ExifTool and as ffprobe read them. ExifTool lists the tags of every
     * format in the file, so there a value that no tag held before is a change too; ffprobe stops at the first format.
     */
    private static void values(Contents before, Contents after, Set<String> edited, String rule, CaseRun run) {
        var tags = List.of(new TagValues(), new TagValues());
        var fields = List.of(new TagValues(), new TagValues());
        for (var side : List.of(0, 1)) {
            var contents = side == 0 ? before : after;
            contents.tags().forEach((key, values) -> values.forEach(value -> tags.get(side).add(key.substring(
                    key.indexOf(':') + 1), value)));
            contents.fields().forEach((path, value) -> {
                if (COMMON.test(path)) {
                    fields.get(side).add(path.substring(path.lastIndexOf('/') + 1), value);
                }
            });
        }
        lost(tags.getFirst(), tags.getLast(), edited, rule, "exiftool", run);
        lost(fields.getFirst(), fields.getLast(), edited, rule, "ffprobe", run);
        for (var value : tags.getLast().all()) {
            // ffprobe knows chunks of RIFF files that ExifTool has no name for
            if (!tags.getFirst().all().contains(value) && !fields.getFirst().all().contains(value)
                    && !edited.contains(value.substring(0, value.indexOf('=')))) {
                run.expect(rule + "/exiftool:" + value.substring(0, value.indexOf('=')), false, "new: "
                        + value);
            }
        }
    }

    private static void lost(TagValues before, TagValues after, Set<String> edited, String rule, String judge,
                             CaseRun run) {
        run.expect(rule + "/" + judge, true, "");
        for (var value : before.all()) {
            if (!after.all().contains(value) && !edited.contains(value.substring(0, value.indexOf('=')))) {
                run.expect(rule + "/" + judge + ":" + value.substring(0, value.indexOf('=')), false, "lost: "
                        + value);
            }
        }
    }

    /** The fields in which ffprobe gives the common tags. */
    private static final java.util.function.Predicate<String> COMMON = path -> path.matches(
            "(format|streams/0)/tags/[^/]*") && TagValues.name(path.substring(path.lastIndexOf('/') + 1)) != null;

    @FunctionalInterface
    private interface Judge {
        void compare(Path before, List<Edited> edited) throws Exception;
    }

    /** Applies every edit to copies of a file on the disk, in place and as a new file, and has a judge compare them. */
    private static void edited(RichMedia.Rich media, CaseRun run, Judge judge) throws Exception {
        var file = Corpus.file(media.recipe());
        var extension = file.getFileName().toString().replaceFirst(".*\\.", ".");
        var directory = Files.createTempDirectory(Scratch.directory("edits"), "tags");
        try {
            var before = Files.copy(file, directory.resolve("original" + extension));
            var edited = new ArrayList<Edited>();
            for (var edit : EDITS) {
                for (var inPlace : new boolean[]{true, false}) {
                    // a transport stream has tags for its service alone, edited in place
                    if (edit.name().equals("cover") && NO_COVER.contains(media.format()) || media.format().equals(
                            "mpegts") && (!inPlace || edit.name().equals("genre"))) {
                        continue;
                    }
                    var result = new Edited(edit, inPlace ? "in-place" : "rewritten", directory.resolve(edit.name()
                            + (inPlace ? "-in-place" : "-rewritten") + extension));
                    Files.copy(file, result.file());
                    try {
                        var tags = edit.change().apply(TagEditor.read(result.file()));
                        run.measure(result.rule(), TagEditor.write(result.file(), tags, TagWriteOptions.builder()
                                .inPlace(inPlace).build()).name());
                        run.expect(result.rule() + "/edited", TagEditor.read(result.file()).entries().containsAll(
                                tags.entries()), "the tags read back lack one that was written");
                        edited.add(result);
                    } catch (MediaException refusal) {
                        run.expect(result.rule() + "/refused", false, refusal.getClass().getSimpleName() + ": "
                                + refusal.getMessage());
                    }
                }
            }
            judge.compare(before, edited);
        } finally {
            Folders.delete(directory);
        }
    }

    /**
     * Returns what an edit of the tags declares: the tag itself, and the containers of the text tags, which a write makes
     * anew. What those say is compared by {@link #values}, with the outside readers of tags; a picture, a binary frame, a
     * chapter, a stream and everything else is compared here, part by part.
     */
    private static Contents.Declared declared(Set<String> edited) {
        var cover = edited.contains("cover");
        var place = edited.contains("location");
        var parts = Pattern.compile(TEXT + (cover ? "|(.*/)?(covr/data|APIC|METADATA_BLOCK_PICTURE|COVERART.*)"
                + "|ape/Cover Art.*|(.*/)?flac/block 6|Segment/Attachments/File .*\\.(jpe?g|png)/.*" : "")
                // a track may have such a list of its own, whose other values ExifTool gives by their names
                + (place ? "|moov/trak \\d+/udta/meta/ilst/----/(data|mean|name)" : ""));
        var tags = Pattern.compile("QuickTime:Handler(Type|VendorID)|Matroska:TagDefault"
                + (cover ? "|[^:]*:.*(Picture|Cover|Attach).*" : "")
                // the places themselves, of which PrivacyJudge says whether any is left; a word may only look like one
                + (place ? "|[^:]*:(" + PLACE + ")" : ""));
        var streams = Pattern.compile(cover ? "format/nb_streams|(streams|packets)/.*" : place
                ? "(format|streams/\\d+)/tags/(" + PLACE + ")" : "(?!)");
        return new Contents.Declared(parts.asMatchPredicate(), tag -> tags.matcher(tag).matches()
                || TagValues.name(tag.substring(tag.indexOf(':') + 1)) != null || tag.matches(
                "(ID3|APE).*:UserDefinedText|AIFF:Name"), field -> streams.matcher(field).matches() || COMMON.test(field)
                || field.matches("(format|streams/\\d+)/tags/title-.*") && edited.contains("title"),
                path -> path.matches("(.*/)?(id3v2|ID3)/APIC"));
    }

    /** Lists what MKVToolNix reads and the tags it extracts, one entry for each value with its language. */
    private static TreeMap<String, String> matroska(Path file, CaseRun run) throws Exception {
        var fields = new TreeMap<String, String>();
        var answer = run.judgeJson(Oracle.Tool.MKVMERGE, "-J", file.toString());
        for (var part : List.of("container", "tracks", "chapters", "global_tags", "track_tags")) {
            flatten(part, Json.at(answer, part), fields);
        }
        for (var attachment : Json.list(answer, "attachments")) {
            for (var field : List.of("content_type", "size", "description")) {
                fields.put("attachments/" + Json.at(attachment, "file_name") + "/" + field, java.util.Objects.toString(
                        Json.at(attachment, field)));
            }
        }
        var output = file.resolveSibling("tags.xml");
        Files.deleteIfExists(output);
        Oracle.run("mkvextract", Duration.ofMinutes(1), null, List.of(file.toString(), "tags", output.toString()));
        // a file without tags gets no output, or an empty one
        var xml = Files.exists(output) ? Files.readString(output) : "";
        for (var tag : xml.split("<Tag>")) {
            var uid = Pattern.compile("<TrackUID>(\\d+)").matcher(tag);
            var level = Pattern.compile("<TargetTypeValue>(\\d+)").matcher(tag);
            var target = (uid.find() ? "track " + uid.group(1) : "file") + " " + (level.find() ? level.group(1) : "50");
            for (var simple : tag.split("<Simple>")) {
                var name = Pattern.compile("<Name>([^<]*)").matcher(simple);
                if (name.find()) {
                    // the elements of a tag have no order
                    fields.put("tags/" + target + "/" + name.group(1), ordered(simple.replaceAll("\\s+", " ").replaceAll(
                            "</Simple>.*|<TagLanguage(IETF)?>und</TagLanguage(IETF)?> |<DefaultLanguage>1<"
                                    + "/DefaultLanguage> ", "")));
                }
            }
        }
        return fields;
    }

    private static String ordered(String elements) {
        return Stream.of(elements.trim().split("(?<=>) (?=<)")).sorted().collect(java.util.stream.Collectors.joining(
                " "));
    }

    private static java.util.function.Predicate<String> declaredMatroska(Edit edit) {
        var name = switch (edit.name()) {
            case "title" -> "container/properties/title|tags/.*/TITLE";
            case "genre" -> "tags/.*/GENRE";
            case "cover" -> "attachments/.*\\.(jpe?g|png)/.*";
            default -> "(?!)";
        };
        // the entries themselves are compared, so their count says nothing more
        return Pattern.compile(name + "|(global|track)_tags/.*|container/properties/(date_.*|writing_application"
                + "|muxing_application|container_type)").asMatchPredicate();
    }

    private static void flatten(String path, Object value, TreeMap<String, String> fields) {
        switch (value) {
            case null -> {
            }
            case java.util.Map<?, ?> map -> map.forEach((key, item) -> flatten(path + "/" + key, item, fields));
            case List<?> list -> {
                for (var i = 0; i < list.size(); i++) {
                    flatten(path + "/" + i, list.get(i), fields);
                }
            }
            default -> fields.put(path, value.toString());
        }
    }

    private static void state(TreeMap<String, String> before, TreeMap<String, String> after,
                              java.util.function.Predicate<String> declared, String prefix, CaseRun run) {
        run.expect(prefix + "compared", true, "");
        var keys = new java.util.TreeSet<>(before.keySet());
        keys.addAll(after.keySet());
        for (var key : keys) {
            if (!java.util.Objects.equals(before.get(key), after.get(key)) && !declared.test(key)) {
                run.expect(prefix + key, false, !after.containsKey(key) ? "lost" : !before.containsKey(key) ? "new"
                        : "changed from " + before.get(key) + " to " + after.get(key));
            }
        }
    }

    /** Lists the tags of files as mutagen prints them, one {@code name=value} on a line. */
    private static List<TreeMap<String, String>> mutagen(List<Path> files) throws Exception {
        Oracle.assume("mutagen-inspect");
        var text = new String(Oracle.run("mutagen-inspect", Duration.ofMinutes(1), null, files.stream()
                .map(Path::toString).toList()), StandardCharsets.UTF_8);
        var listed = new ArrayList<TreeMap<String, String>>();
        for (var line : text.lines().toList()) {
            var separator = line.indexOf('=');
            // a line names each file and the next describes its stream
            if (line.startsWith("-- ")) {
                listed.add(new TreeMap<>());
            } else if (separator > 0 && !line.startsWith("- ")) {
                listed.getLast().merge(line.substring(0, separator), line.substring(separator + 1), (a, b) -> a + "\n"
                        + b);
            }
        }
        if (listed.size() != files.size() || text.contains("Unknown file type")) {
            throw new IllegalStateException("mutagen does not read every file: " + text);
        }
        return listed;
    }
}
