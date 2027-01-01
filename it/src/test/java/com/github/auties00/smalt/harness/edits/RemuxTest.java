package com.github.auties00.smalt.harness.edits;

import com.github.auties00.smalt.container.mp4.Mp4Remuxer;
import com.github.auties00.smalt.container.mp4.RemuxOptions;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.RichMedia;
import com.github.auties00.smalt.transcode.AudioTranscodeOptions;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.SubtitleTranscodeOptions;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/** What copying every stream of a file into a container loses, by ffprobe's reading of both files. */
@Tag("harness")
@Tag("harness-edits")
@DisplayName("Edits: copying the streams of a file")
class RemuxTest {
    /** The containers whose clock is a millisecond; the others keep the times of their input exactly. */
    private static final double MILLISECOND = 0.001;

    private record Input(RichMedia.Rich media, String container) {
    }

    @TestFactory
    @DisplayName("every stream, its packets, times, language, name and flags, the tags and chapters survive")
    Stream<DynamicTest> remux() throws Exception {
        var cases = new ArrayList<Case<Input>>();
        for (var media : RichMedia.files()) {
            var containers = switch (media.format()) {
                case "mp4", "mov" -> List.of("mp4", "mov", "matroska", "mp4-remuxer");
                case "m4a" -> List.of("m4a", "matroska");
                // the test suite's older codecs have no place in MP4, nor its MPEG-4 of Microsoft in what Smalt writes;
                // Mp4Remuxer documents that it writes no SubRip
                case "matroska" -> media.name().matches("suite-test[16]") ? List.<String>of()
                        : media.name().startsWith("suite") ? List.of("matroska") : List.of("matroska", "mp4");
                case "webm" -> List.of("webm", "matroska");
                case "ogg" -> List.of("ogg", "matroska");
                default -> List.<String>of();
            };
            // these hold codecs of QuickTime alone, or are cut short inside a sample
            if (!media.name().matches("fate-mov-(fcp|white|displaymatrix).*")) {
                containers.forEach(container -> cases.add(new Case<>(media.format(), media.name() + "/to-" + container,
                        new Input(media, container))));
            }
        }
        return Check.of(RemuxTest.class).cases("remux", cases, RemuxTest::remux);
    }

    private static void remux(Input input, CaseRun run) throws Exception {
        var source = Corpus.file(input.media().recipe());
        var directory = Files.createTempDirectory(Scratch.directory("edits"), "remux");
        try {
            var target = directory.resolve("out." + switch (input.container()) {
                case "matroska" -> "mkv";
                case "mp4-remuxer" -> "mp4";
                default -> input.container();
            });
            try (var sink = MediaSink.of(target)) {
                if (input.container().equals("mp4-remuxer")) {
                    Mp4Remuxer.remux(MediaSource.of(source), sink, RemuxOptions.builder().allAudioTracks()
                            .allSubtitleTracks().build());
                } else {
                    var container = OutputContainer.valueOf(input.container().toUpperCase(java.util.Locale.ROOT));
                    var options = TranscodeOptions.remux(container).toBuilder().audio(AudioTranscodeOptions.copy()
                            .toBuilder().allTracks().build());
                    if (!input.container().equals("ogg") && !input.container().equals("m4a")) {
                        // text subtitles have another form in each container, so they are written again
                        options.subtitles(SubtitleTranscodeOptions.builder().allTracks().build());
                    }
                    Transcoder.transcode(MediaSource.of(source), sink, options.build());
                }
                sink.finish();
            }
            var ogg = input.media().format().equals("ogg");
            var before = probe(source, ogg, run);
            var after = probe(target, ogg, run);
            compare(before, after, input, run);
            subtitles(source, target, before, after, run);
            if (input.media().format().equals("matroska") && input.container().equals("matroska")) {
                if (input.media().name().contains("attachments") && attachments(source, run).isEmpty()) {
                    throw new IllegalStateException("MKVToolNix finds no attachment in a file that has two");
                }
                run.expect("attachment.files", attachments(source, run).equals(attachments(target, run)),
                        attachments(source, run) + " became " + attachments(target, run));
            }
        } finally {
            Folders.delete(directory);
        }
    }

