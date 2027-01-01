package com.github.auties00.smalt.harness.players;

import com.github.auties00.smalt.container.packaging.Rendition;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Presentations on demand play from the start to the end in the players: every picture at its time, without a hole or a
 * stall, with the sound and the subtitles of the language asked for, and a seek lands where it should.
 */
@Tag("harness")
@Tag("harness-players")
@DisplayName("Players: on demand")
class OnDemandTest {
    /** Four times as fast as real time: the pictures are numbered, so none is taken for another. */
    private static final double RATE = 4;

    /** Twelve seconds take three; a minute is given up on. */
    private static final int LIMIT = 60;

    private record Playing(Show show, Player player) {
    }

    private static List<Case<Playing>> cases() {
        var cases = new ArrayList<Case<Playing>>();
        for (var show : Shows.onDemand()) {
            for (var player : show.dash() ? List.of(Player.SHAKA) : List.of(Player.HLS, Player.SHAKA)) {
                // some ways to name a key are known to one player only
                if (!show.settings().getOrDefault("player", player.id()).equals(player.id())) {
                    continue;
                }
                cases.add(new Case<>(show.format(), show.name() + "-" + player.id(), new Playing(show, player)));
            }
        }
        return cases;
    }

    @TestFactory
    @DisplayName("a presentation plays to its end, and seeks land where they should")
    Stream<DynamicTest> plays() throws Exception {
        return Check.of(OnDemandTest.class).cases("play", cases(), (playing, run) -> {
            var show = playing.show();
            var started = System.nanoTime();
            var published = show.smalt();
            Rules.settle(run, () -> play(run, playing, published, true), show.outside() == null ? null : () -> {
                var directory = Files.createTempDirectory(Scratch.directory("players"), "reference-");
                return play(run, playing, show.reference(directory), false);
            });
            run.measure("seconds", (System.nanoTime() - started) / 100_000_000 / 10.0);
        });
    }

    /** Plays a package, Smalt's own or the other packager's, and returns what is wrong, by rule. */
    private static Rules play(CaseRun run, Playing playing, Published published, boolean own)
            throws Exception {
        var show = playing.show();
        var rules = new Rules(!show.dash() && !show.format().endsWith("cmaf"));
        var site = Player.origin().mount((name, query) -> name.equals(Shows.LICENSE)
                ? Published.Body.of(Shows.license()) : published.file(name));
        try (var session = playing.player().load(run, show.load(playing.player(), site.address()))) {
            if (!session.loaded()) {
                var state = session.state();
                rules.state("loads", false, "never ready to play: " + Json.write(state), Rules.failure(state));
                return rules;
            }
            rules.state("loads", true, "");
            var played = session.play(RATE, LIMIT);
            // a page may not read the pictures of an encrypted presentation
            var readable = show.pictures() && !show.settings().containsKey("encrypted");
            rules.wholePlay(played, Content.SECONDS, readable);
            rules.heard(played, Content.SECONDS, show.language());
            if (show.settings().containsKey("change")) {
                rules.state("change", Rules.number(played, "qualities") == 2, "the player never changed the quality");
            }
            for (var time : new double[]{Content.SECONDS - 2.6, 3.3, 0.3, 7.3}) {
                if (!readable && show.pictures()) {
                    rules.still(time, session.still(time));
                    rules.decoded(played, Content.SECONDS);
                }
                rules.seek(session.seek(time, readable), time, readable, show.language());
            }
            var late = session.lateness(show.language());
            var delay = Player.delay(run);
            run.measure("late", late);
            run.measure("late.browser", delay);
            // of MP3 in a stream Chrome drops whole frames at the start, ffmpeg's too: 24 ms each, more than priming is
            if (!show.name().equals("mp3")) {
                rules.sync(late, delay);
            }
            if (show.settings().containsKey("subtitles")) {
                var language = show.settings().get("subtitles").toString();
                var cues = session.cues(Content.SECONDS);
                // a reference without subtitles says nothing about them
                if (own || !Json.list(cues).isEmpty()) {
                    rules.cues(cues, language, playing.player());
                }
            }
            // no other packager here writes tracks of key frames
            if (own && show.name().equals("trick-play")) {
                if (playing.player() == Player.HLS) {
                    rules.trick(session.trick(new double[]{0.5, 4.5, 8.5, 2.5}, 10), Player.HLS);
                } else if (!show.format().equals("hls/ts")) {
                    // of transport streams with sound Shaka Player shows no key frames, of ffmpeg's playlist neither;
                    // little is buffered, so that the change to the key frames is seen
                    var load = show.load(playing.player(), site.address());
                    load.put("config", Map.of("streaming", Map.of("bufferingGoal", 2)));
                    try (var second = playing.player().load(run, load)) {
                        rules.trick(second.trick(new double[0], LIMIT), Player.SHAKA);
                    }
                }
            }
            rules.state("requests", site.missing().isEmpty(), "asked for what is not there: " + site.missing());
            run.measure("sound.bytes", Json.at(played, "soundBytes"));
            run.measure("picture.bytes", Json.at(played, "pictureBytes"));
        }
        return rules;
    }
}
