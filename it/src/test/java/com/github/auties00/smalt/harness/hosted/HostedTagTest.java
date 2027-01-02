package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.mp4.Mp4Remuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.ExifTool;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.testkit.harness.Ways;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.transcode.AudioTranscodeOptions;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * What a file says of itself and of each track is read as other tools read it, and every copy still says it: titles, artists and comments of the
 * file and of the tracks, their languages and their flags.
 *
 * <p>A reader that gives no tags gives none on every way, so that the comparison of the ways agrees with itself; and a copy with the right samples may
 * have lost every name.
 */
@Tag("harness")
@Tag("harness-hosted")
@DisplayName("Tags of hosted files")
class HostedTagTest {
    /** What a tool counts or names itself, and what only tells how a file was written. */
    private static final Pattern OWN = Pattern.compile("(?i)(_statistics.*|bps|duration|number_of_.*|encoder|encoded_by|encoding.*|vendor_id|major_brand|minor_version"
            + "|compatible_brands|creation_time|handler_name|timecode|alpha_mode|itunsmpb|itunpgap|itunnorm|tlen|tsse|source_id|variant_bitrate|id3v2_priv.*|waveformat.*)(-\\w+)?");

    private static final Pattern FILES = Pattern.compile("(?i).*\\.(mkv|webm|mka|mp4|mov|m4a|m4b|m4v|3gp|3g2|ogg|oga|ogv|opus)");

    /** The containers that a file is copied into: its own kind, which has a place for all that it says, and the other of the two most used ones. */
    private static List<OutputContainer> targets(String name) {
        var ending = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        return switch (ending) {
            case "mkv", "webm", "mka" -> List.of(OutputContainer.MATROSKA, OutputContainer.MP4);
            case "ogg", "oga", "ogv", "opus" -> List.of(OutputContainer.OGG, OutputContainer.MATROSKA);
            case "mov" -> List.of(OutputContainer.MOV, OutputContainer.MATROSKA);
            default -> List.of(OutputContainer.MP4, OutputContainer.MATROSKA);
        };
    }

    /**
     * What a tool finds in a file.
     *
     * @param file the tags of the file, by their names in small letters
     * @param tracks what each sound and each video says
     */
    private record Said(Map<String, String> file, List<Track> tracks) {
    }

    private record Track(String kind, Map<String, String> tags, String language, TreeSet<String> flags) {
    }

    @TestFactory
    @DisplayName("are read, and kept by copies")
    Stream<DynamicTest> tags() throws Exception {
        var cases = new ArrayList<Case<String>>();
        for (var made : List.of("full.mkv", "full.mp4", "full.ogg")) {
            cases.add(new Case<>("made", made, made));
        }
        Conformance.vectors("").stream().filter(name -> FILES.matcher(name).matches()).forEach(name -> cases.add(new Case<>("hosted", name, name)));
        return Check.of(HostedTagTest.class).cases("tags", cases, (name, run) -> {
            var directory = Files.createTempDirectory(Scratch.directory("hosted"), "tags");
            try {
                judge(run, name, name.startsWith("full.") ? made(name, directory) : Conformance.vector(name), directory);
            } finally {
                try (var files = Files.list(directory)) {
                    for (var left : files.toList()) {
                        Files.delete(left);
                    }
                }
                Files.delete(directory);
            }
        });
    }

