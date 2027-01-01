package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.ScreenCaptureOptions;
import com.github.auties00.smalt.capture.VideoCaptureSession;
import com.github.auties00.smalt.capture.VideoDevices;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.Platform;
import com.github.auties00.smalt.capture.internal.windows.Grabbers;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Captures a window that paints the time, with every way of the system to capture it, while it moves, changes its size,
 * is minimized and closed; compares its sound with its picture; and holds a region to the pixel.
 */
@Tag("harness")
@Tag("harness-live")
@DisplayName("Moving pictures")
class PictureLiveTest {
    private static final int RATE = 30;

    /**
     * The oldest a picture may be when it is read, in milliseconds, whatever the rate of the capture, since a reader gets
     * the newest picture (README, slow readers): the ten between two paintings, two refreshes at 60 Hz until the
     * compositor shows one, and one more for its conversion and the thread that hands it over.
     */
    private static final long AGE_MILLIS = 10 + 3 * 1_000 / 60;

    /** How far a stamp may move against the time in its picture: the compositor's two refreshes, and a repeated picture. */
    private static final long STAMP_MILLIS = 2 * 1_000 / 60 + 1_000 / RATE;

    /** The longest wait of a thread on a machine fit to judge the age of pictures: a period of the capture. */
    private static final long STARVED_MILLIS = 1_000 / RATE;

    /** How long a session may take to go on after a change of the window, in milliseconds. */
    private static final long CHANGE_MILLIS = 1_000;

    /**
     * How far the sound may be ahead of the picture and behind it, in milliseconds: the distances from which on viewers
     * notice them (ITU-R BT.1359-1, 45 and 125).
     */
    private static final int SOUND_AHEAD_MILLIS = 45;

    private static final int SOUND_BEHIND_MILLIS = 125;

    /**
     * How well the test window knows when its own sound plays and its picture shows, in milliseconds: Java Sound tells its
     * place in steps of 10, the window paints every 10, and the screen shows it at its next refresh.
     */
    private static final int WINDOW_MILLIS = 10 + 10 + 1_000 / 60;

    /** A way to capture the test window. */
    private interface Way {
        VideoCaptureSession open(CaptureDevice.Window window, ScreenCaptureOptions.Builder options)
                throws CaptureException, InterruptedException;
    }

    private static List<Case<Way>> ways() {
        var ways = new ArrayList<Case<Way>>();
        ways.add(new Case<>("window", "default", (window, options) -> VideoDevices.openCapture(window, options.build())));
        ways.add(new Case<>("screen", "default", (window, options) -> VideoDevices.openCapture(screen(window),
                options.region(place(window)[0], place(window)[1], window.width(), window.height()).build())));
        if (Platform.current() == Platform.WINDOWS) {
            ways.add(new Case<>("window", "print-window", (window, options) -> Grabbers.print(window, options.build())));
            ways.add(new Case<>("screen", "gdi", (window, options) -> Grabbers.gdi(screen(window),
                    options.region(place(window)[0], place(window)[1], window.width(), window.height()).build())));
        }
        return ways;
    }

    private static CaptureDevice.Screen screen(CaptureDevice.Window window) throws CaptureException {
        return VideoDevices.screens().stream().filter(screen -> window.x() >= screen.x() && window.y() >= screen.y()
                && window.x() < screen.x() + screen.width() && window.y() < screen.y() + screen.height()).findFirst().orElseThrow();
    }

    /** Returns the place of a window on its screen. */
    private static int[] place(CaptureDevice.Window window) throws CaptureException {
        var screen = screen(window);
        return new int[]{window.x() - screen.x(), window.y() - screen.y()};
    }

    private static ClockWindow window() throws Exception {
        LiveAudio.requireLive();
        Skip.unlessDevice(!VideoDevices.screens().isEmpty(), "window", "no display to show a window on");
        // a corner of the primary screen, off the middle where somebody works, with room for the larger size
        var screen = VideoDevices.primaryScreen().orElseThrow();
        return ClockWindow.show(screen.x() + screen.width() - ClockWindow.LARGE_WIDTH - 40, screen.y() + 60);
    }

    /** What the pictures of a session showed for a while. */
    private static final class Watch {
        private int pictures;
        private int unreadable;
        /** The pictures PrintWindow put together from two paintings next to each other. */
        private int torn;
        /** The number of the last picture without the window's time. */
        private int lastUnreadable;
        /** The luma of that picture, in steps of 32: black, or torn between two paintings. */
        private String unreadableLuma = "";
        private int backwards;
        private long oldest;
        private final List<Long> ages = new ArrayList<>();
        private final List<Long> offsets = new ArrayList<>();
        private long latest = -1;
        /** When the first picture came that was painted after the watch began, in milliseconds from then. */
        private long firstNew = -1;
        private int colorError;
        /** How far the stamps went less far than the time between the first and the last read, in milliseconds. */
        private long behind;
        private boolean ended;
        private String failure;
        /** The longest wait for a picture, in milliseconds. */
        private long longestWait;

