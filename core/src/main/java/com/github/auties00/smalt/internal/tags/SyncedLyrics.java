package com.github.auties00.smalt.internal.tags;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Converts synchronized lyrics between the timed syllables of an ID3v2 {@code SYLT} frame (ID3v2.4 native frames,
 * section 4.9) and LRC text, the form {@link com.github.auties00.smalt.metadata.StandardTag#SYNCED_LYRICS} holds.
 *
 * <p>Each lyrics line is one LRC line that starts with the time of its first syllable in square brackets
 * ({@code [mm:ss.xxx]}); the later syllables of the line follow with their own time in angle brackets
 * ({@code <mm:ss.xxx>}), as the enhanced LRC format writes word times. A {@code SYLT} syllable starts a line when it is
 * the first one or its text starts with a newline, the convention of the specification.
 *
 * <p>Parsing also takes the common LRC forms other tools write: centisecond and decisecond fractions, several times
 * in front of one line (a repeated line), identification tags ({@code [ar:...]}) which are skipped, and the
 * {@code [offset:...]} tag, whose milliseconds are subtracted from every time.
 */
final class SyncedLyrics {
    /**
     * Matches an LRC time: minutes, seconds below 60 and an optional fraction of one to three digits.
     */
    private static final Pattern CLOCK = Pattern.compile("(\\d{1,6}):(\\d{1,2})(?:[.:](\\d{1,3}))?");

    /**
     * Matches a syllable time inside a line.
     */
    private static final Pattern SYLLABLE = Pattern.compile("<(\\d{1,6}:\\d{1,2}(?:[.:]\\d{1,3})?)>");

    /**
     * Matches an identification tag line, such as {@code [ar:Artist]} or {@code [offset:+250]}.
     */
    private static final Pattern ID_TAG = Pattern.compile("\\[([A-Za-z#]+):(.*)]");

    /**
     * The largest time a {@code SYLT} time stamp holds, in milliseconds.
     */
    private static final long MAX_MILLIS = 0xFFFFFFFFL;

    private SyncedLyrics() {
        throw new AssertionError();
    }

    /**
     * Formats syllables as LRC text.
     *
     * @param syllables the syllables in order; the first starts a line whatever its flag says
     * @return the LRC text, lines separated by {@code \n}
     */
    static String format(List<Syllable> syllables) {
        var out = new StringBuilder();
        for (var index = 0; index < syllables.size(); index++) {
            var syllable = syllables.get(index);
            if (index == 0 || syllable.lineStart()) {
                if (index > 0) {
                    out.append('\n');
                }
                out.append('[').append(clock(syllable.millis())).append(']');
            } else {
                out.append('<').append(clock(syllable.millis())).append('>');
            }
            out.append(syllable.text());
        }
        return out.toString();
    }

    /**
     * Parses LRC text into syllables, the lines in time order.
     *
     * @param lrc the LRC text
     * @return the syllables, or {@code null} when the text holds a line without a time, a repeated line with
     * syllable times, a time a {@code SYLT} frame cannot hold, or no timed line at all
     */
    static List<Syllable> parse(String lrc) {
        var lines = new ArrayList<List<Syllable>>();
        var offset = 0L;
        for (var raw : lrc.split("\n", -1)) {
            var line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
            if (line.isBlank()) {
                continue;
            }
            var times = new ArrayList<Long>();
            var position = 0;
            while (position < line.length() && line.charAt(position) == '[') {
                var close = line.indexOf(']', position);
                var time = close < 0 ? -1 : millis(line.substring(position + 1, close));
                if (time < 0) {
                    break;
                }
                times.add(time);
                position = close + 1;
            }
            if (times.isEmpty()) {
                var tag = ID_TAG.matcher(line.strip());
                if (!tag.matches()) {
                    return null;
                }
                if (tag.group(1).equalsIgnoreCase("offset")) {
                    try {
                        offset = Long.parseLong(tag.group(2).strip().replace("+", ""));
                    } catch (NumberFormatException exception) {
                        return null;
                    }
                }
                continue;
            }
            var body = line.substring(position);
            var matcher = SYLLABLE.matcher(body);
            var syllables = new ArrayList<long[]>();
            var texts = new ArrayList<String>();
            var start = 0;
            while (matcher.find()) {
                texts.add(body.substring(start, matcher.start()));
                syllables.add(new long[]{millis(matcher.group(1))});
                start = matcher.end();
            }
            texts.add(body.substring(start));
            if (!syllables.isEmpty() && times.size() > 1) {
                return null;
            }
            for (var time : times) {
                var parsed = new ArrayList<Syllable>();
                parsed.add(new Syllable(time, texts.getFirst(), true));
                for (var index = 0; index < syllables.size(); index++) {
                    var at = syllables.get(index)[0];
                    if (at < 0) {
                        return null;
                    }
                    parsed.add(new Syllable(at, texts.get(index + 1), false));
                }
                lines.add(parsed);
            }
        }
        if (lines.isEmpty()) {
            return null;
        }
        lines.sort((a, b) -> Long.compare(a.getFirst().millis(), b.getFirst().millis()));
        var result = new ArrayList<Syllable>();
        for (var line : lines) {
            for (var syllable : line) {
                var time = Math.max(0, syllable.millis() - offset);
                if (time > MAX_MILLIS) {
                    return null;
                }
                result.add(new Syllable(time, syllable.text(), syllable.lineStart()));
            }
        }
        return List.copyOf(result);
    }

    /**
     * Parses an LRC time.
     *
     * @param text the time without its brackets
     * @return the time in milliseconds, or {@code -1} when the text is not a time
     */
    private static long millis(String text) {
        var matcher = CLOCK.matcher(text);
        if (!matcher.matches()) {
            return -1;
        }
        var seconds = Integer.parseInt(matcher.group(2));
        if (seconds > 59) {
            return -1;
        }
        var fraction = matcher.group(3);
        var millis = fraction == null ? 0 : Integer.parseInt((fraction + "00").substring(0, 3));
        return Long.parseLong(matcher.group(1)) * 60_000 + seconds * 1000L + millis;
    }

    /**
     * Formats an LRC time.
     *
     * @param millis the time in milliseconds
     * @return the time, such as {@code 01:02.500}
     */
    private static String clock(long millis) {
        return String.format(Locale.ROOT, "%02d:%02d.%03d", millis / 60_000, millis / 1000 % 60, millis % 1000);
    }

    /**
     * One timed piece of text.
     *
     * @param millis the time it is sung at, in milliseconds from the start
     * @param text the text, without the newline that marks the start of a line
     * @param lineStart whether the text starts a lyrics line
     */
    record Syllable(long millis, String text, boolean lineStart) {
    }
}
