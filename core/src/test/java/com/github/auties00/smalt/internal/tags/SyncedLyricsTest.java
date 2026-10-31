package com.github.auties00.smalt.internal.tags;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Covers the conversion between the timed syllables of an ID3v2 {@code SYLT} frame and LRC text: line and syllable
 * times, the LRC forms other tools write, and the texts that are no LRC.
 */
@DisplayName("Synchronized lyrics")
class SyncedLyricsTest {
    @Test
    @DisplayName("formats lines and syllables as enhanced LRC and parses them back")
    void roundTrip() {
        var syllables = List.of(new SyncedLyrics.Syllable(1000, "Strang", true),
                new SyncedLyrics.Syllable(1250, "ers", false), new SyncedLyrics.Syllable(1500, " in the night", false),
                new SyncedLyrics.Syllable(61_005, "Ex", true), new SyncedLyrics.Syllable(6_000_000, "", true));
        var lrc = SyncedLyrics.format(syllables);
        assertEquals("[00:01.000]Strang<00:01.250>ers<00:01.500> in the night\n[01:01.005]Ex\n[100:00.000]", lrc);
        assertEquals(syllables, SyncedLyrics.parse(lrc));
    }

    @Test
    @DisplayName("reads centiseconds, repeated lines, identification tags and the offset")
    void lrcForms() {
        var lrc = "[ar:Artist]\r\n[ti:Title]\n[offset:+250]\n[00:12.34][01:00.5]Chorus\n\n[00:20]Verse\n";
        assertEquals(List.of(new SyncedLyrics.Syllable(12_090, "Chorus", true),
                new SyncedLyrics.Syllable(19_750, "Verse", true), new SyncedLyrics.Syllable(60_250, "Chorus", true)),
                SyncedLyrics.parse(lrc));
        assertEquals(List.of(new SyncedLyrics.Syllable(0, "Early", true)), SyncedLyrics.parse("[offset:500]\n[00:00.1]Early"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"plain lyrics", "", "[ar:Only tags]", "[00:61.00]bad seconds", "[00:01.00][00:02.00]a<00:01.50>b",
            "[00:01.00]ok\nno time", "[offset:soon]\n[00:01.00]x", "[071583:00.000]past the 32-bit range"})
    @DisplayName("rejects text that is no LRC a SYLT frame can hold")
    void notLrc(String text) {
        assertNull(SyncedLyrics.parse(text));
    }
}
