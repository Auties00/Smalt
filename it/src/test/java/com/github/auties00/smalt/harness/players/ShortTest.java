package com.github.auties00.smalt.harness.players;

import com.github.auties00.smalt.container.packaging.PackagingOptions;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.Recipe;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/** Content shorter than a segment, down to one packet, still plays, and all of it reaches the player. */
@Tag("harness")
@Tag("harness-players")
@DisplayName("Players: very short content")
class ShortTest {
    /** Nothing here lasts longer than a second. */
    private static final int LIMIT = 15;

    private record Playing(Show show, Player player) {
    }

    private static Recipe flac(int samples) {
        return Recipe.ffmpeg("flac", "-f", "lavfi", "-i", "aevalsrc='0.3*sin(2*PI*400*t)':s=48000:d=1", "-af",
                "atrim=end_sample=" + samples, "-sample_fmt", "s16", "-c:a", "flac");
    }

    private static Recipe pictures(int frames) {
        return Content.pictures("mp4", 1, "-frames:v", Integer.toString(frames), "-c:v", "libx264", "-preset",
                "veryfast", "-bf", "0");
    }

    private static List<Case<Playing>> cases() {
        var shows = new ArrayList<Show>();
        var inputs = Map.of("one-sample-flac", flac(1), "one-packet-flac", flac(4096), "three-packets-flac",
                flac(10_000), "one-picture", pictures(1), "three-pictures", pictures(3));
        for (var input : new TreeMap<>(inputs).entrySet()) {
            var part = List.of(Show.Part.variant(input.getKey().endsWith("flac") ? "sound" : "v", input.getValue()));
            shows.add(new Show("dash/cmaf", input.getKey(), part, PackagingOptions.dash(), Shows.dash(), Map.of()));
            shows.add(new Show("dash/cmaf", input.getKey() + "-segment-index", part, PackagingOptions.dashOnDemand(),
                    Shows.dash("-single_file", "1"), Map.of()));
            shows.add(new Show("hls/cmaf", input.getKey(), part, PackagingOptions.hlsCmaf(), Shows.hls("fmp4"),
                    Map.of()));
        }
        var cases = new ArrayList<Case<Playing>>();
        for (var show : shows) {
            for (var player : show.dash() ? List.of(Player.SHAKA) : List.of(Player.HLS, Player.SHAKA)) {
                cases.add(new Case<>(show.format(), show.name() + "-" + player.id(), new Playing(show, player)));
            }
        }
        return cases;
    }

    @TestFactory
    @DisplayName("a single packet reaches the player and plays")
    Stream<DynamicTest> plays() throws Exception {
        return Check.of(ShortTest.class).cases("short", cases(), (playing, run) -> {
            var published = playing.show().smalt();
            Rules.settle(run, () -> play(run, playing, published), () -> {
                var directory = Files.createTempDirectory(Scratch.directory("players"), "reference-");
                return play(run, playing, playing.show().reference(directory));
            });
        });
    }

    private static Rules play(CaseRun run, Playing playing, Published published) throws Exception {
        var show = playing.show();
        var rules = new Rules();
        var site = Player.origin().mount((name, query) -> published.file(name));
        try (var session = playing.player().load(run, show.load(playing.player(), site.address()))) {
            // a player may not start what is over at once, but it takes it
            var taken = session.state();
            rules.state("taken", Json.list(taken, "fatal").isEmpty() && !Json.list(taken, "buffered").isEmpty(),
                    "nothing is in the buffer: " + Json.write(taken), Rules.failure(taken));
            var state = session.state();
            rules.state("loads", session.loaded(), "never ready to play: " + Json.write(state), Rules.failure(state));
            if (session.loaded()) {
                var played = session.play(1, LIMIT);
                rules.state("errors", Json.list(played, "fatal").isEmpty(), "failed: "
                        + Json.write(Json.at(played, "fatal")), Rules.failure(played));
                rules.state("ends", Boolean.TRUE.equals(Json.at(played, "ended")), "stopped at "
                        + Rules.number(played, "time") + " of " + Rules.number(played, "duration"),
                        Rules.number(played, "time"));
                rules.state("content", show.pictures() ? Rules.number(played, "decoded") > 0
                        : Rules.number(played, "soundBytes") > 0, "nothing was decoded");
            }
            rules.state("requests", site.missing().isEmpty(), "asked for what is not there: " + site.missing());
        }
        return rules;
    }
}