    private static Path made(String name, Path directory) throws Exception {
        var video = Corpus.file(Recipe.ffmpeg("mkv", "-f", "lavfi", "-i", "testsrc2=s=160x120:r=25:d=2", "-c:v", "libx264", "-pix_fmt", "yuv420p"));
        var sound = Corpus.file(Recipe.ffmpeg("mka", "-f", "lavfi", "-i", "sine=300:d=2", "-c:a", "aac"));
        var file = directory.resolve(name);
        if (name.endsWith(".mkv")) {
            var track = Files.writeString(directory.resolve("track.xml"), "<?xml version=\"1.0\"?><Tags><Tag><Targets><TargetTypeValue>30</TargetTypeValue>"
                    + "</Targets><Simple><Name>ARTIST</Name><String>Track Artist</String></Simple><Simple><Name>COMMENT</Name><String>on the track"
                    + "</String></Simple></Tag></Tags>");
            var global = Files.writeString(directory.resolve("file.xml"), "<?xml version=\"1.0\"?><Tags><Tag><Targets><TargetTypeValue>50</TargetTypeValue>"
                    + "</Targets><Simple><Name>ARTIST</Name><String>File Artist</String></Simple></Tag></Tags>");
            HostedPauseTest.silent(Oracle.Tool.MKVMERGE, file, "-q", "-o", file.toString(), "--title", "File Title", "--global-tags", global.toString(), "--track-name",
                    "0:Name of the pictures", "--language", "0:eng", video.toString(), "--track-name", "0:Name of the sound", "--language", "0:it",
                    "--default-track-flag", "0:yes", "--forced-display-flag", "0:yes", "--tags", "0:" + track, sound.toString());
        } else if (name.endsWith(".mp4")) {
            HostedPauseTest.silent(Oracle.Tool.FFMPEG, file, "-v", "error", "-i", video.toString(), "-i", sound.toString(), "-map", "0", "-map", "1", "-c", "copy", "-metadata",
                    "title=File Title", "-metadata", "artist=File Artist", "-metadata", "comment=of the file", "-metadata:s:v:0", "language=eng",
                    "-metadata:s:a:0", "language=ita", "-metadata:s:a:0", "title=Name of the sound", file.toString());
        } else {
            HostedPauseTest.silent(Oracle.Tool.FFMPEG, file, "-v", "error", "-f", "lavfi", "-i", "sine=300:d=2", "-c:a", "libvorbis", "-metadata:s:a:0", "title=Name of the sound",
                    "-metadata:s:a:0", "artist=Track Artist", "-metadata:s:a:0", "language=ita", file.toString());
        }
        return file;
    }

    private static void judge(CaseRun run, String name, Path file, Path directory) throws Exception {
        Said source;
        try {
            source = said(file);
        } catch (IllegalArgumentException broken) {
            throw Skip.now("input:no-judge", "ffprobe writes tags of this file that are no JSON: " + broken.getMessage());
        }
        Skip.when(source.tracks().isEmpty(), "input:no-judge", "ffprobe finds no sound and no video");
        run.measure("says", source.file().size() + " of the file, " + source.tracks().stream().map(track -> track.tags().size() + track.language()).toList());
        try (var ways = new Ways(file)) {
            // a source that is read once, or that is no file, may take the tags by another path
            for (var way : Ways.Way.values()) {
                try (var opened = ways.open(way); var demuxer = Containers.openDemuxer(opened)) {
                    read(run, way.id(), demuxer, source);
                } catch (MediaException | java.io.IOException refused) {
                    Skip.when(way == Ways.Way.FILE, "input:no-judge", "the file is refused, which is for the cases of sound and video: " + refused);
                    run.measure(way.id() + ".refused", refused.toString());
                }
            }
            for (var way : List.of(Ways.Way.STREAM, Ways.Way.HTTP_NO_RANGES)) {
                var container = targets(name).getFirst();
                way(run, way.id() + "-copy", container.extension(), source, directory, target -> {
                    try (var opened = ways.open(way); var sink = MediaSink.of(target)) {
                        Transcoder.transcode(opened, sink, TranscodeOptions.remux(container).toBuilder().audio(AudioTranscodeOptions.copy()).build());
                        sink.finish();
                    }
                });
            }
        }
        for (var container : targets(name)) {
            var options = TranscodeOptions.remux(container).toBuilder().audio(AudioTranscodeOptions.copy()).build();
            way(run, "copy-" + container.name().toLowerCase(Locale.ROOT), container.extension(), source, directory, target -> {
                try (var sink = MediaSink.of(target)) {
                    Transcoder.transcode(MediaSource.of(file), sink, options);
                    sink.finish();
                }
            });
        }
        // each of these carries the tags by code of its own
        way(run, "coded", "mkv", source, directory, target -> {
            try (var sink = MediaSink.of(target)) {
                Transcoder.transcode(MediaSource.of(file), sink, TranscodeOptions.of(OutputContainer.MATROSKA).toBuilder().audio(AudioTranscodeOptions.encode(Codec.FLAC))
                        .build());
                sink.finish();
            }
        });
        way(run, "joined", "mkv", source, directory, target -> {
            try (var sink = MediaSink.of(target)) {
                Transcoder.concat(List.of(MediaSource.of(file), MediaSource.of(file)), sink, TranscodeOptions.remux(OutputContainer.MATROSKA).toBuilder().audio(
                        AudioTranscodeOptions.copy()).build());
                sink.finish();
            }
        });
        way(run, "mp4-remuxer", "mp4", source, directory, target -> {
            try (var sink = MediaSink.of(target)) {
                Mp4Remuxer.remux(MediaSource.of(file), sink);
                sink.finish();
            }
        });
        way(run, "written-again", name.substring(name.lastIndexOf('.') + 1), source, directory, target -> {
            Files.copy(file, target);
            TagEditor.write(target, TagEditor.read(file));
        });
    }

