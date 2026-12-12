package com.github.auties00.smalt.internal.subtitle;

import com.github.auties00.smalt.MediaLimits;

import com.github.auties00.smalt.exception.MediaException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the clock time base of TTML1 (6.2.11 {@code ttp:timeBase}, 6.2.2 {@code ttp:clockMode}, 10.3.1 and N.1): time
 * expressions are clock times counted from the midnight of the reference clock, without frames, and
 * {@link TtmlDocument#realTime} relates them to real time as N.1 does. No TTML reference implements the clock time
 * base (ttconv and the IMSC profiles exclude it), so the expectations are those the specification's equations give.
 */
@DisplayName("TTML clock time base")
class TtmlClockTimeBaseTest {
    /**
     * Returns a document of the clock time base.
     *
     * @param parameters the parameters of the root element after {@code ttp:timeBase="clock"}
     * @param paragraphs the paragraphs of the body
     * @return the document
     */
    private static TtmlDocument document(String parameters, String paragraphs) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        return TtmlDocument.parse("<tt xmlns=\"http://www.w3.org/ns/ttml\" xmlns:ttp=\"http://www.w3.org/ns/ttml#parameter\""
                + " ttp:timeBase=\"clock\" " + parameters + "><body><div>" + paragraphs + "</div></body></tt>", MediaLimits.DEFAULT);
    }

    /**
     * Returns the start and end of each cue of a document.
     *
     * @param document the document
     * @return the times, in microseconds
     */
    private static List<List<Long>> times(TtmlDocument document) {
        return document.cues().stream().map(cue -> List.of(cue.startMicros(), cue.endMicros())).toList();
    }

    @Test
    @DisplayName("counts clock times and offset times in seconds from midnight: C = 3600 h + 60 m + s, or ticks / tickRate")
    void clockTimes() throws MediaException.Malformed, MediaException.LimitExceeded {
        var document = document("ttp:tickRate=\"10\"",
                "<p begin=\"10:00:00\" end=\"10:00:02.5\">a</p>"
                        + "<p begin=\"36005s\" dur=\"1500ms\">b</p>"
                        + "<p begin=\"600.1m\" end=\"360080t\">c</p>");
        assertEquals(List.of(List.of(36_000_000_000L, 36_002_500_000L), List.of(36_005_000_000L, 36_006_500_000L),
                List.of(36_006_000_000L, 36_008_000_000L)), times(document));
        assertEquals(TtmlDocument.ClockMode.UTC, document.clockMode().orElseThrow(), "utc is the default clock mode");
    }

    @Test
    @DisplayName("does not apply frames, sub-frames or the f metric, which TTML1 10.3.1 makes an error under the clock time base")
    void framesDoNotApply() throws MediaException.Malformed, MediaException.LimitExceeded {
        var document = document("ttp:frameRate=\"25\"",
                "<p begin=\"00:00:01\" end=\"00:00:04:12\">a</p>"
                        + "<p begin=\"00:00:05:10.1\" end=\"00:00:06\">b</p>"
                        + "<p begin=\"2s\" end=\"75f\">c</p>");
        // the end with frames is no time, so the paragraph lasts as long as the document; the begin with frames and
        // sub-frames is no time, so the paragraph begins with its parent
        var expected = TtmlDocument.parse("<tt xmlns=\"http://www.w3.org/ns/ttml\"><body><div>"
                + "<p begin=\"00:00:01\">a</p><p end=\"00:00:06\">b</p><p begin=\"2s\">c</p></div></body></tt>", MediaLimits.DEFAULT);
        assertEquals(times(expected), times(document));
        var media = TtmlDocument.parse("<tt xmlns=\"http://www.w3.org/ns/ttml\" xmlns:ttp=\"http://www.w3.org/ns/ttml#parameter\""
                + " ttp:frameRate=\"25\"><body><div><p begin=\"00:00:01\" end=\"00:00:04:12\">a</p></div></body></tt>", MediaLimits.DEFAULT);
        assertEquals(List.of(List.of(1_000_000L, 4_480_000L)), times(media), "the media time base keeps frames");
    }

    @Test
    @DisplayName("reads each clock mode and gives no clock mode under the media and smpte time bases")
    void clockModes() throws MediaException.Malformed, MediaException.LimitExceeded {
        assertEquals(TtmlDocument.ClockMode.LOCAL, document("ttp:clockMode=\"local\"", "").clockMode().orElseThrow());
        assertEquals(TtmlDocument.ClockMode.GPS, document("ttp:clockMode=\"gps\"", "").clockMode().orElseThrow());
        assertEquals(TtmlDocument.ClockMode.UTC, document("ttp:clockMode=\"utc\"", "").clockMode().orElseThrow());
        for (var base : List.of("media", "smpte")) {
            var other = TtmlDocument.parse("<tt xmlns=\"http://www.w3.org/ns/ttml\" xmlns:ttp=\"http://www.w3.org/ns/ttml#parameter\""
                    + " ttp:timeBase=\"" + base + "\" ttp:clockMode=\"gps\"><body/></tt>", MediaLimits.DEFAULT);
            assertTrue(other.clockMode().isEmpty(), base);
            assertThrows(IllegalStateException.class, () -> other.realTime(0, LocalDate.of(2024, 1, 1), ZoneOffset.UTC));
        }
    }

    @Test
    @DisplayName("places utc clock times from the UTC midnight of the day")
    void utcRealTime() throws MediaException.Malformed, MediaException.LimitExceeded {
        var document = document("", "<p begin=\"23:59:59.25\" end=\"24:00:01\">a</p>");
        var cue = document.cues().getFirst();
        var day = LocalDate.of(2026, 12, 5);
        assertEquals(Instant.parse("2026-12-05T23:59:59.250Z"), document.realTime(cue.startMicros(), day, ZoneOffset.UTC));
        assertEquals(Instant.parse("2026-12-06T00:00:01Z"), document.realTime(cue.endMicros(), day,
                ZoneId.of("Asia/Tokyo")), "the zone does not apply to utc");
    }

    @Test
    @DisplayName("places local clock times from the local midnight, counting elapsed seconds across a DST change")
    void localRealTime() throws MediaException.Malformed, MediaException.LimitExceeded {
        var document = document("ttp:clockMode=\"local\"", "<p begin=\"01:00:00\" end=\"03:30:00\">a</p>");
        var cue = document.cues().getFirst();
        var rome = ZoneId.of("Europe/Rome");
        var winter = LocalDate.of(2026, 1, 15);
        assertEquals(Instant.parse("2026-01-15T00:00:00Z"), document.realTime(cue.startMicros(), winter, rome));
        // on 2026-03-29 clocks go from 02:00 CET to 03:00 CEST: epochOffset is the local midnight (23:00 UTC the day
        // before) and C counts real seconds from it, so 3.5 hours later is 02:30 UTC
        var change = LocalDate.of(2026, 3, 29);
        assertEquals(Instant.parse("2026-03-29T02:30:00Z"), document.realTime(cue.endMicros(), change, rome));
    }

    @Test
    @DisplayName("places gps clock times from the GPS midnight, ahead of UTC by the leap seconds since 1980")
    void gpsRealTime() throws MediaException.Malformed, MediaException.LimitExceeded {
        var document = document("ttp:clockMode=\"gps\"", "<p begin=\"00:00:18\" end=\"00:00:20\">a</p>");
        var start = document.cues().getFirst().startMicros();
        // GPS time has been UTC + 18 s since the leap second at the end of 2016 (IERS Bulletin C)
        assertEquals(Instant.parse("2026-12-05T00:00:00Z"), document.realTime(start, LocalDate.of(2026, 12, 5),
                ZoneOffset.UTC));
        assertEquals(Instant.parse("2016-12-31T00:00:01Z"), document.realTime(start, LocalDate.of(2016, 12, 31),
                ZoneOffset.UTC), "17 s before the leap second of 2016-12-31");
        assertEquals(Instant.parse("1980-01-06T00:00:18Z"), document.realTime(start, LocalDate.of(1980, 1, 6),
                ZoneOffset.UTC), "GPS time began equal to UTC");
    }
}
