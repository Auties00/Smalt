package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the value types of the subtitle API: the fields of extended data services packets (CEA-608-E section 9 and
 * the rating systems of EIA-744) read from packets of every class, built by the factories and rejected when out of
 * range; the equality of bitmap cues by their pixels; the equality of styles by font identity; the equality of reader
 * options setting by setting; and the ranges of caption services.
 */
@DisplayName("subtitle value types")
class SubtitleValuesTest {
    static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    @Nested
    @DisplayName("XDS packets")
    class Xds {
        @Test
        @DisplayName("reads text only from the text types of each class")
        void text() {
            assertEquals(Optional.of("Show"), new XdsPacket(XdsPacket.Category.FUTURE, XdsPacket.PROGRAM_NAME,
                    ascii("Show  ")).text());
            assertEquals(Optional.of("row"), new XdsPacket(XdsPacket.Category.CURRENT, 0x17, ascii("row")).text());
            assertEquals(Optional.of("row"), new XdsPacket(XdsPacket.Category.CURRENT, 0x10, ascii("row")).text());
            assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.CURRENT, 0x18, ascii("row")).text());
            assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.CURRENT, XdsPacket.PROGRAM_TYPE,
                    ascii("row")).text());
            assertEquals(Optional.of("WXYZ"), new XdsPacket(XdsPacket.Category.CHANNEL, XdsPacket.CALL_LETTERS,
                    ascii("WXYZ")).text());
            assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.CHANNEL, 0x03, ascii("x")).text());
            assertEquals(Optional.of("TOR"), new XdsPacket(XdsPacket.Category.PUBLIC_SERVICE,
                    XdsPacket.WEATHER_CODE, ascii("TOR")).text());
            assertEquals(Optional.of("Storm"), new XdsPacket(XdsPacket.Category.PUBLIC_SERVICE,
                    XdsPacket.WEATHER_MESSAGE, ascii("Storm")).text());
            assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.PUBLIC_SERVICE, 0x03, ascii("x")).text());
            assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.PRIVATE_DATA, 0x01, ascii("x")).text());
            assertEquals("XdsPacket[CHANNEL 0x2 \"WXYZ\"]", new XdsPacket(XdsPacket.Category.CHANNEL,
                    XdsPacket.CALL_LETTERS, ascii("WXYZ")).toString());
            assertEquals("XdsPacket[RESERVED 0x1 4142]", new XdsPacket(XdsPacket.Category.RESERVED, 0x01,
                    ascii("AB")).toString());
        }

        @Test
        @DisplayName("names the class of every start and continue code and rejects the others")
        void categories() {
            assertEquals(XdsPacket.Category.CURRENT, XdsPacket.Category.of(0x02));
            assertEquals(XdsPacket.Category.PRIVATE_DATA, XdsPacket.Category.of(0x0E));
            assertThrows(IllegalArgumentException.class, () -> XdsPacket.Category.of(0));
            assertThrows(IllegalArgumentException.class, () -> XdsPacket.Category.of(0x0F));
        }

        @Test
        @DisplayName("rejects types, lengths and characters out of range")
        void validation() {
            assertThrows(IllegalArgumentException.class, () -> new XdsPacket(XdsPacket.Category.CURRENT, 0,
                    new byte[0]));
            assertThrows(IllegalArgumentException.class, () -> new XdsPacket(XdsPacket.Category.CURRENT, 0x80,
                    new byte[0]));
            assertThrows(IllegalArgumentException.class, () -> new XdsPacket(XdsPacket.Category.CURRENT, 1,
                    new byte[XdsPacket.MAX_DATA + 1]));
            assertThrows(IllegalArgumentException.class, () -> new XdsPacket(XdsPacket.Category.CURRENT, 1,
                    new byte[]{0x41, 0x1F}));
            assertThrows(IllegalArgumentException.class, () -> XdsPacket.programName("caf\u00E9\u4E2D"));
            assertEquals(32, XdsPacket.networkName("N".repeat(32)).data().length);
        }

        @Test
        @DisplayName("writes and reads back the content advisories of every rating system")
        void advisories() {
            var usTv = new XdsPacket.ContentAdvisory(XdsPacket.RatingSystem.US_TV, 5, true, true, true, true);
            var packet = XdsPacket.contentAdvisory(XdsPacket.Category.FUTURE, usTv);
            assertEquals(Optional.of(usTv), packet.contentAdvisory());
            assertEquals("TV-14-DLSV", usTv.toString());
            var y7 = new XdsPacket.ContentAdvisory(XdsPacket.RatingSystem.US_TV, 2, false, false, false, true);
            assertEquals("TV-Y7-FV", y7.toString());
            assertEquals(Optional.of(y7), XdsPacket.contentAdvisory(XdsPacket.Category.CURRENT, y7).contentAdvisory());
            for (var system : List.of(XdsPacket.RatingSystem.MPA, XdsPacket.RatingSystem.CANADIAN_ENGLISH,
                    XdsPacket.RatingSystem.CANADIAN_FRENCH)) {
                var advisory = new XdsPacket.ContentAdvisory(system, 3, false, false, false, false);
                assertEquals(Optional.of(advisory), XdsPacket.contentAdvisory(XdsPacket.Category.CURRENT, advisory)
                        .contentAdvisory(), system.name());
            }
            assertEquals("PG-13", new XdsPacket.ContentAdvisory(XdsPacket.RatingSystem.MPA, 3, false, false, false,
                    false).toString());
            assertEquals("13 ans +", new XdsPacket.ContentAdvisory(XdsPacket.RatingSystem.CANADIAN_FRENCH, 3, false,
                    false, false, false).rating());
            // system 2 is the MPA system again, system 3 with both region bits is reserved
            assertEquals(Optional.of(new XdsPacket.ContentAdvisory(XdsPacket.RatingSystem.MPA, 4, false, false, false,
                    false)), new XdsPacket(XdsPacket.Category.CURRENT, XdsPacket.CONTENT_ADVISORY,
                    new byte[]{0x40 | 2 << 3 | 4, 0x40}).contentAdvisory());
            assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.CURRENT, XdsPacket.CONTENT_ADVISORY,
                    new byte[]{0x40 | 3 << 3 | 0x20, 0x40 | 0x08}).contentAdvisory());
            assertEquals(Optional.of(new XdsPacket.ContentAdvisory(XdsPacket.RatingSystem.CANADIAN_ENGLISH, 1,
                    false, false, false, false)), new XdsPacket(XdsPacket.Category.CURRENT, XdsPacket.CONTENT_ADVISORY,
                    new byte[]{0x40 | 3 << 3, 0x40 | 1}).contentAdvisory());
            assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.CHANNEL, XdsPacket.CONTENT_ADVISORY,
                    new byte[]{0x48, 0x40}).contentAdvisory());
            assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.CURRENT, XdsPacket.PROGRAM_NAME,
                    new byte[]{0x48, 0x40}).contentAdvisory());
            assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.CURRENT, XdsPacket.CONTENT_ADVISORY,
                    new byte[]{0x48}).contentAdvisory());
            assertTrue(packet.toString().contains("TV-14-DLSV"), packet.toString());
        }

        @Test
        @DisplayName("rejects advisory levels out of range and content flags outside U.S. TV")
        void advisoryValidation() {
            assertThrows(IllegalArgumentException.class, () -> new XdsPacket.ContentAdvisory(
                    XdsPacket.RatingSystem.MPA, -1, false, false, false, false));
            assertThrows(IllegalArgumentException.class, () -> new XdsPacket.ContentAdvisory(
                    XdsPacket.RatingSystem.MPA, 8, false, false, false, false));
            for (var flag = 0; flag < 4; flag++) {
                var index = flag;
                assertThrows(IllegalArgumentException.class, () -> new XdsPacket.ContentAdvisory(
                        XdsPacket.RatingSystem.CANADIAN_ENGLISH, 1, index == 0, index == 1, index == 2, index == 3));
            }
        }

        @Test
        @DisplayName("reads the program length and the elapsed time with and without seconds")
        void lengths() {
            var full = new XdsPacket(XdsPacket.Category.FUTURE, XdsPacket.PROGRAM_LENGTH,
                    new byte[]{0x40 | 30, 0x40 | 1, 0x40 | 10, 0x40, 0x40 | 15});
            assertEquals(Optional.of(Duration.ofMinutes(90)), full.programLength());
            assertEquals(Optional.of(Duration.ofSeconds(615)), full.elapsedTime());
            var noSeconds = new XdsPacket(XdsPacket.Category.CURRENT, XdsPacket.PROGRAM_LENGTH,
                    new byte[]{0x40 | 30, 0x40 | 1, 0x40 | 10, 0x40});
            assertEquals(Optional.of(Duration.ofMinutes(10)), noSeconds.elapsedTime());
            var lengthOnly = new XdsPacket(XdsPacket.Category.CURRENT, XdsPacket.PROGRAM_LENGTH,
                    new byte[]{0x40 | 30, 0x40 | 1});
            assertEquals(Optional.empty(), lengthOnly.elapsedTime());
            assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.CURRENT, XdsPacket.PROGRAM_LENGTH,
                    new byte[]{0x40}).programLength());
            assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.CHANNEL, XdsPacket.PROGRAM_LENGTH,
                    new byte[]{0x40, 0x40, 0x40, 0x40}).programLength());
            assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.CHANNEL, XdsPacket.PROGRAM_LENGTH,
                    new byte[]{0x40, 0x40, 0x40, 0x40}).elapsedTime());
            assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.CURRENT, XdsPacket.PROGRAM_NAME,
                    new byte[]{0x40, 0x40, 0x40, 0x40}).programLength());
            assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.FUTURE, XdsPacket.PROGRAM_NAME,
                    new byte[]{0x40, 0x40, 0x40, 0x40}).elapsedTime());
        }

        @Test
        @DisplayName("writes the time of day of 1990 to 2053 and reads back valid dates only")
        void timeOfDay() {
            var time = Instant.parse("2024-02-29T23:59:00Z");
            var packet = XdsPacket.timeOfDay(time);
            assertEquals(Optional.of(time), packet.timeOfDay());
            assertEquals(Optional.of(DayOfWeek.THURSDAY), packet.dayOfWeek());
            assertEquals(Optional.of(DayOfWeek.SUNDAY), XdsPacket.timeOfDay(Instant.parse("2024-03-03T00:00:00Z"))
                    .dayOfWeek());
            assertTrue(packet.toString().contains("2024-02-29T23:59:00Z"), packet.toString());
            assertThrows(IllegalArgumentException.class, () -> XdsPacket.timeOfDay(Instant.parse(
                    "1989-12-31T23:59:00Z")));
            assertThrows(IllegalArgumentException.class, () -> XdsPacket.timeOfDay(Instant.parse(
                    "2054-01-01T00:00:00Z")));
            // minute 60, hour 24, month 0 and 13, and February 30 are impossible
            for (var data : List.of(new byte[]{0x40 | 60, 0x40, 0x41, 0x61, 0x41, 0x40},
                    new byte[]{0x40, 0x40 | 24, 0x41, 0x61, 0x41, 0x40},
                    new byte[]{0x40, 0x40, 0x41, 0x60, 0x41, 0x40},
                    new byte[]{0x40, 0x40, 0x41, 0x6D, 0x41, 0x40},
                    new byte[]{0x40, 0x40, 0x40, 0x61, 0x41, 0x40},
                    new byte[]{0x40, 0x40, 0x40 | 30, 0x62, 0x41, 0x40})) {
                assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.MISCELLANEOUS,
                        XdsPacket.TIME_OF_DAY, data).timeOfDay());
            }
            var dayless = new XdsPacket(XdsPacket.Category.MISCELLANEOUS, XdsPacket.TIME_OF_DAY,
                    new byte[]{0x40, 0x40, 0x41, 0x61, 0x40});
            assertEquals(Optional.empty(), dayless.dayOfWeek());
            assertEquals(Optional.empty(), dayless.timeOfDay());
            assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.MISCELLANEOUS, XdsPacket.TIME_OF_DAY,
                    new byte[]{0x40, 0x40, 0x41, 0x61}).dayOfWeek());
            assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.CURRENT, XdsPacket.TIME_OF_DAY,
                    packet.data()).timeOfDay());
            assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.CURRENT, XdsPacket.TIME_OF_DAY,
                    packet.data()).dayOfWeek());
            assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.MISCELLANEOUS, 0x02,
                    packet.data()).timeOfDay());
            assertEquals(Optional.empty(), new XdsPacket(XdsPacket.Category.MISCELLANEOUS, 0x02,
                    packet.data()).dayOfWeek());
        }

        @Test
        @DisplayName("compares packets by class, type and data")
        void equality() {
            var packet = XdsPacket.programName("ABC");
            assertEquals(packet, new XdsPacket(XdsPacket.Category.CURRENT, XdsPacket.PROGRAM_NAME, ascii("ABC")));
            assertEquals(packet.hashCode(), XdsPacket.programName("ABC").hashCode());
            assertNotEquals(packet, XdsPacket.text(XdsPacket.Category.FUTURE, XdsPacket.PROGRAM_NAME, "ABC"));
            assertNotEquals(packet, XdsPacket.text(XdsPacket.Category.CURRENT, 0x10, "ABC"));
            assertNotEquals(packet, XdsPacket.programName("ABD"));
            assertNotEquals(packet, "ABC");
            var data = packet.data();
            data[0] = 'Z';
            assertArrayEquals(ascii("ABC"), packet.data(), "the data is copied");
        }
    }

    @Nested
    @DisplayName("bitmap cues")
    class Bitmaps {
        static RgbaPicture picture(int width, int height, int stride, int argb) {
            var pixels = new byte[stride * height];
            for (var y = 0; y < height; y++) {
                for (var x = 0; x < width; x++) {
                    var at = y * stride + 4 * x;
                    pixels[at] = (byte) (argb >> 16);
                    pixels[at + 1] = (byte) (argb >> 8);
                    pixels[at + 2] = (byte) argb;
                    pixels[at + 3] = (byte) (argb >>> 24);
                }
                for (var at = y * stride + 4 * width; at < (y + 1) * stride; at++) {
                    pixels[at] = (byte) (y + 7);
                }
            }
            return RgbaPicture.of(width, height, stride, pixels, true);
        }

        static BitmapCue cue(long start, long end, int canvas, boolean forced, BitmapRegion... regions) {
            return new BitmapCue(start, end, canvas, canvas, List.of(regions), forced);
        }

        @Test
        @DisplayName("compares cues by times, canvas, flag and the pixels of their regions, not the row padding")
        void equality() {
            var red = new BitmapRegion(2, 3, picture(4, 2, 16, 0xFFFF0000));
            var padded = new BitmapRegion(2, 3, picture(4, 2, 24, 0xFFFF0000));
            var base = cue(0, 10, 32, false, red);
            assertEquals(base, cue(0, 10, 32, false, padded));
            assertEquals(base.hashCode(), cue(0, 10, 32, false, padded).hashCode());
            assertEquals(base, base);
            assertNotEquals(base, cue(1, 10, 32, false, red));
            assertNotEquals(base, cue(0, 11, 32, false, red));
            assertNotEquals(base, new BitmapCue(0, 10, 33, 32, List.of(red), false));
            assertNotEquals(base, new BitmapCue(0, 10, 32, 33, List.of(red), false));
            assertNotEquals(base, cue(0, 10, 32, true, red));
            assertNotEquals(base, cue(0, 10, 32, false, red, red));
            assertNotEquals(base, cue(0, 10, 32, false, new BitmapRegion(3, 3, picture(4, 2, 16, 0xFFFF0000))));
            assertNotEquals(base, cue(0, 10, 32, false, new BitmapRegion(2, 4, picture(4, 2, 16, 0xFFFF0000))));
            assertNotEquals(base, cue(0, 10, 32, false, new BitmapRegion(2, 3, picture(5, 2, 20, 0xFFFF0000))));
            assertNotEquals(base, cue(0, 10, 32, false, new BitmapRegion(2, 3, picture(4, 3, 16, 0xFFFF0000))));
            assertNotEquals(base, cue(0, 10, 32, false, new BitmapRegion(2, 3, picture(4, 2, 16, 0xFF00FF00))));
            assertNotEquals(base, "cue");
            assertEquals(cue(5, 15, 32, false, red), base.withTiming(5, 15));
            assertEquals(10, base.durationMicros());
        }

        @Test
        @DisplayName("leaves the canvas unchanged under transparent pixels and blends translucent ones")
        void render() {
            var opaque = new BitmapRegion(0, 0, picture(2, 2, 8, 0xFF0000FF));
            var clear = new BitmapRegion(0, 0, picture(2, 2, 8, 0x00FF0000));
            var half = new BitmapRegion(1, 1, picture(4, 4, 16, 0x80FF0000));
            var canvas = cue(0, 1, 3, false, opaque, clear, half).render();
            var pixels = canvas.pixels();
            assertArrayEquals(new byte[]{0, 0, (byte) 0xFF, (byte) 0xFF}, java.util.Arrays.copyOfRange(pixels, 0, 4));
            var center = canvas.stride() + 4;
            assertEquals((byte) 0xFF, pixels[center + 3]);
            assertEquals(0x80, pixels[center] & 0xFF, "half red over blue");
            assertEquals(0x7F, pixels[center + 2] & 0xFF);
            var corner = 2 * canvas.stride() + 8;
            assertEquals(0x80, pixels[corner + 3] & 0xFF, "the region is cut at the canvas edge");
        }

        @Test
        @DisplayName("rejects regions before the canvas or without alpha, and cues of no canvas or reversed times")
        void validation() {
            var picture = picture(1, 1, 4, 0xFFFFFFFF);
            assertThrows(IllegalArgumentException.class, () -> new BitmapRegion(-1, 0, picture));
            assertThrows(IllegalArgumentException.class, () -> new BitmapRegion(0, -1, picture));
            assertThrows(IllegalArgumentException.class, () -> new BitmapRegion(0, 0,
                    RgbaPicture.allocate(1, 1, false)));
            var region = new BitmapRegion(0, 0, picture);
            assertThrows(IllegalArgumentException.class, () -> cue(2, 1, 4, false, region));
            assertThrows(IllegalArgumentException.class, () -> new BitmapCue(0, 1, 0, 4, List.of(region), false));
            assertThrows(IllegalArgumentException.class, () -> new BitmapCue(0, 1, 4, -1, List.of(region), false));
            assertThrows(IllegalArgumentException.class, () -> SubtitleCue.of(2, 1, "x"));
        }
    }

    @Nested
    @DisplayName("styles")
    class Styles {
        @Test
        @DisplayName("compare fonts by identity and every other setting by value")
        void equality() throws Exception {
            byte[] data;
            try (var stream = SubtitleValuesTest.class.getResourceAsStream("smalt-test.ttf")) {
                data = stream.readAllBytes();
            }
            var font = SubtitleFont.of(data);
            var other = SubtitleFont.of(data);
            var style = SubtitleStyle.of(font).toBuilder().fallbackFonts(List.of(font, other)).build();
            assertEquals(style, style.toBuilder().build());
            assertEquals(style.hashCode(), style.toBuilder().build().hashCode());
            assertNotEquals(style, style.toBuilder().font(other).build());
            assertNotEquals(style, style.toBuilder().fallbackFonts(List.of(font)).build());
            assertNotEquals(style, style.toBuilder().fallbackFonts(List.of(other, font)).build());
            assertNotEquals(style, style.toBuilder().fallbackFonts(List.of(font, font)).build());
            assertNotEquals(style, style.toBuilder().size(0.5).build());
            assertNotEquals(style, style.toBuilder().color(0xFF123456).build());
            assertNotEquals(style, style.toBuilder().outlineColor(0xFF123456).build());
            assertNotEquals(style, style.toBuilder().outline(0.25).build());
            assertNotEquals(style, style.toBuilder().margins(0.2, style.marginY()).build());
            assertNotEquals(style, style.toBuilder().margins(style.marginX(), 0.2).build());
            assertNotEquals(style, style.toBuilder().lineSpacing(2).build());
            assertNotEquals(style, style.toBuilder().alignment(style.alignment() == 8 ? 2 : 8).build());
            assertNotEquals(style, "style");
            assertTrue(style.toString().contains("fallbackFonts=2"), style.toString());
            assertThrows(IllegalArgumentException.class, () -> style.toBuilder().size(0).build());
            assertThrows(IllegalArgumentException.class, () -> style.toBuilder().size(1.5).build());
            assertThrows(IllegalArgumentException.class, () -> style.toBuilder().size(Double.NaN).build());
            assertEquals(1.0, style.toBuilder().size(1).build().size());
        }
    }

    @Nested
    @DisplayName("reader options")
    class Options {
        @Test
        @DisplayName("compare every setting and keep the track through toBuilder")
        void equality() {
            var options = SubtitleReaderOptions.builder().trackId(3).markup(SubtitleMarkup.ASS)
                    .charset(StandardCharsets.ISO_8859_1).captionService(CaptionService.cea708(2))
                    .embeddedCaptions(true).build();
            assertEquals(options, options.toBuilder().build());
            assertEquals(options.hashCode(), options.toBuilder().build().hashCode());
            assertEquals(3, options.toBuilder().build().trackId().getAsInt());
            assertNotEquals(options, options.toBuilder().trackId(4).build());
            assertNotEquals(options, options.toBuilder().firstTrack().build());
            assertNotEquals(options, options.toBuilder().markup(SubtitleMarkup.WEBVTT).build());
            assertNotEquals(options, options.toBuilder().limits(MediaLimits.builder()
                    .maxEntries(1000).build()).build());
            assertNotEquals(options, options.toBuilder().automaticCharset().build());
            assertNotEquals(options, options.toBuilder().defaultCaptionService().build());
            assertNotEquals(options, options.toBuilder().embeddedCaptions(false).build());
            assertNotEquals(options, options.toBuilder().dataReferences(name -> null).build());
            assertNotEquals(options, "options");
            assertTrue(SubtitleReaderOptions.defaults().toBuilder().build().trackId().isEmpty());
            assertTrue(options.toString().contains("captionService=Optional[708-2]")
                    || options.toString().contains("captionService="), options.toString());
        }
    }

    @Nested
    @DisplayName("caption services")
    class Services {
        @Test
        @DisplayName("accept CC1 to CC4, T1 to T4 and services 1 to 63, and name the codecs that carry them")
        void ranges() {
            assertThrows(IllegalArgumentException.class, () -> CaptionService.cea608(0));
            assertThrows(IllegalArgumentException.class, () -> CaptionService.cea608(5));
            assertThrows(IllegalArgumentException.class, () -> CaptionService.cea608Text(0));
            assertThrows(IllegalArgumentException.class, () -> CaptionService.cea608Text(5));
            assertThrows(IllegalArgumentException.class, () -> CaptionService.cea708(0));
            assertThrows(IllegalArgumentException.class, () -> CaptionService.cea708(64));
            assertEquals("T4", CaptionService.cea608Text(4).toString());
            assertTrue(CaptionService.cea608Text(1).readableFrom(Codec.CEA_708));
            assertTrue(CaptionService.cea608(1).readableFrom(Codec.CEA_608));
            assertFalse(CaptionService.cea608(1).readableFrom(Codec.SUBRIP));
            assertFalse(CaptionService.cea708(63).readableFrom(Codec.CEA_608));
            assertThrows(IllegalArgumentException.class, () -> CaptionService.defaultFor(
                    DataTrack.builder().id(1).codec(Codec.SUBRIP).timeBase(Rational.MILLISECONDS).build()));
            assertEquals(CaptionService.cea608(1), CaptionService.defaultFor(
                    DataTrack.builder().id(1).codec(Codec.CEA_708).timeBase(Rational.MILLISECONDS).build()));
        }
    }
}
