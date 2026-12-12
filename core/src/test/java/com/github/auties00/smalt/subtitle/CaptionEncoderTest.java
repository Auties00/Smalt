package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Encodes cues with {@link CaptionEncoder} and reads them back with {@link SubtitleDecoder}, whose CEA-608 and
 * CEA-708 decoding the decoder and differential tests check against ffmpeg and caption-inspector: the text, its
 * styles and placement, and the timing of every style, channel and service. The structure of the {@code cc_data}
 * of each frame is checked against ATSC A/53 Part 4 and CEA-708-E: {@code cc_count} constructs a frame for the frame
 * rate, the CEA-608 constructs of both fields first at the line 21 rate, DTVCC packets that start with a
 * {@code cc_type} 3 construct and carry the sequence number of the one before plus one.
 *
 * <p>Tolerance: a cue starts and ends within one frame of the cue encoded (a 29.97 Hz frame, 33,367 us), as the
 * encoder places each command on the frame nearest its time; a roll-up or paint-on cue, which shows a character at
 * a time, starts within the frames its data takes.
 */
@DisplayName("closed caption encoding")
class CaptionEncoderTest {
    static final Rational NTSC = new Rational(30000, 1001);
    static final long FRAME = 33_367;

    record Decoded(long start, long end, String text) {
    }

    static List<Packet> encode(CaptionEncoder encoder, List<SubtitleCue> cues) {
        var packets = new ArrayList<Packet>();
        for (var cue : cues) {
            packets.addAll(encoder.encode(cue, SubtitleMarkup.SUBRIP));
        }
        packets.addAll(encoder.flush());
        return packets;
    }

    static List<SubtitleCue> decode(DataTrack track, CaptionService service, List<Packet> packets)
            throws MediaException {
        var decoder = new SubtitleDecoder(track, service);
        var cues = new ArrayList<SubtitleCue>();
        for (var packet : packets) {
            cues.addAll(decoder.decodeAll(packet));
        }
        cues.addAll(decoder.flush());
        return cues;
    }

    static void assertCues(List<SubtitleCue> expected, List<SubtitleCue> actual, long startSlack) {
        assertEquals(expected.stream().map(SubtitleCue::text).toList(), actual.stream().map(SubtitleCue::text)
                .toList());
        for (var index = 0; index < expected.size(); index++) {
            var want = expected.get(index);
            var got = actual.get(index);
            assertTrue(Math.abs(got.startMicros() - want.startMicros()) <= startSlack,
                    "cue " + index + " starts at " + got.startMicros() + ", not " + want.startMicros());
            assertTrue(Math.abs(got.endMicros() - want.endMicros()) <= FRAME,
                    "cue " + index + " ends at " + got.endMicros() + ", not " + want.endMicros());
        }
    }

    static List<SubtitleCue> cues() {
        return List.of(SubtitleCue.of(1_000_000, 3_000_000, "Hello pop-on"),
                SubtitleCue.of(3_000_000, 5_500_000, "<i>Italic words</i> and plain\nsecond row"),
                SubtitleCue.of(7_000_000, 9_000_000, "{\\an8}<font color=\"#ff0000\">Red</font> <u>under</u>"),
                SubtitleCue.of(9_500_000, 11_000_000, "Café über ♪ © ½ — 'quote'"));
    }

    /**
     * The cues as the decoder writes them back: a space takes the format of the character before it (the mid-row
     * code that changes the format takes the place of the space), and the ASCII apostrophe is the basic set's
     * apostrophe, U+2019.
     */
    static List<SubtitleCue> expected608() {
        var texts = List.of("Hello pop-on", "<i>Italic words </i>and plain\nsecond row",
                "{\\an8}<font color=\"#ff0000\">Red </font><u>under</u>",
                "Café über ♪ © ½ — ’quote’");
        var cues = cues();
        return IntStream.range(0, cues.size()).mapToObj(index -> cues.get(index).withText(texts.get(index)))
                .toList();
    }

    @Nested
    @DisplayName("CEA-608")
    class Line21 {
        @ParameterizedTest(name = "CC{0}")
        @ValueSource(ints = {1, 2, 3, 4})
        @DisplayName("pop-on captions read back with their text, styles, placement and times")
        void popOn(int channel) throws MediaException {
            var track = CaptionEncoder.track(Codec.CEA_608, 1, NTSC);
            var encoder = CaptionEncoder.builder(track, NTSC).services(List.of(CaptionService.cea608(channel)))
                    .build();
            var actual = decode(track, CaptionService.cea608(channel), encode(encoder, cues()));
            assertCues(expected608(), actual, FRAME);
        }

