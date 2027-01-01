package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.subtitle.SubtitleCue;
import com.github.auties00.smalt.subtitle.SubtitleMarkup;
import com.github.auties00.smalt.subtitle.SubtitleReader;
import com.github.auties00.smalt.subtitle.SubtitleReaderOptions;
import com.github.auties00.smalt.subtitle.Subtitles;
import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.video.VideoReader;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.harness.reader.Hosted;
import com.github.auties00.smalt.testkit.harness.Ways;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** The hosted subtitles of other makers say what ffmpeg reads in them, and no hosted file is left out of the check. */
@Tag("harness")
@Tag("harness-hosted")
@DisplayName("Hosted subtitles")
class HostedTextTest {
    private static final Pattern TEXT = Pattern.compile(".*\\.(srt|vtt|webvtt|ass|ssa|mks)|.*(subtitle|MovText).*\\.(mkv|mp4)"
            + "|matroska-test.*\\.mkv|mpegff-(subs|sg|timed).*\\.mp4");

    /** Files whose header ffmpeg takes for cues; the assertions that come with them are read by the tests of the parser. */
    private static final Pattern BLOCKS = Pattern.compile("wpt-webvtt-(header-regions|regions-edge-case)\\.vtt");

    private static final Pattern TIMES = Pattern.compile("(\\d+):(\\d+):(\\d+),(\\d+) --> (\\d+):(\\d+):(\\d+),(\\d+)");

    /** What is no media, or the reference, the key or the description of another file, by what it is. */
    private static final Pattern BESIDE = Pattern.compile("(?i).*\\.(md5|json|res(\\.\\d)?|npy|pam|pgm|ppm|pfm|conf|rgba|md|txt|mpd|"
            + "m3u8|key|xsd|tsv|dump|raw|meta|build|inf|clpi|mpls|bdmv|bin|xmp|scan|608|708|ccd|dat|test|opl|g192|le|s16|html)|.*-TESTS|"
            // fonts and color profiles, which the checks on subtitles and colors use
            + ".*\\.(otf|ttf|icc)|"
            // sound and pictures without a header, which are the input of encoder tests
            + ".*\\.(pcm|yuv|y4m|rgb\\.gz|pcm\\.gz)|.*-(MIT-LICENSE|LICENSE)|"
            // segments behind an initialization segment and their parts, which the checks on streaming play
            + ".*\\.(m4s|m4s\\.gz|mp4\\.gz|cmfm|mp4m|gz|3gs|paf)");

    /** Formats that Smalt leaves out; the inventory has it refuse each of them, so that no file is excused that it plays. */
    private static final Pattern LEFT_OUT = Pattern.compile("(?i).*\\.(svs|hdr|m2v|mpg|iso|id3|ec3|avi|dv|at3)");

    /** Archives that other tests unpack; those of H.264, HEVC and pictures are unpacked here. */
    private static final Pattern ARCHIVES = Pattern.compile("(?!h264|hevc|bmpsuite).*\\.(zip|tgz)");

    @TestFactory
    @DisplayName("the cues are those of ffmpeg")
    Stream<DynamicTest> cues() throws Exception {
        return Check.of(HostedTextTest.class).cases("subtitle", Conformance.vectors("").stream().filter(name -> TEXT.matcher(name)
                .matches() && !BLOCKS.matcher(name).matches()).map(name -> new Case<>("text", name, name)).toList(), HostedTextTest::cues);
    }

    @TestFactory
    @DisplayName("every hosted file is played, shown or named")
    Stream<DynamicTest> inventory() throws Exception {
        return Check.of(HostedTextTest.class).cases("inventory", List.of(new Case<>("all", "files", 0)), (none, run) -> {
            var used = new java.util.HashSet<String>();
            FileSet.cases().forEach(row -> used.add(row.input()));
            FileSet.layers().forEach(row -> used.add(row.input() + ".bit"));
            VectorSet.cases().forEach(row -> used.add(row.input()));
            VectorSet.harmful().forEach(row -> used.add(row.input()));
            StreamSet.cases("h264").forEach(row -> used.add(row.input()));
            StreamSet.cases("hevc").forEach(row -> used.add(row.input()));
            PictureSet.cases().forEach(row -> used.add(row.input().vector()));
            var all = Conformance.vectors("");
            var left = all.stream().filter(name -> !used.contains(name) && !TEXT.matcher(name).matches() && !BESIDE.matcher(name)
                    .matches() && !LEFT_OUT.matcher(name).matches() && !ARCHIVES.matcher(name).matches()).toList();
            // every excuse has to be proven, or the file stands by name among those of which nothing is known
            var kinds = new Kinds(used, all);
            var unproven = unproven();
            var wrong = new ArrayList<String>();
            var count = new java.util.TreeMap<String, Integer>();
            for (var name : all) {
                if (used.contains(name) || TEXT.matcher(name).matches() || LEFT_OUT.matcher(name).matches() || left.contains(name)) {
                    continue;
                }
                var kind = kinds.of(name);
                count.merge(kind.map(found -> found.split(",")[0]).orElse("unproven"), 1, Integer::sum);
                if (kind.isEmpty() != unproven.contains(name)) {
                    wrong.add(name + (kind.isEmpty() ? " is excused without proof" : " counts as unproven, but is " + kind.get()));
                }
            }
            unproven.stream().filter(name -> !all.contains(name) || used.contains(name)).forEach(name -> wrong.add(name
                    + " counts as unproven, but is not hosted or has a case"));
            run.measure("kinds", count);
            run.expect("proven", wrong.isEmpty(), wrong.size() + " wrong excuses: " + wrong);
            run.measure("files", all.size());
            run.measure("played", used.size());
            run.expect("named", left.isEmpty(), left.size() + " hosted files have no case and no reason: " + left);
            for (var name : all) {
                if (LEFT_OUT.matcher(name).matches() && !used.contains(name)) {
                    var read = new java.util.ArrayList<String>();
                    try (var reader = VideoReader.open(MediaSource.of(Conformance.vector(name)))) {
                        read.add(String.valueOf(reader.track().codec()));
                    } catch (MediaException refused) {
                        // as it should
                    }
                    try (var reader = AudioReader.open(MediaSource.of(Conformance.vector(name)))) {
                        read.add(String.valueOf(reader.track().codec()));
                    } catch (MediaException refused) {
                        // as it should
                    }
                    run.expect("left-out", read.isEmpty(), name + " counts as a format that Smalt leaves out, but it plays " + read);
                }
            }
            setup();
        });
    }

