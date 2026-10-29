package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.testkit.subtitle.CaptionScript;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reads extended data services packets built by hand from CEA-608-E section 9: the packet structure (start, type,
 * informational characters, end and checksum), the interruption of a packet by caption data and its continuation,
 * and the fields of the program name, content advisory (the rating systems of EIA-744), length and time in show and
 * time of day packets. The checksums are computed by hand in the comments.
 */
@DisplayName("XDS decoding")
class XdsDecoderTest {
    /**
     * Returns the field 2 constructs of byte pairs, with parity added.
     */
    static byte[] field2(int... bytes) {
        var out = new ByteArrayOutputStream();
        for (var index = 0; index < bytes.length; index += 2) {
            out.write(0xFD);
            out.write(CaptionScript.parity(bytes[index]));
            out.write(CaptionScript.parity(bytes[index + 1]));
        }
        return out.toByteArray();
    }

    @Test
    @DisplayName("reads a program name packet, its checksum the two's complement of the seven-bit sum")
    void programName() {
        // 0x01 + 0x03 + 'A' + 'B' + 'C' + 0x00 + 0x0F = 217; 217 mod 128 = 89; 128 - 89 = 39 = 0x27
        var packets = new XdsDecoder().decode(field2(0x01, 0x03, 'A', 'B', 'C', 0x00, 0x0F, 0x27));
        assertEquals(List.of(new XdsPacket(XdsPacket.Category.CURRENT, XdsPacket.PROGRAM_NAME,
                new byte[]{'A', 'B', 'C'})), packets);
        assertEquals("ABC", packets.getFirst().text().orElseThrow());
        assertEquals(packets.getFirst(), XdsPacket.programName("ABC"));
    }

    @Test
    @DisplayName("drops a packet with a wrong checksum or a byte of bad parity")
    void corrupt() {
        assertEquals(List.of(), new XdsDecoder().decode(field2(0x01, 0x03, 'A', 'B', 'C', 0x00, 0x0F, 0x28)));
        var data = field2(0x01, 0x03, 'A', 'B', 'C', 0x00, 0x0F, 0x27);
        data[4] ^= (byte) 0x80;
        assertEquals(List.of(), new XdsDecoder().decode(data));
    }

    @Test
    @DisplayName("resumes a packet interrupted by caption data with the continue code of its class")
    void interrupted() {
        // network name "NET": 0x05 + 0x01 + 'N' + 'E' + 'T' + 0x00 + 0x0F = 252; 252 mod 128 = 124; 128 - 124 = 4
        var decoder = new XdsDecoder();
        assertEquals(List.of(), decoder.decode(field2(0x05, 0x01, 'N', 'E')));
        // CC3 Resume Caption Loading, then a caption pair, interrupt the packet; 0x06 0x01 continues it
        assertEquals(List.of(), decoder.decode(field2(0x15, 0x20, 0x15, 0x20, 'h', 'i')));
        var packets = decoder.decode(field2(0x06, 0x01, 'T', 0x00, 0x0F, 0x04));
        assertEquals(List.of(XdsPacket.networkName("NET")), packets);
    }

    @Test
    @DisplayName("reads the ratings of the four rating systems")
    void contentAdvisory() {
        // U.S. TV: a1 a0 = 01; char 1 = 1 D a1 a0 r2 r1 r0 = 0x40 | 0x20 | 0x08; char 2 = 1 V S L g2 g1 g0, TV-PG (4)
        // with V: 0x40 | 0x20 | 4
        assertEquals("TV-PG-DV", advisory(0x68, 0x64).toString());
        // MPA: a1 a0 = 00, r = 3 (PG-13)
        assertEquals("PG-13", advisory(0x43, 0x40).toString());
        // Canadian English: a1 a0 = 11, a2 = 0, a3 = 0, g = 5 (14+)
        assertEquals(new XdsPacket.ContentAdvisory(XdsPacket.RatingSystem.CANADIAN_ENGLISH, 5, false, false, false,
                false), advisory(0x58, 0x45));
        assertEquals("14+", advisory(0x58, 0x45).rating());
        // Canadian French: a2 = 1, g = 3 (13 ans +)
        assertEquals("13 ans +", advisory(0x78, 0x43).rating());
        // TV-Y7 with fantasy violence
        assertEquals("TV-Y7-FV", advisory(0x48, 0x62).toString());
        for (var system : XdsPacket.RatingSystem.values()) {
            var rating = new XdsPacket.ContentAdvisory(system, 3, false, false, false, false);
            var packet = XdsPacket.contentAdvisory(XdsPacket.Category.FUTURE, rating);
            assertEquals(rating, packet.contentAdvisory().orElseThrow(), system.toString());
        }
    }

    private static XdsPacket.ContentAdvisory advisory(int first, int second) {
        var sum = 0x01 + 0x05 + first + second + 0x0F;
        var packets = new XdsDecoder().decode(field2(0x01, 0x05, first, second, 0x0F, -sum & 0x7F));
        assertEquals(1, packets.size());
        return packets.getFirst().contentAdvisory().orElseThrow();
    }

    @Test
    @DisplayName("reads the time of day in UTC, and the length and time in show")
    void times() {
        // 18:30 on Friday 4 December 2026: minute 30, hour 18, date 4, month 12 with Z, day 6 (Sunday is 1),
        // year 2026 - 1990 = 36, each with bit 6 set
        int[] time = {0x40 | 30, 0x40 | 18, 0x40 | 4, 0x40 | 0x20 | 12, 0x40 | 6, 0x40 | 36};
        var sum = 0x07 + 0x01 + 0x0F;
        for (var value : time) {
            sum += value;
        }
        var packet = new XdsDecoder().decode(field2(0x07, 0x01, time[0], time[1], time[2], time[3], time[4],
                time[5], 0x0F, -sum & 0x7F)).getFirst();
        assertEquals(Instant.parse("2026-12-04T18:30:00Z"), packet.timeOfDay().orElseThrow());
        assertEquals(java.time.DayOfWeek.FRIDAY, packet.dayOfWeek().orElseThrow());
        assertArrayEquals(packet.data(), XdsPacket.timeOfDay(Instant.parse("2026-12-04T18:30:59Z")).data());
        // length 1:45, elapsed 0:20:15
        int[] length = {0x40 | 45, 0x40 | 1, 0x40 | 20, 0x40, 0x40 | 15, 0x00};
        sum = 0x01 + 0x02 + 0x0F;
        for (var value : length) {
            sum += value;
        }
        var show = new XdsDecoder().decode(field2(0x01, 0x02, length[0], length[1], length[2], length[3],
                length[4], length[5], 0x0F, -sum & 0x7F)).getFirst();
        assertEquals(Duration.ofMinutes(105), show.programLength().orElseThrow());
        assertEquals(Duration.ofSeconds(20 * 60 + 15), show.elapsedTime().orElseThrow());
        assertTrue(show.timeOfDay().isEmpty());
    }

    @Test
    @DisplayName("ignores field 1 and the caption data of field 2")
    void fields() {
        var field1 = field2(0x01, 0x03, 'A', 'B', 'C', 0x00, 0x0F, 0x27);
        for (var index = 0; index < field1.length; index += 3) {
            field1[index] = (byte) 0xFC;
        }
        assertEquals(List.of(), new XdsDecoder().decode(field1));
        assertEquals(List.of(), new XdsDecoder().decode(field2(0x15, 0x2C, 'h', 'i', 0x0F, 0x27)));
    }
}
