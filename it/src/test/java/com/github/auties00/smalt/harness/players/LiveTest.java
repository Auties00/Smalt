package com.github.auties00.smalt.harness.players;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.packaging.LowLatencyPlaylists;
import com.github.auties00.smalt.container.packaging.PackageOutput;
import com.github.auties00.smalt.container.packaging.Packager;
import com.github.auties00.smalt.container.packaging.PackagingEncryption;
import com.github.auties00.smalt.container.packaging.PackagingOptions;
import com.github.auties00.smalt.container.packaging.PackagingOptions.Presentation;
import com.github.auties00.smalt.container.packaging.Rendition;
import com.github.auties00.smalt.container.packaging.TimeSource;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.track.Packet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Presentations that grow while they play: a server feeds the packager in real time, as an encoder would, and a player
 * that joins after some segments keeps up with it and ends with it.
 *
 * <p>The pictures carry their number, so the delay between the time a picture was made and the time it is shown is
 * read from the screen.
 */
@Tag("harness")
@Tag("harness-players")
@DisplayName("Players: live")
class LiveTest {
    /** The length of a live presentation in seconds: enough for a window of six segments to slide. */
    private static final int SECONDS = 26;

    /** A player joins once a window of three segments has passed, the least a live playlist may hold. */
    private static final int JOIN = 7;

    /** The seconds at the end of the source in which the delay is taken. */
    private static final int SETTLED = 8;

    /** Two seconds a segment, the target duration of the playlists. */
    private static final int SEGMENT = 2;

    /** Five parts in a second: each holds five pictures or nine frames of sound. */
    private static final double PART = 0.2;

    private record Broadcast(String format, String name, PackagingOptions.Builder options, boolean timed,
                             Recipe input) {
        boolean dash() {
            return format.startsWith("dash");
        }

        String id() {
            return format + "/" + name;
        }

        boolean lowLatency() {
            return name.startsWith("low-latency");
        }
    }

    private static final List<String> LOW_LATENCY = List.of("-ldash", "1", "-streaming", "1", "-use_template", "1",
            "-use_timeline", "0", "-frag_type", "duration", "-frag_duration", Double.toString(PART), "-target_latency",
            Double.toString(3 * PART), "-write_prft", "1");

    /** The broadcasts that ffmpeg makes too, with the options it takes for them beside those of every one. */
    private static final Map<String, List<String>> OUTSIDE = Map.of(
            "hls/ts/live", List.of("-hls_segment_type", "mpegts", "-hls_list_size", "3", "-hls_flags",
                    "delete_segments+program_date_time"),
            "hls/ts/event", List.of("-hls_segment_type", "mpegts", "-hls_playlist_type", "event", "-hls_flags",
                    "program_date_time"),
            "hls/cmaf/live", List.of("-hls_segment_type", "fmp4", "-hls_list_size", "3", "-hls_flags",
                    "delete_segments+program_date_time"),
            "dash/cmaf/live", List.of("-window_size", "3"),
            "dash/cmaf/live-time-source", List.of("-window_size", "3"),
            "dash/cmaf/event", List.of(),
            "dash/cmaf/event-periods", List.of(),
            "dash/cmaf/low-latency", LOW_LATENCY,
            "dash/cmaf/low-latency-time-source", LOW_LATENCY,
            "dash/webm/live", List.of("-window_size", "3", "-dash_segment_type", "webm"));

    private record Playing(Broadcast broadcast, Player player) {
    }

    private static Recipe avc() {
        return Content.both("mp4", SECONDS, "-c:v", "libx264", "-preset", "veryfast", "-bf", "0", "-g", "50",
                "-keyint_min", "50", "-sc_threshold", "0", "-c:a", "aac", "-b:a", "128k");
    }

    private static Recipe vp9() {
        return Content.both("webm", SECONDS, "-c:v", "libvpx-vp9", "-deadline", "realtime", "-cpu-used", "8", "-b:v",
                "300k", "-g", "50", "-keyint_min", "50", "-c:a", "libopus", "-b:a", "96k");
    }

    private static PackagingOptions.Builder of(PackagingOptions options, Presentation presentation) {
        return options.toBuilder().segmentMicros(SEGMENT * 1_000_000).presentation(presentation);
    }

