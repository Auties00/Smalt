package com.github.auties00.smalt.harness.players;

import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Json;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

/** The rules of a played presentation: which hold, and what is wrong where one does not. */
final class Rules {
    /**
     * How far the ends of a stream may be from those of the content, in seconds: a sound begins with up to 2,112
     * samples of priming (44 ms) and ends within a frame of 1,024 (21 ms), and a picture lasts 40 ms.
     */
    private static final double END = 0.11;

    /**
     * The most pictures a player may show late in all of a transport stream: it has no edit list, and the players start
     * the clock at the first decoding time, which is as far before the first picture as pictures are reordered.
     */
    private static final int REORDERED = 2;

    /** Half a picture: a picture shown further from its time than that is another picture's. */
    private static final double HALF = 0.5 / Content.FPS;

    /** Half the step between the tones of two seconds, in hertz. */
    private static final double TONE = Content.STEP / 2.0;

    /**
     * How far the sound may be from its place, in milliseconds: less than half a frame of AAC, so that priming that was
     * not taken off (21 ms) is told from the error of the measurement, which is a few milliseconds.
     */
    private static final double SYNC = 10;

    /** WebVTT writes milliseconds; players shift them by the start of a stream, which is off by up to a picture. */
    private static final double CUE = 1.0 / Content.FPS;

    private final Map<String, String> states = new LinkedHashMap<>();
    /** What was measured for each rule, whether it holds or not. */
    private final Map<String, String> measured = new HashMap<>();
    /** What goes wrong in a rule, without what differs from one try to the next: a number, or anything that equals. */
    private final Map<String, List<Object>> faults = new LinkedHashMap<>();
    private final int reordered;

    /** The seconds by which the player shows all pictures later than the content has them. */
    private double late;

    Rules() {
        this(false);
    }

    /** Creates the rules for a presentation in transport streams or in anything else. */
    Rules(boolean transportStream) {
        this.reordered = transportStream ? REORDERED : 0;
    }

    /** A way to play a package. */
    @FunctionalInterface
    interface Play {
        Rules run() throws Exception;
    }

    /** Takes back that a presentation never ended, and the one stall this makes, where that is the player's doing. */
    boolean endless() {
        var trouble = states.get("trouble");
        if (trouble != null && faults.get("trouble").size() == 1 && trouble.contains("bufferStalledError")) {
            states.put("trouble", null);
        }
        return states.replace("ends", null) != null;
    }

    Set<String> breaks() {
        return states.entrySet().stream().filter(entry -> entry.getValue() != null).map(Map.Entry::getKey)
                .collect(Collectors.toSet());
    }

    boolean broken() {
        return !breaks().isEmpty();
    }

    /** The longest time in milliseconds for which the machine ran neither the page nor a thread that waits. */
    private long stood;

    void stood(long milliseconds) {
        stood = milliseconds;
    }

    long stood() {
        return stood;
    }

