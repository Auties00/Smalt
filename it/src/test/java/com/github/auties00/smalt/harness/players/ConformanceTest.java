package com.github.auties00.smalt.harness.players;

import com.github.auties00.smalt.container.packaging.PackagingOptions;
import com.github.auties00.smalt.container.packaging.PackagingOptions.Presentation;
import com.github.auties00.smalt.container.packaging.TimeSource;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Json;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * DASH packages pass the DASH-IF conformance checker. It has rules that no packager keeps, so a complaint counts where
 * it does not make the same one about the packages of ffmpeg and GPAC with the same content.
 *
 * <p>The checker is run by the command in {@code SMALT_HARNESS_DASHIF}, words separated by a space, which gets a
 * directory and the name of a manifest in it and prints the report as JSON: {@code tools/harness/players/dashif.sh}.
 */
@Tag("harness")
@Tag("harness-players")
@DisplayName("Players: the DASH-IF conformance checker")
class ConformanceTest {
    /**
     * The parts of the checker that are about what a package claims to be: MPEG-DASH, the DASH-IF guidelines and CMAF.
     * The others are the profiles of DVB, HbbTV, CTA and Dolby, which no package claims.
     */
    private static final Set<String> PARTS = Set.of("Global - Schematron", "Global - XSD", "DASH-IF IOP - 4.3",
            "Edition 3 - CMAF", "LEGACY - CMAF");

    /** The modules of the checker that hold those parts. */
    private static final List<String> MODULES = List.of("Global Module", "IOP MPD", "IOP Segments", "CMAF Segments");

    /** Its module for the segments of low latency fails with an error of its own on any package, ffmpeg's too. */
    private static final String LOW_LATENCY_MODULE = "Low Latency MPD";

    /** The part for low latency, which only a package with parts has to pass. */
    private static final String LOW_LATENCY = "LEGACY - Low Latency";

    private static final String LOW_LATENCY_PROFILE = "http://www.dashif.org/guidelines/low-latency-live-v5";

    private static final List<String> READ = List.of("Schematron shall be able to run",
            "A CMAF switching set SHALL have only media type");

    /** The first run of the checker on a machine takes two. */
    private static final int MINUTES = 15;

    /** A clock the manifests name; nothing asks it for the time. */
    private static final String CLOCK = "https://clock.example/time";

    private static Show live(String name, boolean lowLatency, boolean timed) {
        var options = PackagingOptions.dash().toBuilder().segmentMicros(2_000_000).presentation(Presentation.LIVE)
                .windowSegments(6);
        if (lowLatency) {
            options.lowLatency(200_000);
        }
        if (timed) {
            options.timeSources(List.of(new TimeSource(TimeSource.Scheme.HTTP_XSDATE,
                    CLOCK)));
        }
        var arguments = new ArrayList<>(List.of("{live}", "-streaming", "1", "-utc_timing_url", CLOCK));
        if (lowLatency) {
            arguments.addAll(List.of("-ldash", "1", "-frag_type", "duration", "-frag_duration", "0.2",
                    "-target_latency", "3", "-write_prft", "1"));
        }
        return new Show("dash/cmaf", name, List.of(Show.Part.variant(Shows.avc())), options.build(),
                (files, directory) -> whileLive(directory, () -> Shows.dash(arguments.toArray(String[]::new))
                        .pack(files, directory)), Map.of());
    }