        /** What the last whole picture shows below the painted time, and the torn ones before the first whole one. */
        private byte[] whole;
        private final List<byte[]> waiting = new ArrayList<>();

        /** Takes a torn picture whose lower part is that of a whole one; any other one is not the window's. */
        private void below(byte[] luma, int width) {
            if (whole == null) {
                waiting.add(luma);
            } else if (!ClockWindow.sameBelow(luma, whole, width)) {
                torn--;
                unreadable++;
                lastUnreadable = pictures;
                unreadableLuma = steps(luma) + ", torn, and its lower part is not the window's";
            }
        }

        private void whole(byte[] luma, int width) {
            whole = luma;
            waiting.forEach(torn -> below(torn, width));
            waiting.clear();
        }

        /** {@return whether no more pictures are torn than 4 of 600, or one: without Smalt PrintWindow gave 1 to 3 of 600} */
        private boolean seldomTorn() {
            return torn <= Math.max(1, pictures * 4 / 600);
        }

        /** {@return the age nine of ten pictures stay below, which a single slow one does not move} */
        private long age() {
            return LateScreen.below(ages, 0.9);
        }

        /** {@return how far the stamps moved against the painted times, but for a tenth of the pictures} */
        private long stampDrift() {
            return LateScreen.below(offsets, 0.95) - LateScreen.below(offsets, 0.05);
        }

        @Override
        public String toString() {
            return pictures + " pictures, " + unreadable + " not the window's" + (unreadable == 0 ? "" : " (the last of them number " + lastUnreadable + ", luma " + unreadableLuma + ")") + (torn == 0 ? "" : ", " + torn + " torn by PrintWindow") + ", " + backwards + " backwards, nine of ten at most "
                   + age() + " ms old, the oldest " + oldest + " ms, stamps off by " + stampDrift() + " ms, longest wait " + longestWait + " ms" + (ended ? ", ended" : "") + (failure == null ? "" : ", " + failure);
        }
    }

    /** Reads a session for a while. */
    private static Watch watch(VideoCaptureSession session, long millis) throws InterruptedException {
        return watch(session, millis, false);
    }

    /**
     * Reads a session for a while.
     *
     * @param printed whether the pictures come from PrintWindow, which also gives a program without Smalt torn ones
     */
    private static Watch watch(VideoCaptureSession session, long millis, boolean printed) throws InterruptedException {
        var watch = new Watch();
        var start = System.nanoTime();
        var firstNanos = 0L;
        var firstStamp = 0L;
        var asked = start;
        // the session may write over a picture after the next one is read
        byte[] before = null;
        var wrong = false;
        while (System.nanoTime() - start < millis * 1_000_000) {
            VideoCaptureSession.Frame frame;
            try {
                frame = session.read();
            } catch (CaptureException failure) {
                watch.failure = failure.toString();
                return watch;
            }
            var now = System.nanoTime();
            watch.longestWait = Math.max(watch.longestWait, (now - asked) / 1_000_000);
            asked = now;
            if (frame == null) {
                watch.ended = true;
                return watch;
            }
            if (watch.pictures++ == 0) {
                firstNanos = now;
                firstStamp = frame.timestampMicros();
            }
            watch.behind = (now - firstNanos) / 1_000_000 - (frame.timestampMicros() - firstStamp) / 1_000;
            var time = ClockWindow.time(frame.picture());
            var painted = time;
            var torn = false;
            if (time < 0 && printed && ClockWindow.seam(frame.picture()) instanceof long[] times) {
                watch.torn++;
                torn = true;
                watch.below(ClockWindow.luma(frame.picture()), frame.picture().width());
                ClockWindow.keep(ClockWindow.luma(frame.picture()), frame.picture().width(), "torn");
                // as old as its older part
                painted = times[0];
                time = times[1];
            }
            if (time < 0 || wrong) {
                // the picture itself tells what the system gave, with the ones around it
                if (time < 0 && before != null) {
                    ClockWindow.keep(before, frame.picture().width(), "1-before");
                }
                ClockWindow.keep(ClockWindow.luma(frame.picture()), frame.picture().width(), time < 0 ? "2-wrong" : "3-after");
            }
            wrong = time < 0;
            before = wrong ? null : ClockWindow.luma(frame.picture());
            if (time < 0) {
                watch.unreadable++;
                watch.lastUnreadable = watch.pictures;
                watch.unreadableLuma = steps(ClockWindow.luma(frame.picture())) + ", " + ClockWindow.torn(frame.picture());
                continue;
            }
            if (!torn && printed) {
                watch.whole(before, frame.picture().width());
            }
            watch.colorError = Math.max(watch.colorError, ClockWindow.colorError(frame.picture()));
            var age = ClockWindow.age(painted, now);
            if (watch.firstNew < 0 && age <= (now - start) / 1_000_000) {
                watch.firstNew = (now - start) / 1_000_000;
            }
            // the painted time counts modulo four hours: a step of more than half of that is one back
            if (watch.latest >= 0 && (time - watch.latest & 0xFFFFFF) > 0x7FFFFF) {
                watch.backwards++;
            }
            watch.latest = time;
            watch.oldest = Math.max(watch.oldest, age);
            watch.ages.add(age);
            watch.offsets.add(frame.timestampMicros() / 1_000 - time);
        }
        // torn ones with no whole one to hold them against
        watch.torn -= watch.waiting.size();
        watch.unreadable += watch.waiting.size();
        return watch;
    }