    /**
     * Plays a package and states its rules. A rule that does not hold is tried again, since a player stalls on a busy
     * machine too: the rules that two of up to three tries break stay broken, and else those of the last. Those are
     * then asked of the package of another packager: where the player breaks it there as well, the
     * player is at fault, and the report names it under {@code report.player}. Another fault of
     * the same rule there is no excuse. A rule that one try broke and that does not stay broken is recorded as
     * {@code unsteady}.
     *
     * @param run the case
     * @param smalt plays Smalt's package
     * @param reference plays the other packager's, or {@code null} where none can make it
     */
    static void settle(CaseRun run, Play smalt, Play reference) throws Exception {
        var tries = new ArrayList<>(List.of(smalt.run()));
        if (tries.getFirst().broken()) {
            tries.add(smalt.run());
            // where the second breaks other rules, a third decides
            if (tries.getLast().broken() && !tries.getFirst().breaks().equals(tries.getLast().breaks())) {
                tries.add(smalt.run());
            }
        }
        var often = tries.stream().flatMap(rules -> rules.breaks().stream()).filter(rule -> tries.stream().filter(
                rules -> rules.breaks().contains(rule)).count() > 1).collect(Collectors.toSet());
        // three tries that break three different rules are no pass either
        var broken = often.isEmpty() ? tries.getLast().breaks() : often;
        var results = new LinkedHashMap<String, String>();
        var faults = new HashMap<String, List<Object>>();
        var once = new LinkedHashMap<String, String>();
        for (var rules : tries) {
            for (var entry : rules.states.entrySet()) {
                var rule = entry.getKey();
                results.putIfAbsent(rule, null);
                if (entry.getValue() != null && broken.contains(rule)) {
                    results.put(rule, entry.getValue());
                    faults.put(rule, rules.faults.get(rule));
                } else if (entry.getValue() != null) {
                    once.put(rule, entry.getValue());
                }
            }
        }
        // the other package gets as many tries as Smalt's: what a player does to one play in two, one try may not show
        var others = new ArrayList<Rules>();
        while (reference != null && others.size() < Math.max(2, tries.size()) && (others.isEmpty()
                ? !(broken.isEmpty() && once.isEmpty())
                : broken.stream().anyMatch(rule -> others.getFirst().states.containsKey(rule)
                        && !shared(rule, faults, others)))) {
            others.add(reference.run());
        }
        var unsteady = new LinkedHashMap<String, Object>();
        once.forEach((rule, message) -> {
            var held = tries.stream().filter(rules -> rules.states.containsKey(rule) && rules.states.get(rule) == null)
                    .map(rules -> rules.measured.get(rule)).findFirst();
            unsteady.put(rule, Map.of("broken", message, "held", held.orElse("not stated in another try"), "reference",
                    said(rule, others)));
        });
        if (!unsteady.isEmpty()) {
            run.measure("unsteady", unsteady);
        }
        var player = new ArrayList<String>();
        for (var entry : results.entrySet()) {
            var rule = entry.getKey();
            var message = entry.getValue();
            if (message != null && shared(rule, faults, others)) {
                player.add(rule + ": " + message + "; the other packager's: " + said(rule, others));
                message = null;
            }
            run.expect(rule, message == null, message + " (the other packager's: " + said(rule, others) + ")");
        }
        if (!player.isEmpty()) {
            run.measure("report.player", player);
        }
    }

    /** What is wrong at a time that was sought. */
    private record Sought(double time, double off) {
    }

    /** Returns whether a play of the other package shows the fault of a rule too. */
    private static boolean shared(String rule, Map<String, List<Object>> faults, List<Rules> others) {
        return others.stream().anyMatch(other -> other.states.get(rule) != null
                && alike(rule, faults.get(rule), other.faults.get(rule)));
    }

    /** Returns what the plays of the other package say about a rule. */
    private static String said(String rule, List<Rules> others) {
        var stated = others.stream().filter(other -> other.states.containsKey(rule)).toList();
        var breaks = stated.stream().map(other -> other.states.get(rule)).filter(Objects::nonNull).toList();
        return stated.isEmpty() ? "none" : breaks.isEmpty() ? "holds in " + stated.size() + " of " + stated.size()
                : "broken in " + breaks.size() + " of " + stated.size() + ": " + breaks.getFirst();
    }

    /** Returns whether two packages break a rule in the same way and as often. */
    private static boolean alike(String rule, List<Object> faults, List<Object> others) {
        if (faults.size() != others.size()) {
            return false;
        }
        for (var i = 0; i < faults.size(); i++) {
            if (!alike(rule, faults.get(i), others.get(i))) {
                return false;
            }
        }
        return true;
    }

    /** Returns whether two faults are the same, a number as nearly as the rule itself measures. */
    private static boolean alike(String rule, Object fault, Object other) {
        if (Objects.equals(fault, other)) {
            return true;
        }
        if (fault instanceof Sought(var time, var off) && other instanceof Sought(var otherTime, var otherOff)) {
            return time == otherTime && alike(rule, (Object) off, otherOff);
        }
        if (!(fault instanceof Double size) || !(other instanceof Double otherSize)) {
            return false;
        }
        return switch (rule) {
            case "sync" -> Math.abs(size - otherSize) <= SYNC;
            case "seek-sound" -> Math.abs(size - otherSize) <= TONE;
            case "date" -> Math.abs(size - otherSize) <= CUE;
            case "duration" -> Math.abs(size - otherSize) <= END;
            // where a player halts moves with the machine by some pictures
            case "ends" -> Math.abs(size - otherSize) <= 0.5;
            // less of these is better
            case "delay" -> size - otherSize <= 0.5;
            case "halts", "whole-pictures" -> size <= otherSize;
            // pictures
            default -> Math.abs(size - otherSize) <= 1;
        };
    }