    private static java.util.Set<String> unproven() throws IOException {
        try (var list = java.util.Objects.requireNonNull(HostedTextTest.class.getResourceAsStream("unproven.txt"), "the list")) {
            return new String(list.readAllBytes(), StandardCharsets.UTF_8).lines().filter(line -> !line.isBlank() && !line.startsWith("#"))
                    .collect(java.util.stream.Collectors.toSet());
        }
    }

    /** The character sets of subtitles that are not UTF-8, by their language. */
    private static final java.util.Map<String, String> LETTERS = java.util.Map.of("ar", "CP1256", "bg", "CP1251", "chs", "GB18030",
            "he", "CP1255", "hu", "CP1250", "lv", "CP1257", "swe", "CP1252", "th", "CP874");

    private static String letters(Path file) {
        return LETTERS.entrySet().stream().filter(entry -> file.getFileName().toString().endsWith("_" + entry.getKey() + ".srt"))
                .map(java.util.Map.Entry::getValue).findFirst().orElse("UTF-8");
    }

    /**
     * Compares every hosted file with its row in the manifest. Else a file is only looked at by the test that asks for it, and an
     * old one stays unseen until then. That is a fault of the machine and not of Smalt, so it ends the case as an error.
     */
    private static void setup() throws IOException {
        var stale = new ArrayList<String>();
        for (var line : Files.readAllLines(Hosted.manifest())) {
            var row = line.split("\t");
            if (!line.startsWith("#") && row.length == 5) {
                var file = Conformance.directory().resolve("vectors").resolve(row[1]);
                if (!Files.isRegularFile(file)) {
                    stale.add(row[1] + " is missing");
                } else if (Files.size(file) != Long.parseLong(row[2]) || !Conformance.sha256(file).equals(row[3])) {
                    stale.add(row[1] + " of " + Files.getLastModifiedTime(file) + " is another one");
                }
            }
        }
        if (!stale.isEmpty()) {
            throw new IllegalStateException("SETUP, not a bug: pull the hosted test data again, " + stale.size()
                    + " files are not those of the manifest: " + stale);
        }
    }

    private record Said(long start, long end, String text) {
    }

    private static List<Said> said(List<SubtitleCue> cues, SubtitleMarkup markup) {
        return cues.stream().map(cue -> new Said(cue.startMicros() / 1000, cue.endMicros() / 1000, plain(Subtitles.plainText(cue
                .text(), markup)))).filter(cue -> !cue.text().isEmpty()).toList();
    }

    /** {@return a text without its line breaks and repeated spaces, which SubRip does not keep} */
    private static String plain(String text) {
        // a letter with its marks may be one character or several
        return Normalizer.normalize(text, Normalizer.Form.NFC).replaceAll("[\\s\\u00A0\\u200E\\u200F\\uFEFF]+", " ").replace("\u2060", "").strip();
    }