    /**
     * Returns whether PrintWindow tears no more pictures than it does without Smalt. Two torn ones in a few seconds say nothing
     * about that, so then 600 more are counted with them.
     */
    private static boolean seldomTorn(CaseRun run, VideoCaptureSession session, Watch seen) throws InterruptedException {
        if (seen.seldomTorn()) {
            return true;
        }
        var more = watch(session, 600 * 1_000 / RATE, true);
        run.measure("torn.more", more.toString());
        more.torn += seen.torn;
        more.pictures += seen.pictures;
        return more.seldomTorn();
    }

    /** {@return whether a session of a window takes its pictures with PrintWindow} */
    private static boolean printed(VideoCaptureSession session) {
        return Platform.current() == Platform.WINDOWS && Grabbers.name(session).equals("fallback");
    }

    private record Moving(Way way, int rate, boolean window) {
    }

    /**
     * Measures how late a hosted Mac shows a painting, which draws without a graphics card, with a capture that is not
     * Smalt's; elsewhere the limits stay.
     */
    private static LateScreen late(ClockWindow window, int rate, CaseRun run) throws Exception {
        if (Platform.current() != Platform.MACOS || !"true".equals(System.getenv("GITHUB_ACTIONS"))) {
            return LateScreen.NONE;
        }
        var command = new ArrayList<>(List.of("swift", SystemState.script("screen-age.swift").toString()));
        Arrays.stream(window.where()).forEach(number -> command.add(Integer.toString(number)));
        command.addAll(List.of(Integer.toString(rate), rate == RATE ? "4" : "8"));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        var said = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        process.waitFor();
        var pictures = said.lines().filter(line -> line.startsWith("AGE ")).map(line -> line.split(" "))
                .map(part -> new long[]{Long.parseLong(part[1]), Long.parseLong(part[2]), Long.parseLong(part[3])}).toList();
        // the first ones may have waited for the start
        pictures = pictures.subList(Math.min(2, pictures.size()), pictures.size());
        var late = LateScreen.of(pictures, 1_000 / rate, AGE_MILLIS, STAMP_MILLIS);
        if (late == null) {
            run.measure("outside", said.lines().filter(line -> !line.startsWith("AGE ")).limit(5).toList().toString());
            throw Skip.now("env:late-screen-unproven", "no other capture tells how late this machine shows a painting: "
                                                   + pictures.size() + " pictures");
        }
        var ages = pictures.stream().map(picture -> picture[1]).toList();
        var stamps = pictures.stream().map(picture -> picture[2]).toList();
        run.measure("outside", pictures.size() + " pictures, half at most " + LateScreen.below(ages, 0.5) + " ms old, nine of ten at most "
                               + LateScreen.below(ages, 0.9) + " ms, the oldest " + LateScreen.below(ages, 1) + " ms, stamps off by " + (LateScreen.below(stamps, 0.95) - LateScreen.below(stamps, 0.05)) + " ms");
        run.measure("limits-wider-by-ms", List.of(late.age(), late.drift(), late.gap()));
        return late;
    }