    /** States a rule; one that was stated before stays broken once it is. */
    void state(String rule, boolean holds, String message) {
        state(rule, holds, message, message);
    }

    /** States a rule, and what is wrong in a form that can be compared. */
    void state(String rule, boolean holds, String message, Object fault) {
        measured.put(rule, message);
        if (!holds) {
            faults.computeIfAbsent(rule, key -> new ArrayList<>()).add(fault);
            states.merge(rule, message, (first, second) -> first + "; " + second);
        } else {
            states.putIfAbsent(rule, null);
        }
    }

    static double number(Object root, Object... path) {
        return Json.at(root, path) instanceof Json.Num number ? number.value() : Double.NaN;
    }

    private static List<double[]> pairs(Object root, String key) {
        return Json.list(root, key).stream().map(pair -> new double[]{number(pair, 0), number(pair, 1)}).toList();
    }

    /** Returns what a player that failed says, without the addresses and times in it. */
    static List<String> failure(Object state) {
        return Json.list(state, "fatal").stream().map(text -> text.toString().replaceFirst("[\\[(].*", "")).distinct()
                .toList();
    }

    /** Judges what holds for every presentation: no failure, played to its end, nothing the player had to mend. */
    void played(Object played) {
        if (Json.at(played, "declared") != null) {
            state("size", number(played, "declared", 0) == number(played, "width") && number(played, "declared", 1)
                    == number(played, "height"), "pictures of " + number(played, "width") + " by " + number(played,
                    "height") + " are declared as " + Json.write(Json.at(played, "declared")));
        }
        state("errors", Json.list(played, "fatal").isEmpty(), "failed: " + Json.write(Json.at(played, "fatal")),
                failure(played));
        state("ends", Boolean.TRUE.equals(Json.at(played, "ended")), "stopped at " + number(played, "time") + " of "
                + number(played, "duration") + ": " + tail(Json.list(played, "events")), number(played, "time"));
        // a player that jumps a hole or restarts a halted decoder hides it from the viewer, not from its log; the time
        // before the first picture of a transport stream, which its decoding order makes, is no hole
        var trouble = Json.list(played, "events").stream().map(Object::toString).filter(event ->
                event.contains("gapjumped") && Double.parseDouble(event.substring(event.lastIndexOf(' ') + 1))
                        > (double) reordered / Content.FPS + 0.0005
                || event.contains("stalldetected") || event.contains("hls.js:")
                || event.contains("shaka:")).toList();
        // the same trouble at another moment is the same, as often
        state("trouble", trouble.isEmpty(), "the player reports " + trouble, trouble.stream().map(event ->
                event.replaceAll("[\\d.]+", "#")).toList());
    }

    /** Judges that a player never runs dry: it waits for data only where it starts, after a seek and at the end. */
    private void smooth(Object played, double seconds) {
        var halts = new ArrayList<String>();
        var playing = false;
        for (var entry : Json.list(played, "events")) {
            var event = entry.toString();
            if (event.contains(" playing: ")) {
                playing = true;
            } else if (event.contains(" seeking: ")) {
                playing = false;
            } else if (event.contains(" waiting: ") && playing) {
                var time = Double.parseDouble(event.substring(event.lastIndexOf(' ') + 1));
                if (time < seconds - END - REORDERED / (double) Content.FPS) {
                    halts.add(event);
                }
            }
        }
        state("halts", halts.isEmpty(), "the player runs dry: " + halts, (double) halts.size());
    }

    /** Judges a presentation played from its start to its end. */
    void wholePlay(Object played, double seconds, boolean pictures) {
        played(played);
        var duration = number(played, "duration");
        var end = END + reordered / (double) Content.FPS;
        state("duration", Math.abs(duration - seconds) <= end, duration + " s, the content has " + seconds, duration);
        var buffered = pairs(played, "buffered");
        state("buffered", buffered.size() == 1 && buffered.getFirst()[0] <= end
                && buffered.getFirst()[1] >= seconds - end, "holes in what was buffered: "
                + Json.write(Json.at(played, "buffered")), buffered.stream().map(range -> Math.round(range[0])
                + "-" + Math.round(range[1])).toList());
        smooth(played, seconds);
        if (pictures) {
            pictures(played, seconds);
            decoded(played, seconds);
        }
    }

