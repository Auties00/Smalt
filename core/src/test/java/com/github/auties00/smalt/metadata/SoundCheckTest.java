package com.github.auties00.smalt.metadata;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the Apple Sound Check {@code iTunNORM} value: its ten hexadecimal numbers, the gain and peak of its louder
 * channel, and the value of a ReplayGain gain and peak.
 */
@DisplayName("Sound Check")
class SoundCheckTest {
    @Test
    @DisplayName("parses the ten numbers and writes them back as iTunes does")
    void parse() {
        // a value iTunes wrote: the right channel is the louder, its 1/1000 adjustment 0x0B7F is 2943 thousandths
        var text = " 00000A2C 00000B7F 000019F9 00001CBD 00024CA8 00024CA8 00007FFF 00007F37 00024CA8 00024CA8";
        var check = SoundCheck.parse(text).orElseThrow();
        assertEquals(0x0A2C, check.value(0));
        assertEquals(0x00024CA8, check.value(9));
        assertEquals(-10 * Math.log10(2943 / 1000.0), check.gainDb(), 1e-12);
        assertEquals(0x7FFF / 32768.0, check.peak(), 1e-12);
        assertEquals(text, check.toString());
        assertEquals(check, SoundCheck.parse("a2c b7f 19f9 1cbd 24ca8 24ca8 7fff 7f37 24ca8 24ca8").orElseThrow());
        assertEquals(check.hashCode(), SoundCheck.parse(text.strip()).orElseThrow().hashCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "000003E8", " 000003E8 000003E8 00000000 00000000 00000000 00000000 00000000 00000000"
            + " 00000000", " 1000003E8 000003E8 00000000 00000000 00000000 00000000 00000000 00000000 00000000 00000000",
            " 0000Z3E8 000003E8 00000000 00000000 00000000 00000000 00000000 00000000 00000000 00000000"})
    @DisplayName("rejects text that is not ten hexadecimal numbers of up to eight digits")
    void malformed(String text) {
        assertTrue(SoundCheck.parse(text).isEmpty());
    }

    @ParameterizedTest(name = "{0} dB, peak {1}")
    @CsvSource({"0, 1, 000003E8, 000009C4, 00008000", "-6.5, 0.5, 00001173, 00002B9F, 00004000",
            "10, 0, 00000064, 000000FA, 00000000", "-100, 2, FFFFFFFF, FFFFFFFF, 00010000",
            "100, 1, 00000001, 00000001, 00008000"})
    @DisplayName("encodes a ReplayGain gain and peak, clamped to 32 bits")
    void ofReplayGain(double gain, double peak, String adjustment, String wide, String amplitude) {
        var check = SoundCheck.ofReplayGain(gain, peak);
        assertEquals(" " + adjustment + " " + adjustment + " " + wide + " " + wide + " 00000000 00000000 " + amplitude
                + " " + amplitude + " 00000000 00000000", check.toString());
        if (Math.abs(gain) <= 10) {
            assertEquals(gain, check.gainDb(), 0.001);
            assertEquals(peak, check.peak(), 1 / 32768.0);
        }
    }

    @Test
    @DisplayName("refuses a gain or peak that is not finite, and a negative peak")
    void invalid() {
        assertThrows(IllegalArgumentException.class, () -> SoundCheck.ofReplayGain(Double.NaN, 1));
        assertThrows(IllegalArgumentException.class, () -> SoundCheck.ofReplayGain(0, Double.POSITIVE_INFINITY));
        assertThrows(IllegalArgumentException.class, () -> SoundCheck.ofReplayGain(0, -0.1));
    }

    @Test
    @DisplayName("reads the iTunNORM entry of a set of tags")
    void ofTags() {
        var tags = MediaTags.builder().set(SoundCheck.KEY, SoundCheck.ofReplayGain(-3, 0.75).toString()).build();
        assertEquals(SoundCheck.ofReplayGain(-3, 0.75), SoundCheck.of(tags).orElseThrow());
        assertTrue(SoundCheck.of(MediaTags.builder().set(SoundCheck.KEY, "loud").build()).isEmpty());
        assertTrue(SoundCheck.of(MediaTags.empty()).isEmpty());
    }
}