    @TestFactory
    @DisplayName("every picture shows the time it was taken, none is old, and the stamps keep pace")
    Stream<DynamicTest> moving() throws Exception {
        var cases = new ArrayList<Case<Moving>>();
        for (var way : ways()) {
            // two pictures a second leave the system time to queue older ones
            for (var rate : new int[]{RATE, 2}) {
                cases.add(new Case<>(way.format(), way.name() + "-" + rate + "fps", new Moving(way.input(), rate, way.format().equals("window"))));
            }
        }
        return Check.of(PictureLiveTest.class).cases("moving", cases, (moving, run) -> {
            var rate = moving.rate;
            try (var window = window(); var session = moving.way.open(window.find(), ScreenCaptureOptions.builder().frameRate(rate).cursor(false))) {
                if (Platform.current() == Platform.WINDOWS) {
                    run.measure("api", Grabbers.name(session));
                }
                var printed = moving.window && printed(session);
                if (printed && rate == RATE) {
                    // how often a program that is not Smalt gets a picture put together from two paintings by the same call
                    run.measure("outside", SystemState.run("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File",
                            SystemState.script("print-window.ps1").toString(), window.title(), "600").strip());
                    watch(session, 200);
                }
                watch(session, rate == RATE ? 500 : 1_500);
                var late = late(window, rate, run);
                var oldest = AGE_MILLIS + late.age();
                var drift = STAMP_MILLIS + late.drift();
                var standstill = late.oldest(AGE_MILLIS, STARVED_MILLIS, 1_000 / rate);
                // the pictures that waited meanwhile
                watch(session, 200);
                for (var attempt = 1; attempt <= 3; attempt++) {
                    // the work of a picture of the window, on a thread as the session's is
                    try (var starvation = new Starvation(Thread.NORM_PRIORITY, 4 * ClockWindow.WIDTH * ClockWindow.HEIGHT)) {
                        var seen = watch(session, 5_000, printed);
                        var suffix = attempt == 1 ? "" : "." + attempt;
                        run.measure("seen" + suffix, seen.toString());
                        run.measure("longest-wait-ms" + suffix, starvation.millis());
                        var pace = seen.pictures >= 5 * rate * 9 / 10 && seen.pictures <= 5 * rate + 2;
                        var kept = seen.age() <= oldest && seen.oldest <= standstill
                                   && seen.stampDrift() <= drift && pace;
                        // only what the machine's own delay explains is tried again
                        if (starvation.millis() > STARVED_MILLIS && !kept && seen.age() <= oldest + starvation.millis()) {
                            continue;
                        }
                        if (!kept || seen.unreadable > 0) {
                            // a locked or sleeping screen shows no window, and Windows then draws covered ones when it likes
                            painted(run, window.where());
                        }
                        run.expect("goes-on", seen.failure == null && !seen.ended, seen.toString());
                        run.expect("readable", seen.unreadable == 0, "pictures of something else: " + seen);
                        run.expect("seldom-torn", seldomTorn(run, session, seen), "more torn pictures than PrintWindow gives without Smalt: " + seen);
                        if (Platform.current() != Platform.MACOS) {
                            // macOS converts to the colors of the display; elsewhere three steps are the rounding of 8 bits twice
                            run.expect("colors", seen.colorError <= 3, "the colored patches are off by " + seen.colorError);
                        }
                        run.expect("rising", seen.backwards == 0, "pictures out of order: " + seen);
                        run.expect("fresh", seen.age() <= oldest, "pictures older than " + oldest + " ms: " + seen);
                        // one picture may wait as long as a machine that counts as fit makes a thread wait
                        run.expect("no-standstill", seen.oldest <= standstill, "the picture stood still: " + seen);
                        run.expect("stamps", seen.stampDrift() <= drift, "stamps and pictures drift apart: " + seen);
                        // a tenth of the ticks may fall out when the grab takes longer than its period
                        run.expect("pace", pace,
                                "not " + rate + " pictures a second: " + seen);
                        return;
                    }
                }
                throw Skip.now("env:starved", "this machine held threads for longer than " + STARVED_MILLIS + " ms in every run");
            }
        });
    }

    @TestFactory
    @DisplayName("a frozen window gives the last picture again and again, with new stamps")
    Stream<DynamicTest> frozen() throws Exception {
        // the control of this meter: its own measure has to see a picture that stands still
        return Check.of(PictureLiveTest.class).cases("frozen", ways(), (way, run) -> {
            try (var window = window(); var session = way.open(window.find(), ScreenCaptureOptions.builder().frameRate(RATE).cursor(false))) {
                watch(session, 500);
                window.ask("FREEZE");
                var seen = watch(session, 2_000);
                run.measure("seen", seen.toString());
                run.expect("repeats", seen.pictures >= RATE && seen.failure == null && !seen.ended, seen.toString());
                run.expect("new-stamps", Math.abs(seen.behind) <= STAMP_MILLIS, "the stamps of repeated pictures stay behind by "
                        + seen.behind + " ms");
                if (seen.unreadable > 0) {
                    painted(run, window.where());
                }
                run.expect("meter-sees-it", seen.oldest >= 1_500, "a window frozen for two seconds looks fresh: " + seen);
            }
        });
    }