        @Test
        @DisplayName("roll-up captions read back a line at a time, each line committed by the next carriage return")
        void rollUp() throws MediaException {
            var track = CaptionEncoder.track(Codec.CEA_608, 1, NTSC);
            var encoder = CaptionEncoder.builder(track, NTSC).style(CaptionEncoder.Style.ROLL_UP).rollUpRows(2)
                    .build();
            var cues = List.of(SubtitleCue.of(1_000_000, 3_000_000, "First line"),
                    SubtitleCue.of(3_000_000, 5_000_000, "Second line"),
                    SubtitleCue.of(8_000_000, 10_000_000, "After a gap"));
            var actual = decode(track, CaptionService.cea608(1), encode(encoder, cues));
            assertEquals(List.of("First line", "First line\nSecond line", "After a gap"),
                    actual.stream().map(SubtitleCue::text).toList());
            // each line shows a character at a time over the frames of its pairs, from its start
            for (var index = 0; index < cues.size(); index++) {
                var got = actual.get(index);
                assertTrue(got.startMicros() >= cues.get(index).startMicros() - FRAME
                        && got.startMicros() <= cues.get(index).startMicros() + 4 * FRAME, got.toString());
                assertTrue(Math.abs(got.endMicros() - cues.get(index).endMicros()) <= FRAME, got.toString());
            }
        }

        @Test
        @DisplayName("paint-on captions erase the screen and paint each caption")
        void paintOn() throws MediaException {
            var track = CaptionEncoder.track(Codec.CEA_608, 1, NTSC);
            var encoder = CaptionEncoder.builder(track, NTSC).style(CaptionEncoder.Style.PAINT_ON).build();
            var cues = List.of(SubtitleCue.of(1_000_000, 3_000_000, "Paint one"),
                    SubtitleCue.of(3_000_000, 5_000_000, "Paint two\nrows"));
            var actual = decode(track, CaptionService.cea608(1), encode(encoder, cues));
            assertEquals(List.of("Paint one", "Paint two\nrows"), actual.stream().map(SubtitleCue::text).toList());
            assertTrue(Math.abs(actual.get(1).endMicros() - 5_000_000) <= FRAME);
        }

        @Test
        @DisplayName("wraps a long line at spaces to 32 columns")
        void wrap() throws MediaException {
            var track = CaptionEncoder.track(Codec.CEA_608, 1, NTSC);
            var encoder = CaptionEncoder.builder(track, NTSC).build();
            var text = "This caption is far too long to fit on one row of thirty-two columns";
            var actual = decode(track, CaptionService.cea608(1),
                    encode(encoder, List.of(SubtitleCue.of(2_000_000, 6_000_000, text))));
            assertEquals(1, actual.size());
            var rows = actual.getFirst().text().split("\n");
            assertEquals(3, rows.length, actual.toString());
            for (var row : rows) {
                assertTrue(row.length() <= 32, row);
            }
            assertEquals(text, String.join(" ", rows));
        }

        @Test
        @DisplayName("carries a caption channel and a text channel of the same field side by side")
        void textChannel() throws MediaException {
            var track = CaptionEncoder.track(Codec.CEA_608, 1, NTSC);
            var encoder = CaptionEncoder.builder(track, NTSC).services(List.of(CaptionService.cea608(1),
                    CaptionService.cea608Text(1), CaptionService.cea608(3), CaptionService.cea608Text(4))).build();
            var cues = List.of(SubtitleCue.of(1_000_000, 4_000_000, "Shared caption"),
                    SubtitleCue.of(4_000_000, 6_000_000, "Next caption"));
            var packets = encode(encoder, cues);
            assertCues(cues, decode(track, CaptionService.cea608(1), packets), FRAME);
            assertCues(cues, decode(track, CaptionService.cea608(3), packets), FRAME);
            for (var text : List.of(CaptionService.cea608Text(1), CaptionService.cea608Text(4))) {
                var actual = decode(track, text, packets);
                // the text box keeps its lines until the erase after the last cue restarts it
                assertEquals(List.of("{\\an8}Shared caption", "{\\an8}Shared caption\nNext caption"),
                        actual.stream().map(SubtitleCue::text).toList(), text.toString());
            }
        }

        @Test
        @DisplayName("sends one pair per field and frame at 29.97 Hz, one or two at 23.976 Hz, one every other "
                + "frame at 59.94 Hz")
        void rates() throws MediaException {
            for (var rate : List.of(NTSC, new Rational(24000, 1001), new Rational(60000, 1001), new Rational(25, 1))) {
                var track = CaptionEncoder.track(Codec.CEA_608, 1, rate);
                var packets = encode(CaptionEncoder.builder(track, rate).build(),
                        List.of(SubtitleCue.of(500_000, 2_000_000, "Rate")));
                var pairs = 0;
                for (var packet : packets) {
                    assertEquals(0, packet.data().length % 6, rate.toString());
                    pairs += packet.data().length / 6;
                }
                var seconds = packets.size() * rate.invert().toDouble();
                var perSecond = rate.equals(new Rational(25, 1)) ? 25.0 : rate.denominator() == 1001 ? 29.97 : 30;
                assertEquals(perSecond * seconds, pairs, 1.0, rate.toString());
                assertEquals("Rate", decode(track, CaptionService.cea608(1), packets).getFirst().text());
            }
        }
    }