    /** Judges a picture of an encrypted presentation. */
    void still(double time, int shown) {
        var expected = (int) Math.floor(time * Content.FPS);
        state("seek-picture", Math.abs(shown - expected) <= 1, "a seek to " + time + " shows picture " + shown
                + ", not " + expected, new Sought(time, shown - expected));
    }

    void decoded(Object played, double seconds) {
        // the players decode every picture, whatever the screen can show of them, and some twice: those of two
        // qualities, or those before the place a player starts again from
        var decoded = number(played, "decoded");
        state("decoded", decoded >= seconds * Content.FPS, decoded + " pictures decoded of "
                + seconds * Content.FPS, decoded);
    }

    /** Judges the pictures of a presentation that was joined while it grew: in order, without a jump, to the last. */
    void follows(Object played, double seconds) {
        var shown = pairs(played, "pictures");
        whole(shown);
        smooth(played, seconds + late);
        var jumps = new ArrayList<String>();
        var places = new TreeSet<Long>();
        for (var i = 1; i < shown.size(); i++) {
            var before = shown.get(i - 1);
            var after = shown.get(i);
            // where media time goes on, the pictures go on with it; the next may be up before the page read this one
            if (Math.abs(after[0] - before[0] - (after[1] - before[1]) / Content.FPS) > 3 * HALF) {
                places.add(Math.round(before[0]));
                jumps.add("from picture " + (int) before[1] + " at " + before[0] + " to " + (int) after[1] + " at "
                        + after[0]);
            }
            // a second of pictures is more than a busy machine leaves out at the normal rate
            if (after[1] < before[1] || after[1] - before[1] > Content.FPS) {
                places.add(Math.round(before[0]));
                jumps.add("from picture " + (int) before[1] + " to " + (int) after[1]);
            }
        }
        state("times", jumps.isEmpty(), "jumps " + jumps.stream().limit(5).toList(), places);
        state("shown", !shown.isEmpty() && shown.getLast()[1] >= (seconds - 1) * Content.FPS, shown.size()
                + " pictures shown, the last " + (shown.isEmpty() ? "none" : (int) shown.getLast()[1]),
                shown.isEmpty() ? "none" : (Object) shown.getLast()[1]);
    }

    /**
     * Takes the start of a presentation from the pictures: a player that joins one whose first segments are gone counts
     * its time from the oldest that is left.
     *
     * @param segment the seconds of a segment
     */
    void joined(Object played, int segment) {
        var off = pairs(played, "pictures").stream().filter(picture -> picture[1] >= 0).map(picture ->
                picture[0] - picture[1] / Content.FPS).sorted().toList();
        if (!off.isEmpty()) {
            late = Math.round(off.get(off.size() / 2) / segment) * segment;
        }
    }

    /** Judges the dates of the pictures: the presentation names the moment each was made. */
    void dates(Object played, long start) {
        var off = pairs(played, "dates").stream().filter(picture -> picture[0] >= 0).map(picture ->
                (picture[1] - start) / 1000 - picture[0] / Content.FPS).sorted().toList();
        var median = off.isEmpty() ? Double.NaN : off.get(off.size() / 2);
        state("date", Math.abs(median) <= CUE, off.isEmpty() ? "the player knows no date" : "pictures are dated "
                + median + " s after they were made", median);
    }

    /** Judges that a player finds everything a live presentation still offers, from the oldest on. */
    void window(Object seek) {
        state("window", Boolean.TRUE.equals(Json.at(seek, "landed")) && number(seek, "number") >= 0,
                "the oldest picture on offer is not there: " + Json.write(seek));
    }

    private void whole(List<double[]> shown) {
        var damaged = shown.stream().filter(picture -> picture[1] < 0).map(picture -> picture[0]).toList();
        state("whole-pictures", damaged.isEmpty(), damaged.size() + " of " + shown.size() + " pictures are damaged, at "
                + damaged.stream().limit(5).toList(), (double) damaged.size());
    }