    private record Region(Way way, boolean screen, int x, int y, int width, int height) {
    }

    @TestFactory
    @DisplayName("a region is that part of the source, to the pixel")
    Stream<DynamicTest> regions() throws Exception {
        var cases = new ArrayList<Case<Region>>();
        for (var way : ways()) {
            for (var region : new int[][]{{0, 0, 64, 48}, {13, 7, 64, 48}, {130, 45, 66, 50}}) {
                cases.add(new Case<>(way.format(), way.name() + "-" + region[0] + "-" + region[1],
                        new Region(way.input(), way.format().equals("screen"), region[0], region[1], region[2], region[3])));
            }
        }
        return Check.of(PictureLiveTest.class).cases("region", cases, (region, run) -> {
            try (var fixture = window()) {
                var window = fixture.find();
                // a screen is asked for a part of itself, at the place of the part of the window
                listed(run, fixture, window);
                var part = new CaptureDevice.Window(window.id(), window.name(), window.application(), window.x() + region.x,
                        window.y() + ClockWindow.FIELD_Y + region.y, region.width, region.height);
                var options = ScreenCaptureOptions.builder().frameRate(RATE).cursor(false)
                        .region(region.x, ClockWindow.FIELD_Y + region.y, region.width, region.height);
                // before and after, so that a wrong picture between them is the session's
                outside(run, "ffmpeg-before", fixture.where(), region);
                try (var session = region.way.open(region.screen ? part : window, options)) {
                    // the first picture has to be the window too: who takes one still gets no other
                    var start = ClockWindow.luma(session.read().picture());
                    var begin = ClockWindow.place(start, region.width, region.x, region.y);
                    run.expect("first-black", content(start), "the first picture of the session has no content, but one color");
                    run.expect("first-place", !content(start) || begin[0] == 0 && begin[1] == 0 && begin[2] >= 990,
                            "the first picture is off by " + begin[0] + ", " + begin[1] + ", " + begin[2] + " of 1000 pixels fit");
                    var frame = session.read();
                    var luma = ClockWindow.luma(frame.picture());
                    var place = ClockWindow.place(luma, region.width, region.x, region.y);
                    if (place[2] < 990) {
                        // tells a wrong part from a first picture without the window's content
                        var first = -1;
                        for (var picture = 3; picture <= RATE && first < 0; picture++) {
                            var found = ClockWindow.place(ClockWindow.luma(session.read().picture()), region.width, region.x, region.y);
                            first = found[0] == 0 && found[1] == 0 && found[2] >= 990 ? picture : -1;
                        }
                        run.measure("first-right-picture", first);
                        run.measure("wrong-picture-luma", steps(luma));
                    }
                    run.measure("place", List.of(place[0], place[1], place[2]));
                    outside(run, "ffmpeg", fixture.where(), region);
                    run.expect("size", session.width() == region.width && session.height() == region.height,
                            session.width() + "x" + session.height());
                    // half of the field is black, so a black picture seems to fit somewhere by half
                    run.expect("black", content(luma),
                            "the second picture of the session has no content, but one color");
                    run.expect("place", place[0] == 0 && place[1] == 0 && place[2] >= 990, "off by " + place[0] + ", " + place[1]
                            + ", " + place[2] + " of 1000 pixels fit");
                }
            }
        });
    }

    /** {@return whether a picture has more than one color} */
    private static boolean content(byte[] luma) {
        return IntStream.range(0, luma.length).anyMatch(at -> luma[at] != luma[0]);
    }

    /** Returns how many pixels of a picture have each luma, in steps of 32. */
    private static String steps(byte[] luma) {
        return IntStream.range(0, luma.length).map(at -> luma[at] & 0xFF).boxed()
                .collect(Collectors.groupingBy(value -> value / 32 * 32, TreeMap::new, Collectors.counting())).toString();
    }