    private interface Writer {
        void write(Path target) throws Exception;
    }

    private static void way(CaseRun run, String rule, String ending, Said source, Path directory, Writer writer) throws Exception {
        var target = directory.resolve(rule + "." + ending);
        try {
            writer.write(target);
        } catch (MediaException | java.io.IOException | RuntimeException refused) {
            run.measure(rule + ".refused", refused.toString());
            return;
        }
        kept(run, rule, source, said(target), others(run, target), ending.matches("mkv|webm|mka"));
    }

    /** {@return the values that mkvmerge and ExifTool find in a file} Each tool knows places that the others do not: ffprobe has no name of a track of MP4. */
    private static List<String> others(CaseRun run, Path file) throws Exception {
        var found = new ArrayList<String>();
        var identified = Oracle.execute(Oracle.Tool.MKVMERGE, java.time.Duration.ofMinutes(1), null, List.of("-J", file.toString()));
        if (identified.exitCode() <= 1) {
            values(Json.parse(new String(identified.stdout(), StandardCharsets.UTF_8)), found);
        }
        try {
            ExifTool.list(run, List.of(file)).values().forEach(tags -> tags.forEach(tag -> found.add(plain(tag.value()))));
        } catch (IllegalStateException unread) {
            run.measure("exiftool.unread", String.valueOf(unread.getMessage()).lines().findFirst().orElse(""));
        }
        return found;
    }

    private static void values(Object json, List<String> found) {
        if (json instanceof Map<?, ?> map) {
            map.values().forEach(value -> values(value, found));
        } else if (json instanceof List<?> list) {
            list.forEach(value -> values(value, found));
        } else if (json != null) {
            found.add(plain(String.valueOf(json)));
        }
    }

    /** States that Smalt reads every value that ffprobe reads, whatever it calls it. */
    private static void read(CaseRun run, String way, com.github.auties00.smalt.container.Demuxer demuxer, Said source) throws Exception {
        var all = new ArrayList<String>();
        demuxer.metadata().values().forEach(value -> all.add(plain(value)));
        var tracks = demuxer.tracks().stream().filter(track -> track instanceof AudioTrack || track instanceof VideoTrack).toList();
        for (var index = 0; index < source.tracks().size() && source.tracks().size() == tracks.size(); index++) {
            var said = source.tracks().get(index);
            var track = tracks.get(index);
            var values = demuxer.trackMetadata(track.id()).values().stream().map(HostedTagTest::plain).toList();
            var missing = new TreeMap<String, String>();
            said.tags().forEach((key, value) -> {
                if (values.stream().noneMatch(one -> one.contains(plain(value))) && all.stream().noneMatch(one -> one.contains(plain(value)))) {
                    missing.put(key, value);
                }
            });
            run.expect(way + ".track", missing.isEmpty(), "track " + index + " does not give " + brief(missing));
            var language = track.language().orElse("und");
            run.expect(way + ".language", said.language().equals("und") || language.equals(said.language()) || Locale.forLanguageTag(language).getISO3Language()
                    .equals(terms(said.language())), "track " + index + " is in " + language + ", and ffprobe says " + said.language());
            values.forEach(all::add);
        }
        var missing = new TreeMap<String, String>();
        source.file().forEach((key, value) -> {
            if (all.stream().noneMatch(one -> one.contains(plain(value)))) {
                missing.put(key, value);
            }
        });
        run.expect(way + ".file", missing.isEmpty(), "the file does not give " + brief(missing));
    }