    /** Judges the pictures shown: each at its time, none foreign, from the first second to the last. */
    void pictures(Object played, double seconds) {
        var shown = pairs(played, "pictures");
        var wrong = new ArrayList<String>();
        var places = new TreeSet<Long>();
        var aheads = new ArrayList<Double>();
        var numbers = new TreeSet<Integer>();
        for (var picture : shown) {
            if (picture[1] < 0) {
                continue;
            }
            numbers.add((int) picture[1]);
            aheads.add(picture[1] - picture[0] * Content.FPS);
        }
        aheads.sort(null);
        var most = aheads.isEmpty() ? 0 : Math.round(aheads.get(aheads.size() / 2));
        late = -most / (double) Content.FPS;
        if (most > 0 || most < -reordered) {
            wrong.add("most pictures are " + -most + " pictures late");
        }
        for (var picture : shown) {
            // at four times the rate the next pictures may be up before the page has read the one it was told of; a
            // picture is never older than that
            var ahead = picture[1] - picture[0] * Content.FPS - most;
            if (picture[1] >= 0 && (ahead < -0.5 || ahead > 2.5)) {
                places.add(Math.round(picture[0]));
                wrong.add("picture " + (int) picture[1] + " at " + picture[0]);
            }
        }
        state("times", wrong.isEmpty(), "pictures at a wrong time: " + wrong.stream().limit(5).toList(),
                List.of(most, places));
        whole(shown);
        state("shown", !numbers.isEmpty() && numbers.first() < Content.FPS
                && numbers.last() >= (seconds - 1) * Content.FPS, shown.size() + " pictures shown, from "
                + (numbers.isEmpty() ? "none" : numbers.first() + " to " + numbers.last()), numbers.isEmpty() ? "none"
                : List.of(numbers.first() / Content.FPS, numbers.last() / Content.FPS));
    }

    /**
     * Judges the sound of all that was played: the tone of each second, in all of its middle. That leaves out what is
     * heard at once (43 ms, four times that at four times the rate) and the delay of the browser.
     */
    void heard(Object played, double seconds, String language) {
        // a player that hurries back to the edge of a live presentation changes its rate, and the tone with it
        var steady = Json.list(played, "heard").stream().filter(moment -> number(moment, 2) == 1).toList();
        var changing = Json.list(played, "heard").stream().filter(moment -> number(moment, 2) != 1).map(moment ->
                (int) Math.floor(number(moment, 0) - late)).collect(Collectors.toSet());
        var heard = steady.stream().map(moment -> new double[]{number(moment, 0), number(moment, 1)}).toList();
        var wrong = new TreeSet<Integer>();
        // the end of a second is heard in the next, but no other tone is; what is heard first is the silence before
        var odd = new TreeMap<Integer, Integer>();
        for (var moment : heard) {
            var time = moment[0] - late;
            if (moment[0] > heard.getFirst()[0] + 0.4 && time < seconds
                    && Math.abs(moment[1] - Content.tone(language, time)) > TONE
                    && Math.abs(moment[1] - Content.tone(language, time - 0.4)) > TONE) {
                odd.merge((int) Math.floor(time), 1, Integer::sum);
            }
        }
        // a busy machine drops a sound now and then
        odd.forEach((second, count) -> {
            if (count > 1) {
                wrong.add(second);
            }
        });
        var first = heard.isEmpty() ? 0 : (int) Math.ceil(heard.getFirst()[0] - late - 0.5);
        for (var second = first; second < (int) seconds; second++) {
            var tone = Content.tone(language, second);
            var start = second + late;
            var middle = heard.stream().filter(moment -> moment[0] > start + 0.4 && moment[0] < start + 0.95).toList();
            if (middle.isEmpty() && !changing.contains(second)
                    || middle.stream().filter(moment -> Math.abs(moment[1] - tone) > TONE).count() > 1) {
                wrong.add(second);
            }
        }
        state("sound", !heard.isEmpty() && wrong.isEmpty(), "another sound, or none, in the seconds " + wrong + ": "
                + heard.stream().filter(moment -> wrong.contains((int) Math.floor(moment[0] - late))).limit(12)
                .map(moment -> Math.round(moment[1]) + " Hz at " + moment[0]).toList(), wrong);
    }