    /** Holds the listed place and size of the window to its own word. */
    private static void listed(CaseRun run, ClockWindow fixture, CaptureDevice.Window window) throws Exception {
        if (Platform.current() != Platform.MACOS) {
            // macOS lists the sizes in pixels and the places in points
            var own = Arrays.stream(fixture.where()).boxed().toList();
            var place = List.of(window.x(), window.y(), window.width(), window.height());
            var start = System.nanoTime();
            // the display server moves a window a moment after its program asked
            while (!place.equals(own) && System.nanoTime() - start < CHANGE_MILLIS * 1_000_000) {
                Thread.sleep(20);
                var again = fixture.find();
                place = List.of(again.x(), again.y(), again.width(), again.height());
                run.measure("listed-after-ms", (System.nanoTime() - start) / 1_000_000);
            }
            run.expect("listed", place.equals(own), "listed at " + place + ", the window says " + own);
        }
    }

    /** Asks ffmpeg for the same part of the desktop, which tells whether the window is where it should be, uncovered. */
    private static void outside(CaseRun run, String name, int[] window, Region region) throws Exception {
        if (Platform.current() == Platform.MACOS) {
            // ffmpeg would capture the whole screen there, and needs a permission of its own
            return;
        }
        var x = window[0] + region.x;
        var y = window[1] + ClockWindow.FIELD_Y + region.y;
        var place = ClockWindow.place(desktop(run, x, y, region.width, region.height), region.width, region.x, region.y);
        run.measure(name, List.of(place[0], place[1], place[2]));
        Skip.unless(place[2] >= 990, "env:window-covered", "ffmpeg does not see the test window at its place either");
    }

    /** Has ffmpeg take one picture of a part of the desktop, in gray. */
    private static byte[] desktop(CaseRun run, int x, int y, int width, int height) throws Exception {
        var size = width + "x" + height;
        var source = Platform.current() == Platform.WINDOWS
                ? List.of("-f", "gdigrab", "-draw_mouse", "0", "-offset_x", "" + x, "-offset_y", "" + y,
                "-video_size", size, "-i", "desktop")
                : List.of("-f", "x11grab", "-draw_mouse", "0", "-video_size", size, "-i",
                System.getenv("DISPLAY") + "+" + x + "," + y);
        var arguments = new ArrayList<>(List.of("-v", "error"));
        arguments.addAll(source);
        arguments.addAll(List.of("-frames:v", "1", "-f", "rawvideo", "-pix_fmt", "gray", "-"));
        return Platform.current() == Platform.LINUX ? x11(arguments)
                : run.judge(Oracle.Tool.FFMPEG, arguments.toArray(String[]::new));
    }

    /** Runs the system's ffmpeg: the pinned one of the other checks is built without x11grab. */
    private static byte[] x11(List<String> arguments) throws Exception {
        var command = new ArrayList<>(List.of("/usr/bin/ffmpeg", "-nostdin"));
        command.addAll(arguments);
        var errors = Files.createTempFile(Files.createDirectories(Scratch.directory("capture-harness")), "x11grab", ".log");
        try {
            var process = new ProcessBuilder(command).redirectError(errors.toFile()).start();
            var picture = process.getInputStream().readAllBytes();
            if (process.waitFor() != 0 || picture.length == 0) {
                throw new IllegalStateException(command + " failed: " + Files.readString(errors));
            }
            return picture;
        } finally {
            Files.delete(errors);
        }
    }

    private record Change(Way way, String command) {
    }