    private static List<Case<Playing>> cases() {
        var parts = Math.round(PART * 1_000_000);
        var broadcasts = List.of(
                new Broadcast("hls/ts", "live", of(PackagingOptions.hls(), Presentation.LIVE)
                        .removeExpiredSegments(true), false, avc()),
                new Broadcast("hls/ts", "event", of(PackagingOptions.hls(), Presentation.EVENT), false, avc()),
                new Broadcast("hls/ts", "live-aes-128", of(PackagingOptions.hls(), Presentation.LIVE)
                        .encryption(PackagingEncryption.builder().method(PackagingEncryption.Method.AES_128)
                                .key(Shows.bytes(Shows.KEY)).keyUri("key.bin").keyFileName("key.bin").build()), false,
                        avc()),
                new Broadcast("hls/cmaf", "live", of(PackagingOptions.hlsCmaf(), Presentation.LIVE)
                        .removeExpiredSegments(true), false, avc()),
                new Broadcast("hls/cmaf", "low-latency", of(PackagingOptions.hlsCmaf(), Presentation.LIVE)
                        .lowLatency(parts), false, avc()),
                new Broadcast("hls/cmaf", "low-latency-byte-ranges", of(PackagingOptions.hlsCmaf(), Presentation.LIVE)
                        .byteRanges(true).lowLatency(parts), false, avc()),
                new Broadcast("dash/cmaf", "live", of(PackagingOptions.dash(), Presentation.LIVE)
                        .removeExpiredSegments(true), false, avc()),
                new Broadcast("dash/cmaf", "live-time-source", of(PackagingOptions.dash(), Presentation.LIVE), true,
                        avc()),
                new Broadcast("dash/cmaf", "event", of(PackagingOptions.dash(), Presentation.EVENT), false, avc()),
                new Broadcast("dash/cmaf", "event-periods", of(PackagingOptions.dash(), Presentation.EVENT)
                        .periodStarts(List.of(12_000_000L)), false, avc()),
                new Broadcast("dash/cmaf", "low-latency", of(PackagingOptions.dash(), Presentation.LIVE)
                        .lowLatency(parts), false, avc()),
                new Broadcast("dash/cmaf", "low-latency-time-source", of(PackagingOptions.dash(), Presentation.LIVE)
                        .lowLatency(parts), true, avc()),
                new Broadcast("dash/webm", "live", of(PackagingOptions.dashWebm(), Presentation.LIVE), false, vp9()));
        var cases = new ArrayList<Case<Playing>>();
        for (var broadcast : broadcasts) {
            for (var player : broadcast.dash() ? List.of(Player.SHAKA) : List.of(Player.HLS, Player.SHAKA)) {
                cases.add(new Case<>(broadcast.format(), broadcast.name() + "-" + player.id(),
                        new Playing(broadcast, player)));
            }
        }
        return cases;
    }

    @TestFactory
    @DisplayName("a player that joins keeps up with the source, and ends with it")
    Stream<DynamicTest> live() throws Exception {
        return Check.of(LiveTest.class).cases("live", cases(), (playing, run) -> {
            var started = System.nanoTime();
            var broadcast = playing.broadcast();
            Rules.settle(run, () -> untilServed(run, broadcast, () -> play(run, playing)), OUTSIDE.containsKey(broadcast.id())
                    ? () -> untilServed(run, broadcast, () -> outside(run, playing)) : null);
            run.measure("seconds", (System.nanoTime() - started) / 100_000_000 / 10.0);
        });
    }

    /**
     * Plays again what went wrong while the machine stood still: a player of low latency holds three parts, and a source, a
     * server or a page that gets no time for longer leaves it with nothing to play, whoever made the parts. The pauses are
     * those of a thread and of a timer in the page, which have nothing to do with the presentation. A play that goes wrong
     * without one counts at once.
     */
    private static Rules untilServed(CaseRun run, Broadcast broadcast, Rules.Play play) throws Exception {
        for (var attempt = 1; ; attempt++) {
            var rules = play.run();
            // the source and its playlists are judged by themselves, and a fault of theirs counts at once; of DASH there is a
            // package of ffmpeg, which the same machine plays
            if (!broadcast.lowLatency() || broadcast.dash() || !rules.broken() || rules.stood() <= PART * 1000 || rules.breaks().contains("parts")
                    || rules.breaks().contains("in-time")) {
                return rules;
            }
            run.measure("stood-still-ms." + attempt, rules.stood());
            Skip.when(attempt == 4, "env:no-time", "the machine stood still for " + rules.stood() + " ms and more in every play");
        }
    }