    private static List<Said> ffmpeg(CaseRun run, Path file) throws IOException {
        // what a script puts between braces is never shown, whether it is an override or not
        var script = file.toString().matches(".*\\.(ass|ssa)");
        var srt = new String(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-copyts", "-sub_charenc", letters(file), "-i", file.toString(), "-map", "0:s:0", "-f",
                "srt", "-"), StandardCharsets.UTF_8).replace("\r", "").replaceAll(script ? "(?<!\\\\)\\{[^}]*}" : "(?!)", "");
        var said = new ArrayList<Said>();
        var matcher = TIMES.matcher(srt);
        var from = -1;
        long[] times = null;
        while (matcher.find()) {
            if (times != null) {
                said.add(new Said(times[0], times[1], clean(srt.substring(from, matcher.start()).replaceFirst("\\n\\d+\\n$", ""))));
            }
            times = new long[]{millis(matcher, 1), millis(matcher, 5)};
            from = matcher.end();
        }
        if (times != null) {
            said.add(new Said(times[0], times[1], clean(srt.substring(from))));
        }
        return said.stream().filter(cue -> !cue.text().isEmpty()).toList();
    }

    private static String clean(String text) {
        // ffmpeg writes a brace that is no override behind a backslash, and a hard space as SubStation Alpha does
        return plain(text.replaceAll("</?(i|b|u|s|font)\\b[^>]*>|\\{\\\\[^}]*}", "").replace("\\{{}", "{").replace("\\{", "{").replace(
                "\\}", "}").replace("\\h", " "));
    }

    private static long millis(java.util.regex.Matcher matcher, int group) {
        return ((Long.parseLong(matcher.group(group)) * 60 + Long.parseLong(matcher.group(group + 1))) * 60 + Long.parseLong(
                matcher.group(group + 2))) * 1000 + Long.parseLong(matcher.group(group + 3));
    }

    private static void cues(String name, CaseRun run) throws Exception {
        var file = Corpus.file(Hosted.recipe(name));
        List<Said> theirs;
        try {
            theirs = ffmpeg(run, file);
        } catch (IllegalStateException refusal) {
            run.measure("ffmpeg", String.valueOf(refusal.getMessage()).strip());
            theirs = null;
        }
        List<SubtitleCue> cues;
        SubtitleMarkup markup;
        SubtitleReaderOptions options;
        try {
            // a file does not name its character set, and a guess at it is no matter of right and wrong
            var letters = letters(file);
            if (!letters.equals("UTF-8")) {
                run.measure("guessed", said(Subtitles.read(MediaSource.of(file)), SubtitleMarkup.SUBRIP).equals(theirs));
            }
            options = SubtitleReaderOptions.builder().charset(Charset.forName(letters.equals("CP874") ? "x-windows-874" : letters.replace("CP", "windows-"))).build();
            cues = Subtitles.read(MediaSource.of(file), options);
            try (var reader = SubtitleReader.open(MediaSource.of(file))) {
                markup = reader.markup();
            }
        } catch (MediaException refusal) {
            run.measure("refusal", refusal.toString());
            // the files that only look like WebVTT are for a reader to refuse, and ffmpeg takes some
            run.expect("opens", theirs == null || theirs.isEmpty() || name.startsWith("wpt-webvtt-signature-"),
                    "ffmpeg reads " + (theirs == null ? 0 : theirs.size()) + " cues: " + refusal);
            return;
        }
        var ours = said(cues, markup);
        run.measure("cues", ours.size());
        if (theirs == null) {
            run.expect("judge", ours.isEmpty(), "ffmpeg does not read the " + ours.size() + " cues");
            return;
        }
        compare(run, "ffmpeg", ours, theirs);
        for (var way : Ways.Way.values()) {
            if (way != Ways.Way.FILE) {
                try (var ways = new Ways(file); var source = ways.open(way)) {
                    var found = Subtitles.read(source, options);
                    run.expect(way.id() + ".cues", found.equals(cues), found.size() + " cues of " + cues.size() + ", or others");
                } catch (MediaException refusal) {
                    run.expect(way.id() + ".opens", false, "the path opens, this way gives " + refusal);
                }
            }
        }
        for (var format : List.of(ContainerFormat.SUBRIP, ContainerFormat.WEBVTT, ContainerFormat.ASS)) {
            var target = Files.createTempFile(Scratch.directory("hosted"), "text", switch (format) {
                case SUBRIP -> ".srt";
                case WEBVTT -> ".vtt";
                default -> ".ass";
            });
            try {
                try (var sink = MediaSink.of(target)) {
                    Subtitles.write(cues, markup, format, sink);
                    sink.finish();
                }
                // ffmpeg takes two events with one time and one text for one
                compare(run, "written-" + format.name().toLowerCase(java.util.Locale.ROOT), ffmpeg(run, target).stream().distinct()
                        .toList(), ours.stream().distinct().toList());
            } finally {
                Files.delete(target);
            }
        }
    }

    private static void compare(CaseRun run, String rule, List<Said> found, List<Said> expected) {
        run.expect(rule + ".count", found.size() == expected.size(), found.size() + " cues, not " + expected.size());
        for (var index = 0; index < Math.min(found.size(), expected.size()); index++) {
            var one = found.get(index);
            var two = expected.get(index);
            run.expect(rule + ".text", one.text().equals(two.text()), "cue " + index + ": " + one.text() + ", not " + two.text());
            // SubStation Alpha counts in hundredths
            run.expect(rule + ".times", Math.abs(one.start() - two.start()) <= 10 && Math.abs(one.end() - two.end()) <= 10, "cue "
                    + index + ": " + one + ", not " + two);
        }
    }
}