    @Nested
    @DisplayName("CEA-708")
    class Digital {
        @ParameterizedTest(name = "{0}")
        @EnumSource(CaptionEncoder.Style.class)
        @DisplayName("captions of two services and CC1 read back from the same frames")
        void services(CaptionEncoder.Style style) throws MediaException {
            var track = CaptionEncoder.track(Codec.CEA_708, 1, NTSC);
            var encoder = CaptionEncoder.builder(track, NTSC).style(style).services(List.of(
                    CaptionService.cea608(1), CaptionService.cea708(1), CaptionService.cea708(9))).build();
            var cues = List.of(SubtitleCue.of(1_000_000, 3_000_000, "Digital one"),
                    SubtitleCue.of(5_000_000, 7_000_000, "Digital two"));
            var packets = encode(encoder, cues);
            var slack = style == CaptionEncoder.Style.POP_ON ? FRAME : 8 * FRAME;
            for (var service : List.of(CaptionService.cea708(1), CaptionService.cea708(9), CaptionService.cea608(1))) {
                var actual = decode(track, service, packets);
                assertEquals(cues.stream().map(SubtitleCue::text).toList(), actual.stream()
                        .map(cue -> Subtitles.plainText(cue.text(), SubtitleMarkup.SUBRIP)).toList(), service.toString());
                for (var index = 0; index < cues.size(); index++) {
                    assertTrue(Math.abs(actual.get(index).startMicros() - cues.get(index).startMicros()) <= slack,
                            service + " " + actual.get(index));
                    assertTrue(Math.abs(actual.get(index).endMicros() - cues.get(index).endMicros()) <= FRAME,
                            service + " " + actual.get(index));
                }
            }
        }

        @Test
        @DisplayName("keeps the styles, colors, characters and alignment of pop-on captions")
        void styles() throws MediaException {
            var track = CaptionEncoder.track(Codec.CEA_708, 1, NTSC);
            var encoder = CaptionEncoder.builder(track, NTSC).services(List.of(CaptionService.cea708(2))).build();
            var cues = List.of(
                    SubtitleCue.of(1_000_000, 3_000_000, "{\\an8}<i>Top</i> <font color=\"#00ff00\">green</font>"),
                    SubtitleCue.of(3_000_000, 5_000_000, "<u>Café</u> ♪ ™ Łódź €"));
            var actual = decode(track, CaptionService.cea708(2), encode(encoder, cues));
            assertEquals(2, actual.size(), actual.toString());
            // a space takes the format of the character before it
            assertEquals("{\\an8}<i>Top </i><font color=\"#00ff00\">green</font>", actual.get(0).text());
            assertEquals("<u>Café </u>♪ ™ Łódź €", actual.get(1).text());
            assertTrue(Math.abs(actual.get(1).endMicros() - 5_000_000) <= FRAME);
        }