    @TestFactory
    @DisplayName("a window that moves, changes its size or comes back is followed, and one that closes ends the session")
    Stream<DynamicTest> changes() throws Exception {
        var cases = new ArrayList<Case<Change>>();
        for (var way : ways()) {
            if (way.format().equals("window")) {
                for (var command : List.of("MOVE", "SIZE", "MINIMIZE", "DISPOSE", "KILL")) {
                    cases.add(new Case<>("window", way.name() + "-" + command.toLowerCase(java.util.Locale.ROOT),
                            new Change(way.input(), command)));
                }
            }
        }
        return Check.of(PictureLiveTest.class).cases("change", cases, (change, run) -> {
            try (var fixture = window()) {
                var window = fixture.find();
                try (var session = change.way.open(window, ScreenCaptureOptions.builder().frameRate(RATE).cursor(false))) {
                    watch(session, 500);
                    switch (change.command) {
                        case "MOVE" -> fixture.ask("MOVE " + (window.x() - 150) + " " + (window.y() + 90));
                        // larger and of another shape: later sizes are rescaled to the size at the opening
                        case "SIZE" -> fixture.ask("SIZE " + ClockWindow.LARGE_WIDTH + " 260");
                        case "KILL" -> fixture.kill();
                        default -> fixture.ask(change.command);
                    }
                    if (change.command.equals("DISPOSE") || change.command.equals("KILL")) {
                        var seen = watch(session, CHANGE_MILLIS + 4_000);
                        run.measure("seen", seen.toString());
                        run.expect("ends", seen.ended && seen.failure == null && seen.pictures <= CHANGE_MILLIS * RATE / 1_000,
                                "a closed window does not end the session within " + CHANGE_MILLIS + " ms: " + seen);
                        return;
                    }
                    if (change.command.equals("MINIMIZE")) {
                        // the grabbers document that a minimized window repeats its last picture
                        Watch minimized;
                        try (var starvation = new Starvation()) {
                            minimized = watch(session, 1_500);
                            run.measure("minimized", minimized + ", a thread waited " + starvation.millis() + " ms");
                        }
                        run.expect("repeats", minimized.failure == null && !minimized.ended && minimized.pictures >= RATE,
                                "minimized: " + minimized);
                        fixture.ask("RESTORE");
                    }
                    painted(run, fixture.where());
                    listed(run, fixture, fixture.find());
                    var back = watch(session, CHANGE_MILLIS);
                    run.measure("back", back.toString());
                    run.expect("follows", back.firstNew >= 0, "nothing the window painted since within " + CHANGE_MILLIS + " ms: " + back);
                    long wait;
                    Watch seen;
                    try (var starvation = new Starvation()) {
                        seen = watch(session, 2_000, printed(session));
                        wait = starvation.millis();
                    }
                    run.measure("seen", seen.toString());
                    run.measure("longest-wait-ms", wait);
                    run.expect("goes-on", seen.failure == null && !seen.ended && seen.unreadable == 0 && seen.backwards == 0
                                    && seldomTorn(run, session, seen),
                            seen.toString());
                    // here only the change is judged; the moving cases hold the age of the pictures to its limit
                    run.expect("fresh", seen.oldest <= CHANGE_MILLIS + wait, "old pictures: " + seen);
                    run.expect("size", session.width() == window.width() && session.height() == window.height(),
                            "the size changed: " + session.width() + "x" + session.height());
                }
            }
        });
    }

    /** Has ffmpeg look at the window itself: a window that is not painted, or covered, says nothing of the library. */
    private static void painted(CaseRun run, int[] window) throws Exception {
        if (Platform.current() == Platform.MACOS) {
            return;
        }
        var width = window[2] & ~1;
        var height = window[3] & ~1;
        var luma = desktop(run, window[0], window[1], width, height);
        var picture = YuvPicture.allocate(width, height, ChromaFormat.YUV420, false, ColorInfo.BT601_LIMITED);
        for (var row = 0; row < height; row++) {
            System.arraycopy(luma, row * width, picture.y(), row * picture.yStride(), width);
        }
        run.measure("ffmpeg", ClockWindow.time(picture) >= 0 ? "reads the window" : "does not read the window");
        Skip.unless(ClockWindow.time(picture) >= 0, "env:window-covered", "ffmpeg does not see the test window either");
    }

    @TestFactory
    @DisplayName("the sound of a window comes with its picture")
    Stream<DynamicTest> sound() throws Exception {
        return Check.of(PictureLiveTest.class).cases("sound", Platform.current() == Platform.MACOS
                // the screen's sound tells a stream without any from one that misses the window's
                ? ways() : List.of(ways().getFirst()), (way, run) -> {
            var cable = LiveAudio.cable();
            var before = SystemState.read();
            LiveAudio.requireQuiet(before);
            try (var fixture = window()) {
                fixture.ask("BEEP " + SoundTool.javaName(cable.output()));
                var window = fixture.find();
                var options = ScreenCaptureOptions.builder().frameRate(RATE).cursor(false).capturesAudio(true)
                        .audioOptions(AudioStreamOptions.builder().sampleRate(LiveAudio.RATE).channels(2).build());
                try (var outside = cable.recorder(); var session = way.open(window, options); var starvation = new Starvation()) {
                    outside.go();
                    var bursts = new ArrayList<Long>();
                    var got = new double[2];
                    var sound = session.audio().orElseThrow();
                    var listener = Thread.ofPlatform().daemon().start(() -> listen(sound, bursts, got));
                    var flashes = new ArrayList<Long>();
                    var lit = true;
                    for (var picture = 0; picture < 8 * RATE; picture++) {
                        var frame = session.read();
                        var flash = ClockWindow.flash(frame.picture());
                        if (flash && !lit) {
                            flashes.add(frame.timestampMicros());
                        }
                        lit = flash;
                    }
                    sound.close();
                    listener.join(2_000);
                    var played = bursts(outside.recorded());
                    run.measure("bursts", bursts.size() + ", java-sound " + played);
                    run.measure("sound", String.format(java.util.Locale.ROOT, "%.0f frames, the loudest sample %.4f", got[0], got[1]));
                    Skip.unless(played >= 5, "env:player-silent", "the second recorder does not hear the window's bursts either");
                    if (bursts.isEmpty() && Platform.current() == Platform.MACOS) {
                        // tells a session that drops the sound from a system that gives a screen capture none
                        session.close();
                        outsideSound(run, session.device() instanceof CaptureDevice.Window ? window.id() : "0");
                    }
                    var shift = shift(flashes, bursts);
                    run.measure("sound-after-picture-ms", shift);
                    run.measure("longest-wait-ms", starvation.millis());
                    run.expect("pairs", flashes.size() >= 5 && shift != Long.MIN_VALUE, "no one distance fits the flashes at "
                            + flashes + " and the bursts at " + bursts);
                    run.expect("together", shift >= -SOUND_AHEAD_MILLIS - WINDOW_MILLIS && shift <= SOUND_BEHIND_MILLIS + WINDOW_MILLIS,
                            "the sound is " + shift + " ms after the picture");
                }
            } finally {
                SystemState.unchanged(run, before);
            }
        });
    }

