package com.github.auties00.smalt.internal.subtitle;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Covers how a TTML document treats elements that carry a TTML local name in another namespace (TTML 2, 5.3: only
 * the TTML namespaces define the vocabulary): foreign styling, metadata, layout, region, style, set, agent, image and
 * span elements are ignored where they stand; and the time expressions at the edges of their grammar (10.3.1): clock
 * times with negative or missing fields, frames under the clock time base, time with large values, and offsets in
 * every metric.
 */
@DisplayName("TTML namespaces and times")
class TtmlNamespacesTest {
    private static final String NAMESPACES = "xmlns=\"http://www.w3.org/ns/ttml\" "
            + "xmlns:ttp=\"http://www.w3.org/ns/ttml#parameter\" xmlns:tts=\"http://www.w3.org/ns/ttml#styling\" "
            + "xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\" xmlns:x=\"urn:example:other\"";

    private static TtmlDocument parse(String document) throws MediaException.Malformed, MediaException.LimitExceeded {
        return TtmlDocument.parse(document.getBytes(StandardCharsets.UTF_8), MediaLimits.DEFAULT);
    }

    private static List<String> timeline(TtmlDocument document) {
        var result = new ArrayList<String>();
        for (var cue : document.cues()) {
            result.add(cue.startMicros() + "-" + cue.endMicros() + ":" + cue.text().plain());
        }
        return result;
    }

    @Test
    @DisplayName("ignores foreign elements with TTML names in the head, regions and paragraphs")
    void foreign() throws Exception {
        var document = parse("<tt " + NAMESPACES + "><head>"
                + "<x:styling><x:style xml:id=\"s\" tts:color=\"#ff0000\"/></x:styling>"
                + "<styling><x:style xml:id=\"s\" tts:color=\"#00ff00\"/><style xml:id=\"t\" tts:color=\"#0000ff\"/>"
                + "</styling>"
                + "<x:metadata><ttm:title>Foreign</ttm:title></x:metadata>"
                + "<metadata><ttm:desc>Kept</ttm:desc></metadata>"
                + "<x:copyright>Foreign</x:copyright>"
                + "<x:layout><region xml:id=\"r\"/></x:layout>"
                + "<layout><x:region xml:id=\"q\"/><region xml:id=\"r\" tts:origin=\"0% 0%\" tts:extent=\"100% 100%\">"
                + "<x:style tts:color=\"#ff0000\"/><x:set tts:color=\"#ff0000\"/></region></layout>"
                + "<x:agent xml:id=\"a\"><ttm:name>Foreign</ttm:name></x:agent>"
                + "<ttm:agent xml:id=\"b\"><x:name>Foreign</x:name></ttm:agent>"
                + "</head><body><div><p begin=\"0s\" end=\"1s\" region=\"r\" style=\"s t\" ttm:agent=\"b\">a"
                + "<x:span>b</x:span><x:set tts:color=\"#ff0000\"/></p>"
                + "<p begin=\"1s\" end=\"2s\" region=\"q\">hidden</p></div><x:body><p>no</p></x:body></body></tt>");
        assertEquals(List.of("0-1000000:a"), timeline(document));
        assertEquals(Map.of("desc", "Kept"), document.metadata());
        var run = document.cues().getFirst().text().runs().getFirst();
        assertEquals(0xFF0000FFL, run.color(), "only the TTML style t applies");
        assertEquals("", document.cues().getFirst().text().voice(), "an agent of foreign names has no name");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {"1:-1:00|-1", "-1:00:00|-1", "1:00|-1", "1:2:3:4:5|-1", "x:00:00|-1",
            "00:00:-1|-1", "00:00:01:-2|-1", "00:00:01:x|-1", "2h|7200000000", "1.5m|90000000", "250ms|250000",
            "30f|1000000", "60t|60000000", "-1s|-1", "5q|-1", "00:00:01:15.1|1503333"})
    @DisplayName("reads clock and offset times, and rejects malformed ones")
    void times(String time, long expected) throws Exception {
        var document = parse("<tt " + NAMESPACES + " ttp:frameRate=\"30\" ttp:subFrameRate=\"10\" ttp:tickRate=\"1\">"
                + "<body><div><p begin=\"" + time + "\" end=\"10000s\">x</p></div></body></tt>");
        if (expected < 0) {
            assertEquals(0, document.cues().size() == 0 ? 0 : document.cues().getFirst().startMicros(),
                    "an invalid begin is no begin");
        } else {
            assertEquals(expected, document.cues().getFirst().startMicros(), 1);
        }
    }

    @Test
    @DisplayName("rejects frames under the clock time base and saturates huge times")
    void clock() throws Exception {
        for (var begin : new String[]{"00:00:01:05", "5f"}) {
            var clock = parse("<tt " + NAMESPACES + " ttp:timeBase=\"clock\"><body><div><p begin=\"" + begin
                    + "\" end=\"00:00:03\">a</p></div></body></tt>");
            assertEquals(List.of("0-3000000:a"), timeline(clock), begin + " is no clock time");
        }
        var huge = parse("<tt " + NAMESPACES + "><body><div><p begin=\"0s\" end=\"99999999999999999h\">a</p>"
                + "</div></body></tt>");
        assertEquals(Long.MAX_VALUE / 4, huge.cues().getFirst().endMicros());
    }
}