    /** Makes a presentation in real time, on a thread of its own. */
    private static final class Source implements AutoCloseable {
        private final Thread thread;
        private volatile Exception failure;

        /** How many milliseconds after its time a packet was at most out. */
        private final java.util.concurrent.atomic.AtomicLong late;

        Source(Work work) {
            this(new java.util.concurrent.atomic.AtomicLong(), work);
        }

        private Source(java.util.concurrent.atomic.AtomicLong late, Work work) {
            this.late = late;
            thread = Thread.ofPlatform().start(() -> {
                try {
                    work.run();
                } catch (Exception exception) {
                    failure = exception;
                }
            });
        }

        /** What makes a presentation. */
        private interface Work {
            void run() throws Exception;
        }

        /** Smalt's packager, fed in real time. */
        static Source smalt(Broadcast broadcast, PackageOutput output, PackagingOptions options, Instant start) {
            var late = new java.util.concurrent.atomic.AtomicLong();
            return new Source(late, () -> {
                try (var source = MediaSource.of(Corpus.file(broadcast.input()));
                        var demuxer = Containers.openDemuxer(source);
                        var writer = Packager.open(List.of(Rendition.builder(demuxer.tracks()).name("v").build()),
                                output, options)) {
                    feed(demuxer, packet -> writer.writePacket("v", packet), start, late);
                    writer.finish();
                }
            });
        }

        private interface Taker {
            void take(Packet packet) throws Exception;
        }

        /** Passes each packet on when a source would have made it: at the end of its time. */
        private static void feed(Demuxer demuxer, Taker taker, Instant start, java.util.concurrent.atomic.AtomicLong late) throws Exception {
            record Timed(long due, Packet packet) {
            }
            var packets = new ArrayList<Timed>();
            var tracks = demuxer.tracks();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                var id = packet.trackId();
                var base = tracks.stream().filter(track -> track.id() == id).findFirst().orElseThrow().timeBase();
                packets.add(new Timed(base.toMicros(packet.pts() + Math.max(0, packet.duration())), packet));
            }
            packets.sort(Comparator.comparingLong(Timed::due));
            for (var packet : packets) {
                var wait = Duration.between(Instant.now(), start.plus(packet.due(), ChronoUnit.MICROS));
                if (wait.isPositive()) {
                    Thread.sleep(wait);
                }
                taker.take(packet.packet());
                // what the packager made of it is out now
                late.accumulateAndGet(Duration.between(start.plus(packet.due(), ChronoUnit.MICROS), Instant.now()).toMillis(),
                        Math::max);
            }
        }

        /** Waits until all is made; throws what ended the source before its time. */
        void finish(Duration limit) throws Exception {
            if (!thread.join(limit)) {
                throw new IllegalStateException("the source is not done after " + limit);
            }
            check();
        }

        /** Throws what ended the source before its time. */
        void check() throws Exception {
            if (failure != null) {
                throw failure;
            }
        }