    /**
     * Returns the one distance in milliseconds at which nearly all flashes have a burst, or {@link Long#MIN_VALUE}: the
     * pauses differ, so that a wrong burst fits a flash by chance but not several.
     */
    private static long shift(List<Long> flashes, List<Long> bursts) {
        var best = Long.MIN_VALUE;
        var most = 0;
        for (var flash : flashes) {
            for (var burst : bursts) {
                var tried = burst - flash;
                // a picture comes every thirtieth of a second, so the distances differ by as much
                var fits = flashes.stream().map(at -> bursts.stream().map(other -> other - at - tried)
                        .filter(rest -> Math.abs(rest) <= 1_000_000 / RATE).findFirst()).flatMap(java.util.Optional::stream).toList();
                if (fits.size() > most) {
                    most = fits.size();
                    best = (tried + fits.stream().sorted().skip(fits.size() / 2).findFirst().orElseThrow()) / 1_000;
                }
            }
        }
        // the first and the last flash may have their burst outside the recording
        return most >= flashes.size() - 2 && most >= 4 ? best : Long.MIN_VALUE;
    }

    /** Returns how many bursts a recording has. */
    private static int bursts(float[][] recording) {
        var bursts = 0;
        var quiet = 0;
        for (var sample : recording[0]) {
            if (Math.abs(sample) < 1e-3) {
                quiet++;
            } else {
                bursts += quiet > LiveAudio.RATE / 100 ? 1 : 0;
                quiet = 0;
            }
        }
        return bursts;
    }

    /** Skips the case when another capture of the same screen or window with ScreenCaptureKit does not hear the bursts either. */
    private static void outsideSound(CaseRun run, String window) throws Exception {
        var process = new ProcessBuilder("swift", SystemState.script("screen-sound.swift").toString(), window, "6")
                .redirectErrorStream(true).start();
        var said = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        process.waitFor();
        run.measure("outside", said.strip());
        var heard = said.lines().filter(line -> line.startsWith("SOUND ")).map(line -> line.split(" ")).findFirst();
        // a burst comes every second or so
        Skip.unless(heard.isPresent() && Integer.parseInt(heard.get()[3]) >= 3, "env:screen-sound-unproven",
                "another capture of this Mac's screen hears no bursts either: " + said.lines().limit(3).toList());
    }

    /** Notes the time of the first frame of each burst, the number of frames and the loudest sample. */
    private static void listen(com.github.auties00.smalt.capture.audio.AudioCaptureSession sound, List<Long> bursts, double[] got) {
        var part = new float[sound.periodFrames() * sound.channels()];
        var quiet = 0;
        try {
            for (var count = sound.read(part, 0, sound.periodFrames()); count > 0; count = sound.read(part, 0, sound.periodFrames())) {
                got[0] += count;
                for (var frame = 0; frame < count; frame++) {
                    got[1] = Math.max(got[1], Math.abs(part[frame * sound.channels()]));
                    if (Math.abs(part[frame * sound.channels()]) < 1e-3) {
                        quiet++;
                    } else {
                        // the noise crosses zero now and then, but not for a hundredth of a second
                        if (quiet > LiveAudio.RATE / 100) {
                            bursts.add(sound.timestampMicros() + frame * 1_000_000L / sound.sampleRate());
                        }
                        quiet = 0;
                    }
                }
            }
        } catch (CaptureException | InterruptedException stopped) {
            // the case counts the bursts
        }
    }
}