    private static Object probe(Path file, boolean ogg, CaseRun run) throws Exception {
        // the times and flags the container gives, not those ffmpeg works out from the contents; Ogg gives a packet
        // neither, so there and in a copy out of Ogg ffmpeg has to work them out
        return run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-show_format", "-show_streams",
                "-show_chapters", "-show_packets", "-show_data_hash", "sha256", "-fflags", ogg ? "+genpts"
                        : "+nofillin+noparse", file.toString());
    }

    /** Lists the attachments MKVToolNix extracts, by name, kind, size and digest. */
    private static List<String> attachments(Path file, CaseRun run) throws Exception {
        var attachments = new ArrayList<String>();
        for (var attachment : Json.list(run.judgeJson(Oracle.Tool.MKVMERGE, "-J", file.toString()), "attachments")) {
            var contents = Files.createTempFile(Scratch.directory("edits"), "attachment", ".bin");
            try {
                Oracle.run("mkvextract", java.time.Duration.ofMinutes(1), null, List.of(file.toString(), "attachments",
                        text(attachment, "id") + ":" + contents));
                attachments.add(text(attachment, "file_name") + " " + text(attachment, "content_type") + " "
                        + Files.size(contents) + " " + java.util.HexFormat.of().formatHex(java.security.MessageDigest
                        .getInstance("SHA-256").digest(Files.readAllBytes(contents)), 0, 8));
            } finally {
                Files.delete(contents);
            }
        }
        return attachments.stream().sorted().toList();
    }

    private static final java.util.regex.Pattern TIMES = java.util.regex.Pattern.compile(
            "(\\d+):(\\d+):(\\d+)[,.](\\d+) --> (\\d+):(\\d+):(\\d+)[,.](\\d+)");

    /** Compares what the subtitles say and when, as ffmpeg writes both files' tracks in the same form. */
    private static void subtitles(Path source, Path target, Object before, Object after, CaseRun run) throws Exception {
        var old = streams(before, "subtitle");
        var now = streams(after, "subtitle");
        for (var i = 0; i < Math.min(old.size(), now.size()); i++) {
            var texts = new ArrayList<String>();
            var times = new ArrayList<List<Double>>();
            for (var side : List.of(source, target)) {
                var stream = text(side == source ? old.get(i) : now.get(i), "index");
                var srt = new String(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-copyts", "-i", side.toString(), "-map", "0:"
                        + stream, "-f", "srt", "-"), java.nio.charset.StandardCharsets.UTF_8);
                var found = new ArrayList<Double>();
                var origin = seconds(packets(side == source ? before : after, streams(side == source ? before : after,
                        "video").getFirst()).getFirst());
                var matcher = TIMES.matcher(srt);
                while (matcher.find()) {
                    for (var from : new int[]{1, 5}) {
                        found.add(Integer.parseInt(matcher.group(from)) * 3600 + Integer.parseInt(matcher.group(from
                                + 1)) * 60 + Integer.parseInt(matcher.group(from + 2)) + Integer.parseInt(matcher.group(
                                from + 3)) / 1000.0 - origin);
                    }
                }
                times.add(found);
                texts.add(srt.replaceAll("(?m)^\\d+\\s*$|" + TIMES.pattern() + "|<[^>]*>", "").replaceAll("\\s+",
                        " ").trim());
            }
            run.expect("subtitle.text", texts.getFirst().equals(texts.getLast()) && !texts.getFirst().isEmpty(),
                    "subtitle " + i + ": " + texts.getFirst() + " became " + texts.getLast());
            var late = 0.0;
            for (var j = 0; j < Math.min(times.getFirst().size(), times.getLast().size()); j++) {
                late = Math.max(late, Math.abs(times.getFirst().get(j) - times.getLast().get(j)));
            }
            // the container and the SubRip form both round to a millisecond
            run.expect("subtitle.time", times.getFirst().size() == times.getLast().size() && late <= 2 * MILLISECOND
                    + 1e-6, "subtitle " + i + " moved by " + late + " s");
        }
    }

    private static List<Object> streams(Object probed, String kind) {
        var streams = new ArrayList<Object>();
        for (var stream : Json.list(probed, "streams")) {
            var type = Objects.toString(Json.at(stream, "codec_type"));
            // a cover and the text track of the chapters are not streams of the program
            if (type.equals(kind) && !"1".equals(text(stream, "disposition", "attached_pic"))) {
                streams.add(stream);
            }
        }
        // ffmpeg writes the chapters of a movie as a text track after the others
        if (kind.equals("subtitle") && !Json.list(probed, "chapters").isEmpty() && streams.size() > 1 && "text".equals(
                text(streams.getLast(), "codec_tag_string"))) {
            streams.removeLast();
        }
        return streams;
    }

    private static String text(Object root, Object... path) {
        var value = Json.at(root, path);
        return value == null ? null : value.toString();
    }

    private static void compare(Object before, Object after, Input input, CaseRun run) {
        var origin = new double[]{Double.NaN, Double.NaN};
        for (var kind : List.of("video", "audio", "subtitle")) {
            var old = streams(before, kind);
            var now = streams(after, kind);
            if (kind.equals("video") && old.size() > 1) {
                // one video track is copied
                old = List.of(old.getFirst());
            }
            run.expect("count." + kind, old.size() == now.size(), old.size() + " became " + now.size());
            for (var i = 0; i < Math.min(old.size(), now.size()); i++) {
                var name = kind + " " + i + ": ";
                for (var field : List.of("codec_name", "width", "height", "sample_aspect_ratio", "pix_fmt",
                        "color_range", "color_space", "color_transfer", "color_primaries", "sample_rate", "channels",
                        "channel_layout", "profile")) {
                    if (!kind.equals("subtitle")) {
                        // no aspect ratio is a square one (ISO/IEC 14496-12, 12.1.4; RFC 9559, 5.1.4.1.28)
                        var none = field.equals("sample_aspect_ratio") ? "1:1" : "none";
                        same(run, "stream." + field, name, Objects.requireNonNullElse(text(old.get(i), field), none),
                                Objects.requireNonNullElse(text(now.get(i), field), none));
                    }
                }
                for (var flag : List.of("default", "forced", "hearing_impaired", "visual_impaired", "original",
                        "comment")) {
                    same(run, "flag." + flag, name, text(old.get(i), "disposition", flag), text(now.get(i),
                            "disposition", flag));
                }
                // und is how a container says that it knows no language
                same(run, "language", name, language(old.get(i)), language(now.get(i)));
                // ffprobe does not read the box in which MP4 has the name of a track
                if (input.container().matches("matroska|webm")) {
                    same(run, "name", name, name(old.get(i)), name(now.get(i)));
                }
                same(run, "rotation", name, rotation(old.get(i)), rotation(now.get(i)));
                if (!kind.equals("subtitle")) {
                    packets(before, after, old.get(i), now.get(i), name, input, run, origin);
                }
            }
        }
        for (var tag : List.of("title", "artist", "comment", "genre")) {
            // ffmpeg writes a comment into Ogg files under the name DESCRIPTION, and reads it back as a comment
            var found = tag(after, tag);
            same(run, "tag." + tag, "", tag(before, tag), found == null && tag.equals("comment") && input.media()
                    .format().equals("ogg") ? tag(after, "description") : found);
        }
        var chapters = Json.list(before, "chapters");
        var kept = Json.list(after, "chapters");
        run.expect("chapters", chapters.size() == kept.size(), chapters.size() + " became " + kept.size());
        for (var i = 0; i < Math.min(chapters.size(), kept.size()); i++) {
            same(run, "chapter.title", "chapter " + i + ": ", Objects.requireNonNullElse(tag(chapters.get(i),
                    "title"), ""), Objects.requireNonNullElse(tag(kept.get(i), "title"), ""));
            var moved = Math.abs(Double.parseDouble(text(chapters.get(i), "start_time")) - Double.parseDouble(text(
                    kept.get(i), "start_time")));
            run.expect("chapter.start", moved <= MILLISECOND, "chapter " + i + " moved by " + moved + " s");
            var end = Math.abs(Double.parseDouble(text(chapters.get(i), "end_time")) - Double.parseDouble(text(
                    kept.get(i), "end_time")));
            // the chapters of an MP4 or QuickTime file have no ends: the last one runs to the end of the longest track
            if (i < chapters.size() - 1 || input.media().format().equals("matroska")) {
                run.expect("chapter.end", end <= MILLISECOND, "the end of chapter " + i + " moved by " + end + " s");
            }
        }
        if (input.media().format().equals("matroska") && input.container().equals("matroska")) {
            var files = Json.list(before, "streams").stream().filter(stream -> "attachment".equals(text(stream,
                    "codec_type")) || "1".equals(text(stream, "disposition", "attached_pic"))).count();
            var left = Json.list(after, "streams").stream().filter(stream -> "attachment".equals(text(stream,
                    "codec_type")) || "1".equals(text(stream, "disposition", "attached_pic"))).count();
            run.expect("attachments", files == left, files + " became " + left);
        }
    }

    private static void same(CaseRun run, String rule, String where, String before, String after) {
        run.expect(rule, Objects.equals(before, after), where + before + " became " + after);
    }

    /** Returns the name of a track: MP4 keeps it as the handler name or the track's title. */
    private static String name(Object stream) {
        var title = tag(stream, "title");
        return title != null ? title : tag(stream, "name");
    }

    private static String tag(Object root, String name) {
        for (var tags : new Object[]{Json.at(root, "tags"), Json.at(root, "format", "tags"),
                // an Ogg file has its tags in the stream
                "ogg".equals(text(root, "format", "format_name")) ? Json.at(root, "streams", 0, "tags") : null}) {
            if (tags instanceof Map<?, ?> map) {
                for (var entry : map.entrySet()) {
                    // ffprobe adds the language of a Matroska tag to its name
                    if (entry.getKey().toString().replaceFirst("-[a-z]{3}$", "").equalsIgnoreCase(name)) {
                        return entry.getValue().toString();
                    }
                }
            }
        }
        return null;
    }

    /** Returns the language of a stream: a few have two codes in ISO 639-2, for bibliographies and for terms. */
    private static String language(Object stream) {
        var language = Objects.requireNonNullElse(text(stream, "tags", "language"), "und");
        return switch (language) {
            case "ger" -> "deu";
            case "fre" -> "fra";
            default -> language;
        };
    }

    private static String rotation(Object stream) {
        return Json.list(stream, "side_data_list").stream().map(data -> text(data, "rotation"))
                .filter(Objects::nonNull).findFirst().orElse("0");
    }

    private static void packets(Object before, Object after, Object old, Object now, String name, Input input,
                                CaseRun run, double[] origin) {
        var first = packets(before, old);
        var second = packets(after, now);
        run.expect("packets", first.size() == second.size(), name + first.size() + " became " + second.size());
        // the containers count from other zeros, the same for every stream: the first packet of the first stream sets it
        if (Double.isNaN(origin[0]) && !first.isEmpty() && !second.isEmpty()) {
            origin[0] = seconds(first.getFirst());
            origin[1] = seconds(second.getFirst());
        }
        var tick = Math.max(tick(old), tick(now)) + 1e-6;
        var damaged = 0;
        var flags = 0;
        var late = 0.0;
        for (var i = 0; i < Math.min(first.size(), second.size()); i++) {
            damaged += Objects.equals(text(first.get(i), "data_hash"), text(second.get(i), "data_hash")) ? 0 : 1;
            flags += text(first.get(i), "flags").charAt(0) == text(second.get(i), "flags").charAt(0) ? 0 : 1;
            late = Math.max(late, Math.abs(seconds(first.get(i)) - origin[0] - seconds(second.get(i)) + origin[1]));
        }
        run.expect("packet.data", damaged == 0, name + damaged + " packets changed");
        run.expect("packet.key", flags == 0, name + flags + " packets are key frames in one file only");
        // both clocks round: half a tick each on this packet, and on the first one
        run.expect("packet.time", late <= 2 * tick, name + "a packet moved by " + late + " s, tick " + tick + " s");
    }

    private static List<Object> packets(Object probed, Object stream) {
        var packets = new ArrayList<Object>();
        for (var packet : Json.list(probed, "packets")) {
            if (text(packet, "stream_index").equals(text(stream, "index"))) {
                packets.add(packet);
            }
        }
        return packets;
    }

    private static double seconds(Object packet) {
        var time = text(packet, "pts_time");
        return Double.parseDouble(time != null ? time : text(packet, "dts_time"));
    }

    private static double tick(Object stream) {
        var base = text(stream, "time_base").split("/");
        return Double.parseDouble(base[0]) / Double.parseDouble(base[1]);
    }
}
