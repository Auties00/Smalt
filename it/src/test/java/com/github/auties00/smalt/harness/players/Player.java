package com.github.auties00.smalt.harness.players;

import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Corpus;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * The players, in Chrome: hls.js and Shaka Player from their official releases, pinned by checksum, and the media
 * element alone.
 *
 * <p>The releases are unpacked below the directory {@code smalt.harness.players} ({@code SMALT_HARNESS_PLAYERS}) names:
 * {@code release.zip} of hls.js in {@code hlsjs}, the package of Shaka Player in {@code shaka}.
 */
enum Player {
    /** hls.js 1.7.5 (Apache-2.0). */
    HLS("hls.js 1.7.5", "hlsjs/dist/hls.min.js", "99a4302fc2142d36c221ab34a88a0804efe1f4670b4420da8e2a712f4f77d85a"),

    /** Shaka Player 5.4.0 (Apache-2.0). */
    SHAKA("Shaka Player 5.4.0", "shaka/package/dist/shaka-player.compiled.js",
            "de7daaa75b29b6a916587723b5d5f3848d256e1be698c80a2c280218de6a260e"),

    /** The media element of Chrome, given one file. */
    NATIVE("Chrome", null, null);

    private static Origin origin;
    private static final Map<Player, String> PAGES = new EnumMap<>(Player.class);
    private static double delay = Double.NaN;

    private final String title;
    private final String path;
    private final String checksum;

    Player(String title, String path, String checksum) {
        this.title = title;
        this.path = path;
        this.checksum = checksum;
    }

    /** {@return the name of the player in case ids and in the page} */
    String id() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }

    private byte[] script() throws Exception {
        var directory = Skip.setting("smalt.harness.players", "SMALT_HARNESS_PLAYERS");
        var file = Path.of(directory, path);
        if (directory.isBlank() || !Files.isRegularFile(file)) {
            var message = title + " is not at " + path + " below smalt.harness.players, \"" + directory + "\"";
            if (Skip.requires("smalt.test.requireOracles", "SMALT_TEST_REQUIRE_ORACLES", id())) {
                throw new AssertionError(message + ", and is required");
            }
            throw Skip.now("oracle:" + (this == HLS ? "hls.js" : "shaka-player"), message);
        }
        var data = Files.readAllBytes(file);
        var found = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        if (!found.equals(checksum)) {
            throw new IllegalStateException(file + " is not the file of " + title + ": its SHA-256 is " + found);
        }
        return data;
    }

    /** Returns the web server of this test JVM. */
    static synchronized Origin origin() throws IOException {
        if (origin == null) {
            origin = new Origin();
        }
        return origin;
    }

    /** Returns the address of the page with this player in it, and only this. */
    private synchronized String page() throws Exception {
        var page = PAGES.get(this);
        if (page == null) {
            var files = new TreeMap<String, Published.Body>();
            for (var name : new String[]{"player.html", "player.js"}) {
                try (var resource = Player.class.getResourceAsStream(name)) {
                    files.put(name, Published.Body.of(resource.readAllBytes()));
                }
            }
            files.put("hls.js", Published.Body.of(this == HLS ? script() : new byte[0]));
            files.put("shaka.js", Published.Body.of(this == SHAKA ? script() : new byte[0]));
            page = origin().mount((name, query) -> files.get(name)).address() + "player.html";
            PAGES.put(this, page);
        }
        return page;
    }

    /**
     * Opens a page and loads a presentation in this player.
     *
     * @param run where the player and the browser are named
     * @param options what the function {@code load} of {@code player.js} takes, beside the player
     * @return the page, playing or not
     */
    Session load(CaseRun run, Map<String, ?> options) throws Exception {
        var address = page();
        var browser = Browser.shared();
        run.measure("judge", this == NATIVE ? browser.version() : title + " in " + browser.version());
        var opened = browser.open(address);
        try {
            var all = new TreeMap<String, Object>(options);
            all.put("player", id());
            // the page gives up by itself before this
            var loaded = Boolean.TRUE.equals(opened.call(Duration.ofSeconds(90), "load", all));
            return new Session(opened, loaded);
        } catch (Exception exception) {
            opened.close();
            throw exception;
        }
    }

    /**
     * Returns how late the browser itself makes the sound of a file whose pictures and sound start together, in
     * milliseconds: WAV, which has no priming, played by the media element.
     */
    static synchronized double delay(CaseRun run) throws Exception {
        if (Double.isNaN(delay)) {
            var file = Published.Body.of(Files.readAllBytes(Corpus.file(Content.sound("wav", "en", Content.SECONDS))));
            var site = origin().mount((name, query) -> file);
            try (var session = NATIVE.load(run, Map.of("url", site.address() + "sound.wav", "sound", true))) {
                delay = session.lateness("en");
            }
        }
        return delay;
    }

    /**
     * A presentation in a player.
     *
     * @param page the page
     * @param loaded whether the player has something to play
     */
    record Session(Browser.Page page, boolean loaded) implements AutoCloseable {
        /** Plays to the end, or until the time is over. */
        Object play(double rate, int seconds) throws Exception {
            return page.call(Duration.ofSeconds(seconds + 30), "play", rate, seconds);
        }

        /** Returns what the player reports now. */
        Object state() throws Exception {
            return page.call(Duration.ofSeconds(30), "state", Map.of());
        }

        /** Seeks, and returns what is shown and heard there. */
        Object seek(double time, boolean picture) throws Exception {
            return page.call(Duration.ofSeconds(40), "seek", time, picture);
        }

        /**
         * Seeks, and returns the number of the picture on the screen, or -1 for a picture that is none of the test's:
         * a page cannot read the pictures of an encrypted presentation, but the browser shows them.
         */
        int still(double time) throws Exception {
            page.call(Duration.ofSeconds(30), "still", time);
            return Content.number(ImageIO.read(new ByteArrayInputStream(page.screenshot(0, 0, 320, 180))));
        }

        /**
         * Returns how late the sound is against the pictures, in milliseconds: the median over the starts of three
         * seconds, with the delay of the browser itself in it.
         */
        double lateness(String language) throws Exception {
            var late = new ArrayList<Double>();
            for (var second : new int[]{3, 5, 8}) {
                late.add(Rules.number(page.call(Duration.ofSeconds(40), "lateness", second,
                        Content.tone(language, 0), Content.STEP), "late"));
            }
            late.sort(null);
            return late.get(1);
        }

        /** Shows the key frames alone, at some times or, where the player only plays them on, all of them. */
        Object trick(double[] times, int seconds) throws Exception {
            return page.call(Duration.ofSeconds(seconds + 60), "trick", Arrays.stream(times).boxed().toList(),
                    seconds);
        }

        /** Returns the cues of the subtitles that are on, once there are some of them. */
        Object cues(int count) throws Exception {
            return page.call(Duration.ofSeconds(30), "cues", count);
        }

        @Override
        public void close() throws Exception {
            page.close();
        }
    }
}