    /** Runs ffmpeg, which reads its input in real time, and leaves the last manifest of the time it was live. */
    private static void whileLive(Path directory, Callable packager) throws Exception {
        var manifest = directory.resolve("manifest.mpd");
        var last = new AtomicReference<String>();
        var watcher = Thread.ofVirtual().start(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    var text = Files.readString(manifest);
                    if (text.contains("type=\"dynamic\"") && text.stripTrailing().endsWith("</MPD>")) {
                        last.set(text);
                    }
                } catch (IOException missing) {
                    // not there yet, or being replaced
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException stopped) {
                    return;
                }
            }
        });
        try {
            packager.call();
        } finally {
            watcher.interrupt();
            watcher.join();
        }
        if (last.get() == null) {
            throw new IllegalStateException("ffmpeg wrote no manifest of a live presentation");
        }
        Files.writeString(manifest, last.get());
    }

    /** What {@link #whileLive} runs. */
    @FunctionalInterface
    private interface Callable {
        void call() throws Exception;
    }

    private static List<Case<Show>> cases() {
        // a presentation of each layout. Of encrypted packages and of FLAC the checker fails with an error of its own,
        // GPAC's and ffmpeg's too
        var names = Set.of("h264-aac", "byte-ranges", "segment-index", "irregular", "languages", "ladder",
                "periods", "trick-play");
        var shows = new ArrayList<>(Shows.onDemand().stream().filter(show -> show.format().equals("dash/cmaf")
                && names.contains(show.name())).toList());
        shows.add(live("live", false, false));
        shows.add(live("low-latency", true, false));
        shows.add(live("low-latency-time-source", true, true));
        return shows.stream().map(show -> new Case<>(show.format(), show.name(), show)).toList();
    }

    @TestFactory
    @DisplayName("the checker has no complaint that it does not make about another packager too")
    Stream<DynamicTest> conforms() throws Exception {
        return Check.of(ConformanceTest.class).cases("conformance", cases(), ConformanceTest::judge);
    }

    private static void judge(Show show, CaseRun run) throws Exception {
        var command = System.getenv("SMALT_HARNESS_DASHIF");
        if (command == null || command.isBlank()) {
            if (Skip.requires("smalt.test.requireOracles", "SMALT_TEST_REQUIRE_ORACLES", "dashif")) {
                throw new AssertionError("the DASH-IF checker is required, and SMALT_HARNESS_DASHIF does not name it");
            }
            Skip.now("oracle:dashif", "SMALT_HARNESS_DASHIF does not name the DASH-IF conformance checker");
        }
        run.measure("judge", "DASH-IF-Conformance: " + command);
        var directory = Files.createTempDirectory(Scratch.directory("players"), "dashif-").toAbsolutePath();
        var smalt = Files.createDirectory(directory.resolve("smalt"));
        var published = show.smalt();
        published.write(smalt);
        if (show.options().presentation() != Presentation.ON_DEMAND) {
            // the last manifest of the time it was live: the one written at the end is that of a recording
            Files.writeString(smalt.resolve("manifest.mpd"), published.versions("manifest.mpd").stream()
                    .filter(version -> !version.contains("mediaPresentationDuration")).toList().getLast());
        }
        streams(run, smalt);
        if (show.options().presentation() == Presentation.LIVE) {
            // a player may ask for everything this names (ISO/IEC 23009-1, 5.3.1.2), and trusts the list of segments
            // before it, so none notices; a segment more is the one that is being made
            var window = show.options().windowSegments() * show.options().segmentMicros() / 1e6;
            var depth = Pattern.compile("timeShiftBufferDepth=\"([^\"]+)\"").matcher(Files.readString(
                    smalt.resolve("manifest.mpd"))).results().map(match -> Duration.parse(match.group(1)).toMillis()
                    / 1e3).findFirst().orElse(0.0);
            run.expect("depth", depth >= window && depth <= window + show.options().segmentMicros() / 1e6,
                    "the manifest offers the last " + depth + " s, asked for were " + window);
        }
        if (show.name().startsWith("low-latency")) {
            // the checker finds no service description in any manifest, and knows no profile of low latency
            // (CR-Low-Latency-Live-r8, 9.X.4.1 and 9.X.4.2)
            var manifest = Files.readString(smalt.resolve("manifest.mpd"));
            run.expect("profile", manifest.contains(LOW_LATENCY_PROFILE), "the manifest does not name the profile "
                    + LOW_LATENCY_PROFILE);
            run.expect("service", Pattern.compile("<ServiceDescription[^>]*>\\s*<Latency target=\"[1-9]")
                    .matcher(manifest).find(), "the manifest names no latency to aim at");
        }
        var unsteady = new LinkedHashMap<String, Object>();
        var complaints = complaints(run, show, command, smalt, "smalt", false, unsteady);
        if (complaints.isEmpty()) {
            run.checked("conforms");
            return;
        }
        var others = new LinkedHashMap<String, Map<String, String>>();
        var unread = new ArrayList<String>();
        // the packagers that make this kind of package at all
        for (var packager : packagers(show).entrySet()) {
            var output = Files.createDirectory(directory.resolve(packager.getKey()));
            var files = new ArrayList<Path>();
            for (var part : show.parts()) {
                files.add(Corpus.file(part.file()));
            }
            packager.getValue().pack(files, output);
            try {
                others.put(packager.getKey(), complaints(run, show, command, output, packager.getKey(), false,
                        unsteady));
            } catch (IllegalStateException error) {
                unread.add(packager.getKey() + ": " + error.getMessage());
            }
        }
        if (!unread.isEmpty()) {
            run.measure("report.unread", unread);
        }
        var shared = new ArrayList<String>();
        for (var complaint : complaints.entrySet()) {
            var same = others.entrySet().stream().filter(other -> other.getValue().containsKey(complaint.getKey()))
                    .map(Map.Entry::getKey).toList();
            // where one packager avoids it, so can Smalt
            var all = same.size() == others.size() && !same.isEmpty() && unread.isEmpty();
            if (all) {
                shared.add(complaint.getKey() + ": " + complaint.getValue() + " " + same);
            }
            run.expect("conforms." + rule(complaint.getKey()), all, complaint.getKey() + ": " + complaint.getValue()
                    + " (said of " + same + " of " + others.keySet() + ")");
        }
        run.measure("report.shared", shared);
    }

    /**
     * Judges by ffprobe what the checker is no judge of: that each fragment starts where the one before it ends, and
     * the profile and level that the manifest declares for H.264 (RFC 6381, 3.3).
     */
    private static void streams(CaseRun run, Path directory) throws Exception {
        var names = new ArrayList<String>();
        try (var files = Files.list(directory)) {
            files.map(file -> file.getFileName().toString()).filter(name -> name.endsWith(".mp4")).sorted()
                    .forEach(names::add);
        }
        var found = new TreeSet<String>();
        // the names of ffprobe for the profiles that x264 writes (ISO/IEC 14496-10, Annex A)
        var profiles = Map.of("Constrained Baseline", 66, "Main", 77, "High", 100);
        for (var name : names) {
            var whole = directory.resolve(name);
            if (name.endsWith("_init.mp4")) {
                whole = directory.resolveSibling(name.replace("_init", ""));
                var stream = name.substring(0, name.length() - "init.mp4".length());
                try (var files = Files.list(directory); var output = Files.newOutputStream(whole)) {
                    Files.copy(directory.resolve(name), output);
                    for (var file : files.filter(file -> file.getFileName().toString().matches(Pattern.quote(stream)
                            + "\\d+\\.m4s")).sorted().toList()) {
                        Files.copy(file, output);
                    }
                }
            }
            if (name.contains("_video")) {
                var stream = Json.at(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-show_streams",
                        whole.toString()), "streams", 0);
                found.add("%02x%02x".formatted(profiles.get(Json.at(stream, "profile").toString()),
                        (int) ((Json.Num) Json.at(stream, "level")).value()));
            }
            var packets = new String(run.judge(Oracle.Tool.FFPROBE, "-v", "error", "-show_entries",
                    "packet=dts,duration", "-of", "csv=p=0", whole.toString()), StandardCharsets.UTF_8).lines()
                    .map(line -> line.split(",")).toList();
            var holes = new ArrayList<String>();
            for (var i = 1; i < packets.size(); i++) {
                var end = Long.parseLong(packets.get(i - 1)[0]) + Long.parseLong(packets.get(i - 1)[1]);
                if (Long.parseLong(packets.get(i)[0]) != end) {
                    holes.add(packets.get(i)[0] + " after " + end);
                }
            }
            run.expect("decode-times", packets.size() > 1 && holes.isEmpty(), name + ": of " + packets.size()
                    + " samples these do not start where the one before ends: " + holes);
        }
        var declared = Pattern.compile("codecs=\"avc1\\.([0-9a-fA-F]{6})\"").matcher(Files.readString(
                directory.resolve("manifest.mpd"))).results().map(match -> match.group(1).toLowerCase(Locale.ROOT))
                .map(codec -> codec.substring(0, 2) + codec.substring(4))
                .collect(Collectors.toCollection(TreeSet::new));
        run.expect("codecs", !found.isEmpty() && declared.equals(found), "profiles and levels declared: " + declared
                + ", found: " + found);
    }

    /** Returns the name of a rule of the checker: its last part, the first words of what it asks. */
    private static String rule(String complaint) {
        var words = complaint.substring(complaint.lastIndexOf('|') + 1).toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", " ").strip().split(" ");
        return String.join("-", List.of(words).subList(0, Math.min(8, words.length)));
    }

    private static Map<String, Show.Outside> packagers(Show show) {
        var packagers = new LinkedHashMap<String, Show.Outside>();
        if (show.outside() != null) {
            packagers.put(show.name().equals("segment-index") ? "gpac" : "ffmpeg",
                    show.outside());
        }
        if (show.name().equals("languages")) {
            // the checker ends with an error on GPAC's package of these files, every time
            return new LinkedHashMap<>(Map.of("ffmpeg", Shows.dash()));
        }
        if (show.options().presentation() == Presentation.ON_DEMAND) {
            packagers.putIfAbsent("gpac", Shows.gpac(show.name().equals("segment-index") ? "onDemand" : "live"));
            packagers.putIfAbsent("ffmpeg", Shows.dash());
        } else {
            packagers.put("gpac", Shows.gpac("live", "-dynamic", "-time-shift", "-1"));
        }
        return packagers;
    }

    /** Runs the checker, and returns the rules of its parts that fail, with what it says. */
    private static Map<String, String> complaints(CaseRun run, Show show, String command, Path directory,
                                                  String name, boolean again,
                                                  Map<String, Object> unsteady)
            throws Exception {
        var words = new ArrayList<>(List.of(command.split(" ")));
        words.add(directory.toString().replace('\\', '/'));
        words.add("manifest.mpd");
        words.addAll(MODULES);
        if (show.name().startsWith("low-latency")) {
            words.add(LOW_LATENCY_MODULE);
        }
        var process = new ProcessBuilder(words).redirectError(directory.resolveSibling(name + ".err").toFile())
                .redirectOutput(directory.resolveSibling(name + ".json").toFile()).start();
        process.getOutputStream().close();
        if (!process.waitFor(MINUTES, TimeUnit.MINUTES)) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            throw new IllegalStateException("the checker did not end in " + MINUTES + " minutes");
        }
        var output = Files.readString(directory.resolveSibling(name + ".json"), StandardCharsets.UTF_8);
        if (process.exitValue() != 0 && !again) {
            // on a busy machine the tools it starts run out of their time
            var answer = complaints(run, show, command, directory, name, true, unsteady);
            unsteady.put("checker." + name, Map.of("broken", "the checker ended with an error: " + output.strip(),
                    "held", "it answered", "reference", "none"));
            run.measure("unsteady", unsteady);
            return answer;
        }
        if (process.exitValue() != 0 || !output.stripLeading().startsWith("{")) {
            throw new IllegalStateException("the checker ended with " + process.exitValue() + ": " + output + Files
                    .readString(directory.resolveSibling(name + ".err")));
        }
        var states = new LinkedHashMap<String, Integer>();
        var complaints = new LinkedHashMap<String, String>();
        var parts = new HashSet<>(PARTS);
        if (show.name().startsWith("low-latency")) {
            parts.add(LOW_LATENCY);
        }
        var passed = new HashSet<String>();
        collect(Json.parse(output), new ArrayList<>(), parts, states, passed, complaints);
        run.measure("checked." + name, states);
        // a checker that could not read the package has nothing to complain about: these two state that it read the
        // manifest and the segments
        for (var read : READ) {
            if (!passed.contains(read)) {
                throw new IllegalStateException("the checker did not check \"" + read + "\": " + states);
            }
        }
        return complaints;
    }

    private static void collect(Object node, List<String> path, Set<String> parts,
                                Map<String, Integer> states, Set<String> passed, Map<String, String> complaints) {
        if (!(node instanceof Map<?, ?> map)) {
            return;
        }
        if (map.get("state") != null && map.get("messages") != null) {
            if (path.stream().noneMatch(parts::contains)) {
                return;
            }
            states.merge(map.get("state").toString(), 1, Integer::sum);
            if (map.get("state").equals("PASS")) {
                passed.add(path.getLast());
            }
            if (map.get("state").equals("FAIL")) {
                // the checker also lists what passed, with this mark
                var failed = Json.list(map, "messages").stream().map(Object::toString).filter(message ->
                        !message.startsWith("\u2713")).toList();
                complaints.put(String.join(" | ", path), failed.stream().limit(3).toList() + " of " + failed.size());
            }
            return;
        }
        for (var entry : map.entrySet()) {
            var deeper = new ArrayList<>(path);
            if (!entry.getKey().equals("checks")) {
                deeper.add(entry.getKey().toString());
            }
            collect(entry.getValue(), deeper, parts, states, passed, complaints);
        }
    }
}