    /** Judges a seek: the picture of that time is shown, and the tone of that second is heard. */
    void seek(Object seek, double time, boolean pictures, String language) {
        state("seek", Boolean.TRUE.equals(Json.at(seek, "landed")), "a seek to " + time + " never ended");
        if (pictures) {
            var expected = (int) Math.floor((time - late) * Content.FPS);
            var shown = number(seek, "number");
            // the time of a seek between two pictures may round to either
            state("seek-picture", Math.abs(shown - expected) <= 1, "a seek to " + time + " shows picture " + shown
                    + ", not " + expected, new Sought(time, shown - expected));
        }
        var heard = number(seek, "tone");
        var tone = Content.tone(language, number(seek, "toneTime") - 0.1 - late);
        state("seek-sound", Math.abs(heard - tone) <= TONE, "after a seek to " + time + " a tone of "
                + Math.round(heard) + " Hz is heard, not " + tone, new Sought(time, heard - tone));
    }

    /** Judges the distance between the pictures and the sound, against that of the browser itself. */
    void sync(double sound, double delay) {
        var off = sound - delay - late * 1000;
        state("sync", Math.abs(off) <= SYNC, "the sound is " + Math.round(off * 10) / 10.0 + " ms later than the "
                + "pictures, or the clock of a sound alone", off);
    }

    /** Judges what a player shows of the key frames alone: those of {@link Shows#GROUP}, each at its time. */
    void trick(Object trick, Player player) {
        state("trick-found", Boolean.TRUE.equals(Json.at(trick, "found")), "the player finds no key frames to show");
        var shown = pairs(trick, "shown");
        var wrong = new ArrayList<String>();
        var keys = new TreeSet<Integer>();
        for (var picture : shown) {
            var number = (int) picture[1];
            var expected = (int) Math.floor(picture[0] * Content.FPS / Shows.GROUP) * Shows.GROUP;
            // Shaka Player starts with the pictures it had before it changed to the key frames
            if (player == Player.SHAKA && picture[0] < 2.0 * Shows.GROUP / Content.FPS) {
                continue;
            }
            keys.add(number);
            if (number != expected) {
                wrong.add("picture " + number + " at " + picture[0] + ", not " + expected);
            }
        }
        state("trick", wrong.isEmpty() && keys.size() >= 3, "of the key frames the player shows " + keys + "; wrong: "
                + wrong.subList(0, Math.min(5, wrong.size())));
    }

    /** Judges the cues of {@link Shows#webVtt}, each at its time and with its settings. */
    void cues(Object cues, String language, Player player) {
        var found = new LinkedHashMap<String, Object>();
        var twice = new ArrayList<String>();
        for (var cue : Json.list(cues)) {
            var text = Json.at(cue, "text").toString();
            if (found.put(text, cue) != null) {
                twice.add(text);
            }
        }
        state("cues-once", twice.isEmpty(), "cues shown twice at a time: " + twice, Set.copyOf(twice));
        var wrong = new ArrayList<String>();
        for (var second = 0; second < Content.SECONDS; second++) {
            var text = language + " " + second;
            var cue = found.remove(text);
            var end = second == 7 ? 8.9 : second + 0.8;
            if (cue == null) {
                wrong.add(text + " is missing");
                continue;
            }
            if (Math.abs(number(cue, "start") - late - second - 0.2) > CUE
                    || Math.abs(number(cue, "end") - late - end) > CUE) {
                wrong.add(text + " from " + number(cue, "start") + " to " + number(cue, "end"));
            }
            var placed = switch (second) {
                case 3 -> number(cue, "line") == 0;
                case 4 -> number(cue, "position") == 20 && number(cue, "size") == 60;
                case 5 -> "rl".equals(Json.at(cue, "vertical"));
                default -> true;
            };
            if (!placed) {
                wrong.add(text + " without its settings: " + Json.write(cue));
            }
        }
        state("cues", wrong.isEmpty() && found.isEmpty(), wrong + ", and others: " + found.keySet(),
                List.of(wrong, found.keySet()));
    }

    private static List<?> tail(List<?> list) {
        return list.subList(Math.max(0, list.size() - 6), list.size());
    }
}