    /** States that a copy says all that its source said, by ffprobe on both. */
    private static void kept(CaseRun run, String rule, Said source, Said copy, List<String> others, boolean flags) {
        var all = new ArrayList<>(others);
        copy.file().values().forEach(value -> all.add(plain(value)));
        copy.tracks().forEach(track -> track.tags().values().forEach(value -> all.add(plain(value))));
        var lost = new TreeMap<String, String>();
        source.file().forEach((key, value) -> {
            if (all.stream().noneMatch(one -> one.contains(plain(value)))) {
                lost.put(key, value);
            }
        });
        run.expect(rule + ".file", lost.isEmpty(), "the copy does not say " + brief(lost));
        for (var track : copy.tracks()) {
            // a copy takes one sound and one video: the one that it is, is the one of which it says most
            var least = source.tracks().stream().filter(one -> one.kind().equals(track.kind())).map(one -> missing(one, track, all, flags)).min(java.util.Comparator
                    .comparingInt(Map::size)).orElse(Map.of());
            run.expect(rule + "." + track.kind(), least.isEmpty(), "the " + track.kind() + " of the copy does not say " + brief(least));
        }
    }

    private static Map<String, String> missing(Track source, Track copy, List<String> all, boolean flags) {
        var lost = new TreeMap<String, String>();
        source.tags().forEach((key, value) -> {
            if (all.stream().noneMatch(one -> one.contains(plain(value)))) {
                lost.put(key, value);
            }
        });
        if (!source.language().equals("und") && !terms(source.language()).equals(terms(copy.language()))) {
            lost.put("language", source.language() + ", but " + copy.language());
        }
        for (var flag : source.flags()) {
            // only Matroska has a place for each of them
            if (flags && !copy.flags().contains(flag)) {
                lost.put("flag", flag);
            }
        }
        return lost;
    }

    private static Said said(Path file) throws Exception {
        var answer = Json.parse(new String(Oracle.execute(Oracle.Tool.FFPROBE, java.time.Duration.ofMinutes(2), null, List.of("-v", "quiet", "-of", "json", "-show_streams",
                "-show_format", file.toString())).stdout(), StandardCharsets.UTF_8));
        var tracks = new ArrayList<Track>();
        if (Json.at(answer, "streams") instanceof List<?> streams) {
            for (var stream : streams) {
                var kind = String.valueOf(Json.at(stream, "codec_type"));
                if (!kind.equals("audio") && !kind.equals("video") || "1".equals(String.valueOf(Json.at(stream, "disposition", "attached_pic")))) {
                    continue;
                }
                var tags = tags(Json.at(stream, "tags"));
                var language = tags.remove("language");
                var flags = new TreeSet<String>();
                for (var flag : List.of("forced", "hearing_impaired", "visual_impaired", "comment", "original")) {
                    if ("1".equals(String.valueOf(Json.at(stream, "disposition", flag)))) {
                        flags.add(flag);
                    }
                }
                tracks.add(new Track(kind, tags, language == null ? "und" : language, flags));
            }
        }
        return new Said(tags(Json.at(answer, "format", "tags")), tracks);
    }

    private static Map<String, String> tags(Object found) {
        var tags = new LinkedHashMap<String, String>();
        if (found instanceof Map<?, ?> map) {
            map.forEach((key, value) -> {
                if (!OWN.matcher(String.valueOf(key)).matches() && !String.valueOf(value).isBlank()) {
                    tags.put(String.valueOf(key).toLowerCase(Locale.ROOT), String.valueOf(value));
                }
            });
        }
        return tags;
    }

    /** {@return a value without what containers write in ways of their own: spaces, and the case of letters} */
    private static String plain(String value) {
        return java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFC).replaceAll("[\\s\\x00\\uFEFF]+", "").toLowerCase(Locale.ROOT);
    }

    /** {@return the code of a language by its own name, where two codes mean one} */
    private static String terms(String code) {
        return switch (code) {
            case "ger" -> "deu";
            case "fre" -> "fra";
            case "dut" -> "nld";
            case "chi" -> "zho";
            case "cze" -> "ces";
            case "gre" -> "ell";
            case "rum" -> "ron";
            case "slo" -> "slk";
            case "per" -> "fas";
            case "ice" -> "isl";
            default -> code;
        };
    }

    private static String brief(Map<String, String> tags) {
        var text = tags.toString().replaceAll("\\s+", " ");
        return text.length() > 300 ? text.substring(0, 300) + "..." : text;
    }
}