        @Override
        public void close() throws InterruptedException {
            thread.interrupt();
            thread.join(Duration.ofSeconds(20));
        }
    }

    private static Rules play(CaseRun run, Playing playing) throws Exception {
        var broadcast = playing.broadcast();
        var published = new Published();
        var playlists = LowLatencyPlaylists.of(published);
        var asked = ConcurrentHashMap.<String>newKeySet();
        var answers = new ConcurrentHashMap<String, String>();
        var site = Player.origin().mount((name, query) -> {
            asked.add(name);
            if (name.equals("time")) {
                return Published.Body.of(Instant.now().toString().getBytes(StandardCharsets.UTF_8));
            }
            if (name.endsWith(".m3u8") && query != null && broadcast.lowLatency()) {
                var response = playlists.request(name + "?" + query);
                response.playlist().ifPresent(text -> answers.put(name, text));
                return response.playlist().map(text -> Published.Body.of(text.getBytes(StandardCharsets.UTF_8)))
                        .orElse(null);
            }
            var file = published.file(name);
            // a part the playlist announced is asked for before it is there, and the server holds the answer back until
            // it is (EXT-X-PRELOAD-HINT, draft-pantos-hls-rfc8216bis 4.4.5.3)
            for (var wait = 0; file == null && broadcast.lowLatency() && wait < 4 * SEGMENT * 50; wait++) {
                Thread.sleep(10);
                file = published.file(name);
            }
            return file;
        });
        // up and made before the clock starts, and the packager loaded: from a busy disk its classes take most of a
        // minute, by which the source would lag behind its own clock
        Browser.shared();
        Corpus.file(broadcast.input());
        var past = Instant.now().minusSeconds(3600);
        var unused = new Published();
        try (var source = Source.smalt(broadcast, broadcast.lowLatency() && !broadcast.dash()
                ? LowLatencyPlaylists.of(unused) : unused, broadcast.options().build().toBuilder()
                .programDateTime(past).build(), past)) {
            source.finish(Duration.ofMinutes(5));
        }
        var start = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        var options = broadcast.options().build().toBuilder().programDateTime(start);
        if (broadcast.timed()) {
            options.timeSources(List.of(new TimeSource(TimeSource.Scheme.HTTP_XSDATE, site.address() + "time")));
        }
        var built = options.build();
        var rules = new Rules();
        try (var source = Source.smalt(broadcast, broadcast.lowLatency() && !broadcast.dash() ? playlists
                : published, built, start)) {
            join(run, rules, playing, site.address() + (broadcast.dash() ? built.manifestName()
                    : built.masterPlaylistName()), start, source, "delay");
            if (broadcast.dash()) {
                source.finish(Duration.ofSeconds(SECONDS));
                over(run, rules, playing, site.address() + built.manifestName(), published, built);
            }
            rules.state("requests", site.missing().isEmpty(), "asked for what is not there: " + site.missing());
            if (broadcast.lowLatency()) {
                var late = source.late.get();
                run.measure("source-late-ms", late);
                // a machine that stands still makes it as late; less than the three parts that a player holds stops none
                rules.state("in-time", late <= rules.stood() + 3 * PART * 1000, "a packet was out " + late + " ms after its time, the"
                        + " machine stood still for " + rules.stood() + " ms at most");
            }
            if (broadcast.lowLatency() && !broadcast.dash()) {
                source.finish(Duration.ofSeconds(SECONDS));
                var faults = published.names().stream().filter(name -> name.endsWith(".m3u8") && published.text(name).contains(
                        "#EXT-X-PART:")).flatMap(name -> PartList.faults(published.versions(name), published, SECONDS).stream()
                        .map(fault -> name + ", " + fault)).limit(5).toList();
                rules.state("parts", faults.isEmpty(), "the playlists are wrong: " + faults);
            }
        }
        var unasked = answers.values().stream().map(text -> unasked(text, asked, published)).filter(name ->
                name != null).toList();
        if (!unasked.isEmpty() && rules.endless()) {
            run.measure("report.unasked", unasked);
        }
        return rules;
    }

    /**
     * Judges what is left of a DASH presentation that is over: its last manifest is static and lists every segment, so
     * that a viewer who comes then can watch it from its start. The specification leaves this open; the owner of Smalt
     * decided it (H78 in the list of bugs), so no other packager is asked.
     */
    private static void over(CaseRun run, Rules rules, Playing playing, String address, Published published,
                             PackagingOptions options) throws Exception {
        var manifest = LastManifest.of(published.text(options.manifestName()));
        rules.state("static", manifest.isStatic(), "the last manifest is not static");
        // a file that was deleted as expired cannot be listed; everything that is left has to be
        var files = published.names();
        var lost = manifest.unlisted(files);
        var absent = manifest.listed().stream().filter(name -> !files.contains(name)).toList();
        rules.state("listed", lost.isEmpty() && absent.isEmpty(), "the last manifest leaves out " + lost
                + " and lists without a file " + absent);
        var from = manifest.start();
        if (!options.removeExpiredSegments()) {
            // the last frame of sound may end a little before the pictures
            rules.state("full-list", from < 1.0 / Content.FPS && manifest.seconds() > SECONDS - 0.1,
                    "the last manifest lists " + manifest.seconds() + " s from " + from + " s on, of " + SECONDS
                            + " s");
        }
        try (var session = playing.player().load(run, Map.of("url", address, "sound", true))) {
            var played = session.loaded() ? session.play(1, 3) : session.state();
            var pictures = Json.list(played, "pictures");
            var first = pictures.isEmpty() ? -1 : Rules.number(pictures.getFirst(), 1);
            var last = pictures.isEmpty() ? -1 : Rules.number(pictures.getLast(), 1);
            // the browser is given half a second to come to the first picture and to play on
            rules.state("from-start", first >= 0 && Math.abs(first - from * Content.FPS) <= Content.FPS / 2.0
                    && last - first >= 2 * Content.FPS, "a viewer who comes after the end sees the pictures " + first
                    + " to " + last + " in 3 s, the first on offer is " + Math.round(from * Content.FPS));
        }
    }

    /**
     * Returns the last part of a playlist that is over, where a player that has the part before asked for neither that
     * part nor its segment although both are there; {@code null} for any other playlist.
     */
    private static String unasked(String playlist, Set<String> asked, Published published) {
        var parts = Pattern.compile("#EXT-X-PART:.*URI=\"([^\"]+)\"").matcher(playlist).results()
                .map(part -> part.group(1)).toList();
        var segments = playlist.lines().filter(line -> !line.isBlank() && !line.startsWith("#")).toList();
        if (!playlist.contains("#EXT-X-ENDLIST") || parts.size() < 2 || segments.isEmpty()) {
            return null;
        }
        var last = parts.getLast();
        return asked.contains(parts.get(parts.size() - 2)) && !asked.contains(last)
                && !asked.contains(segments.getLast()) && published.file(last) != null
                && published.file(segments.getLast()) != null ? last : null;
    }

    /** Plays what ffmpeg makes of the same input in real time. */
    private static Rules outside(CaseRun run, Playing playing) throws Exception {
        var broadcast = playing.broadcast();
        var directory = Files.createTempDirectory(Scratch.directory("players"), "live-").toAbsolutePath();
        // the segments of low latency are read while they are written, so ffmpeg sends them here instead
        var uploads = new Published();
        var site = Player.origin().mount(uploads, (name, query) -> {
            var file = directory.resolve(name);
            if (name.equals("time")) {
                return Published.Body.of(Instant.now().toString().getBytes(StandardCharsets.UTF_8));
            }
            if (broadcast.lowLatency()) {
                return uploads.file(name);
            }
            return Files.isRegularFile(file) ? Published.Body.of(Files.readAllBytes(file)) : null;
        });
        var manifest = broadcast.dash() ? "manifest.mpd" : "master.m3u8";
        var command = new ArrayList<>(List.of("-v", "error", "-y", "-re", "-i",
                Corpus.file(broadcast.input()).toString(), "-map", "0", "-c", "copy", "-strict", "-2"));
        command.addAll(broadcast.dash() ? List.of("-f", "dash", "-seg_duration", Integer.toString(SEGMENT),
                "-utc_timing_url", site.address() + "time") : List.of("-f", "hls", "-hls_time",
                Integer.toString(SEGMENT)));
        command.addAll(OUTSIDE.get(broadcast.id()));
        command.addAll(broadcast.lowLatency() ? List.of("-method", "PUT", site.address() + manifest)
                : List.of(directory.resolve(manifest).toString().replace('\\', '/')));
        var rules = new Rules();
        Browser.shared();
        var start = Instant.now();
        try (var source = new Source(() -> Oracle.run(Oracle.Tool.FFMPEG, Duration.ofSeconds(3 * SECONDS), command))) {
            // ffmpeg starts its clock when it is up, which on a busy machine is seconds later, and says when that was
            var began = began(start, () -> {
                var file = broadcast.lowLatency() ? uploads.file(manifest) : Files.isRegularFile(directory.resolve(manifest))
                        ? Published.Body.of(Files.readAllBytes(directory.resolve(manifest))) : null;
                return file == null ? "" : new String(file.bytes(), StandardCharsets.UTF_8);
            });
            run.measure("began-ms.reference", Duration.between(start, began).toMillis());
            join(run, rules, playing, site.address() + manifest, began, source, "delay.reference");
            rules.state("requests", site.missing().isEmpty(), "asked for what is not there: " + site.missing());
        }
        return rules;
    }

    private static final java.util.regex.Pattern BEGAN = java.util.regex.Pattern.compile(
            "#EXT-X-PROGRAM-DATE-TIME:(\\S+)|availabilityStartTime=\"([^\"]+)\"");

    /** Returns the time that a manifest gives its first picture, once there is one; without a time in it that of the start. */
    private static Instant began(Instant start, java.util.concurrent.Callable<String> manifest) throws Exception {
        while (Duration.between(start, Instant.now()).toSeconds() < JOIN + SECONDS) {
            var text = manifest.call();
            var found = BEGAN.matcher(text);
            if (found.find()) {
                var time = found.group(1) != null ? found.group(1) : found.group(2);
                return java.time.OffsetDateTime.parse(time.replaceFirst("([+-]\\d\\d)(\\d\\d)$", "$1:$2")).toInstant();
            }
            if (text.contains("#EXTINF") || text.contains("</MPD>")) {
                return start;
            }
            Thread.sleep(50);
        }
        return start;
    }

    /** Joins a presentation, plays it to its end and judges it. */
    private static void join(CaseRun run, Rules rules, Playing playing, String address, Instant start, Source source,
                             String delay)
            throws Exception {
        var broadcast = playing.broadcast();
        Thread.sleep(Duration.between(Instant.now(), start.plusSeconds(JOIN)).plusMillis(500));
        source.check();
        var load = new TreeMap<String, Object>(Map.of("url", address, "sound", true));
        if (broadcast.lowLatency() && playing.player() == Player.HLS) {
            // the players hurry back to the edge only when they may
            load.put("config", Map.of("lowLatencyMode", true, "maxLiveSyncPlaybackRate", 1.5));
        }
        if (playing.player() == Player.SHAKA) {
            load.put("config", Map.of("streaming", Map.of("lowLatencyMode", broadcast.lowLatency(), "liveSync",
                    Map.of("enabled", broadcast.lowLatency(), "maxPlaybackRate", 1.5))));
        }
        try (var still = new Still(); var session = playing.player().load(run, load)) {
            var state = session.state();
            rules.state("loads", session.loaded(), "never ready to play: " + Json.write(state), Rules.failure(state));
            if (session.loaded()) {
                // the source ends before that, and no player is further behind it than its delay
                var played = session.play(1, SECONDS - JOIN + 4 * SEGMENT + 1);
                source.check();
                rules.stood(Math.max(still.longest, Math.round(Rules.number(played, "lag"))));
                judge(run, rules, broadcast, played, start, delay);
                // once a presentation is over, Shaka Player offers it from its start, whatever the manifest holds
                if (playing.player() == Player.HLS) {
                    // half a second in: the player rounds where its window starts
                    rules.window(session.seek(Rules.number(played, "oldest") + 0.5, true));
                }
            }
        }
    }

    /** Watches how long a thread that only waits is late. */
    private static final class Still implements AutoCloseable {
        private volatile long longest;
        private volatile boolean closed;

        private Still() {
            Thread.ofPlatform().daemon().start(() -> {
                while (!closed) {
                    var before = System.nanoTime();
                    java.util.concurrent.locks.LockSupport.parkNanos(20_000_000);
                    longest = Math.max(longest, (System.nanoTime() - before) / 1_000_000 - 20);
                }
            });
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static void judge(CaseRun run, Rules rules, Broadcast broadcast, Object played, Instant start,
                              String delay) {
        rules.played(played);
        rules.joined(played, SEGMENT);
        rules.follows(played, SECONDS);
        rules.heard(played, SECONDS, "en");
        rules.dates(played, start.toEpochMilli());
        var delays = new ArrayList<Double>();
        // the last seconds the source runs: a player that joined has caught up by then
        for (var shown : Json.list(played, "wall")) {
            var number = Rules.number(shown, 1);
            var made = start.toEpochMilli() + (number + 1) * 1000 / Content.FPS;
            var now = Rules.number(shown, 0);
            if (number >= 0 && now > start.toEpochMilli() + (SECONDS - SETTLED) * 1000
                    && now < start.toEpochMilli() + SECONDS * 1000) {
                delays.add((now - made) / 1000);
            }
        }
        if (delays.isEmpty()) {
            rules.state("delay", false, "no picture was shown while the source ran");
            return;
        }
        delays.sort(null);
        var median = delays.get(delays.size() / 2);
        run.measure(delay, median);
        // RFC 8216 clause 6.3.3: a player stays three target durations behind the end of the playlist, whose last
        // segment may be a whole one old. With parts it stays PART-HOLD-BACK behind, three parts, and never needs to
        // wait for a segment; DASH-IF's low latency asks for a target of the same three parts
        var limit = broadcast.lowLatency() ? 3 * PART + SEGMENT : 4 * SEGMENT + 1;
        rules.state("delay", median > 0 && median <= limit, "pictures are shown " + median + " s after they were made, "
                + "more than " + limit, median);
    }
}