        @ParameterizedTest(name = "{0} Hz")
        @ValueSource(strings = {"30000/1001", "24000/1001", "60000/1001", "25/1", "50/1", "24/1"})
        @DisplayName("fills each frame with cc_count constructs: CEA-608 first, then DTVCC packets in sequence")
        void constructs(String rateText) throws MediaException {
            var parts = rateText.split("/");
            var rate = new Rational(Long.parseLong(parts[0]), Long.parseLong(parts[1]));
            var track = CaptionEncoder.track(Codec.CEA_708, 1, rate);
            var encoder = CaptionEncoder.builder(track, rate).build();
            var packets = encode(encoder, cues());
            var ccCount = (int) (600 * rate.denominator() / rate.numerator());
            var sequence = -1;
            var remaining = 0;
            for (var packet : packets) {
                var data = packet.data();
                assertEquals(ccCount * 3, data.length, "constructs of frame " + packet.pts());
                var dtvcc = false;
                for (var index = 0; index < data.length; index += 3) {
                    var header = data[index] & 0xFF;
                    assertEquals(0xF8, header & 0xF8, "marker bits");
                    var type = header & 3;
                    if (type <= 1) {
                        assertTrue(!dtvcc, "CEA-608 constructs come first");
                        assertEquals(4, header & 4, "CEA-608 constructs are valid");
                        assertEquals(1, Integer.bitCount(data[index + 1] & 0xFF) % 2, "odd parity");
                        assertEquals(1, Integer.bitCount(data[index + 2] & 0xFF) % 2, "odd parity");
                        continue;
                    }
                    dtvcc = true;
                    if ((header & 4) == 0) {
                        assertEquals(0, remaining, "padding inside a packet");
                        continue;
                    }
                    if (type == 3) {
                        assertEquals(0, remaining, "a packet starts before the last one ends");
                        var code = data[index + 1] & 0x3F;
                        var next = (data[index + 1] & 0xFF) >> 6;
                        if (sequence >= 0) {
                            assertEquals((sequence + 1) & 3, next, "sequence number");
                        }
                        sequence = next;
                        remaining = (code == 0 ? 128 : code * 2) / 2 - 1;
                    } else {
                        assertTrue(remaining > 0, "packet data outside a packet");
                        remaining--;
                    }
                }
                assertEquals(0, remaining, "a packet spans frames");
            }
            var actual = decode(track, CaptionService.cea708(1), packets);
            assertEquals(cues().stream().map(cue -> Subtitles.plainText(cue.text(), SubtitleMarkup.SUBRIP)).toList(),
                    actual.stream().map(cue -> Subtitles.plainText(cue.text(), SubtitleMarkup.SUBRIP)).toList());
            var frame = 1_000_000.0 * rate.denominator() / rate.numerator();
            for (var index = 0; index < actual.size(); index++) {
                assertEquals(cues().get(index).startMicros(), actual.get(index).startMicros(), frame);
                assertEquals(cues().get(index).endMicros(), actual.get(index).endMicros(), frame);
            }
        }
    }

    @Nested
    @DisplayName("extended data services")
    class ExtendedData {
        @Test
        @DisplayName("sends XDS packets in field 2 next to CC3 captions, both read back")
        void xds() throws MediaException {
            var track = CaptionEncoder.track(Codec.CEA_708, 1, NTSC);
            var encoder = CaptionEncoder.builder(track, NTSC).services(List.of(CaptionService.cea608(3))).build();
            var sent = List.of(XdsPacket.programName("Night of the Living Dead"),
                    XdsPacket.contentAdvisory(XdsPacket.Category.CURRENT,
                            new XdsPacket.ContentAdvisory(XdsPacket.RatingSystem.US_TV, 5, false, true, false, true)),
                    XdsPacket.networkName("PUBLIC"),
                    XdsPacket.timeOfDay(java.time.Instant.parse("2026-12-04T18:30:00Z")));
            var packets = new ArrayList<Packet>();
            for (var index = 0; index < sent.size(); index++) {
                packets.addAll(encoder.encode(sent.get(index), 500_000L * index));
            }
            packets.addAll(encode(encoder, cues()));
            var decoder = new XdsDecoder();
            var received = new ArrayList<XdsPacket>();
            for (var packet : packets) {
                received.addAll(decoder.decode(packet.data()));
            }
            assertEquals(sent, received);
            assertEquals("TV-14-LV", received.get(1).contentAdvisory().orElseThrow().toString());
            assertEquals(java.time.Instant.parse("2026-12-04T18:30:00Z"), received.get(3).timeOfDay().orElseThrow());
            assertEquals(java.time.DayOfWeek.FRIDAY, received.get(3).dayOfWeek().orElseThrow());
            assertCues(expected608(), decode(track, CaptionService.cea608(3), packets), FRAME);
        }
    }

    @Test
    @DisplayName("rejects cues out of order, other codecs and services the track cannot carry")
    void contracts() {
        var track = CaptionEncoder.track(Codec.CEA_608, 1, NTSC);
        assertThrows(IllegalArgumentException.class, () -> CaptionEncoder.builder(track, NTSC)
                .services(List.of(CaptionService.cea708(1))));
        assertThrows(IllegalArgumentException.class, () -> CaptionEncoder.builder(track, NTSC)
                .services(List.of(CaptionService.cea608(1), CaptionService.cea608(1))));
        assertThrows(IllegalArgumentException.class, () -> CaptionEncoder.track(Codec.SUBRIP, 1, NTSC));
        assertThrows(IllegalArgumentException.class, () -> CaptionEncoder.builder(track, new Rational(240, 1)));
        var encoder = CaptionEncoder.builder(track, NTSC).build();
        encoder.encode(SubtitleCue.of(2_000_000, 3_000_000, "late"), SubtitleMarkup.SUBRIP);
        assertThrows(IllegalArgumentException.class,
                () -> encoder.encode(SubtitleCue.of(1_000_000, 3_000_000, "early"), SubtitleMarkup.SUBRIP));
        encoder.flush();
        assertThrows(IllegalStateException.class, encoder::flush);
        assertArrayEquals(new byte[0], XdsPacket.programName("").data());
    }
}
