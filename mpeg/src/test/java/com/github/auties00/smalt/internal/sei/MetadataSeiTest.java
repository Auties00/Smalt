package com.github.auties00.smalt.internal.sei;

import com.github.auties00.smalt.container.Timecode;
import com.github.auties00.smalt.video.BarData;
import com.github.auties00.smalt.video.FrameSideData;
import com.github.auties00.smalt.video.PanScan;
import com.github.auties00.smalt.video.h264.internal.H264BitReader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.OptionalInt;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the parsers and writers of {@link MetadataSei} on messages written from their specifications: the SMPTE ST
 * 2094-40 syntax walk that recognizes HDR10+ messages, the active format and bar data structures, pan-scan
 * rectangles, the clock timestamps of the H.264 picture timing and HEVC time code messages, the nominal rate of a
 * sequence's timing information, and the payloads the encoders write, which must parse back to the side data they
 * came from.
 */
@DisplayName("Distribution metadata SEI messages")
class MetadataSeiTest {
    private static MetadataSei.Messages parseT35(byte[]... payloads) {
        var sei = new MetadataSei();
        for (var payload : payloads) {
            sei.parseT35(payload, 0, payload.length);
        }
        return sei.take(0);
    }

    private static H264BitReader reader(byte[] payload) {
        var reader = new H264BitReader();
        reader.init(Arrays.copyOf(payload, payload.length + H264BitReader.PADDING), 0, payload.length);
        return reader;
    }

    @Test
    @DisplayName("an HDR10+ message is kept only when its whole ST 2094-40 syntax is present and valid")
    void hdr10Plus() {
        for (var windows = 1; windows <= 3; windows++) {
            for (var matrices : new boolean[]{false, true}) {
                var message = MetadataSeiCases.hdr10Plus(400, windows, matrices);
                assertTrue(MetadataSei.isHdr10Plus(message, 0, message.length), windows + " windows");
                assertArrayEquals(message, parseT35(message).hdr10Plus());
                // trailing bytes after the syntax are allowed
                var padded = Arrays.copyOf(message, message.length + 3);
                assertTrue(MetadataSei.isHdr10Plus(padded, 0, padded.length));
                for (var cut = 1; cut <= 3; cut++) {
                    var truncated = Arrays.copyOf(message, message.length - cut);
                    assertFalse(MetadataSei.isHdr10Plus(truncated, 0, truncated.length), "cut " + cut);
                }
            }
        }
        var message = MetadataSeiCases.hdr10Plus(400, 1, false);
        // application version 2, no window, another provider-oriented code, another application identifier
        int[][] corruptions = {{6, 2}, {7, message[7] & 0x3F}, {4, 2}, {5, 3}, {0, 0x26}};
        for (var corruption : corruptions) {
            var bad = message.clone();
            bad[corruption[0]] = (byte) corruption[1];
            assertFalse(MetadataSei.isHdr10Plus(bad, 0, bad.length), Arrays.toString(corruption));
            assertNull(parseT35(bad).hdr10Plus());
        }
        assertFalse(MetadataSei.isHdr10Plus(message, 0, 6));
        // an actual peak luminance matrix of one row (ST 2094-40 allows 2 to 25 rows and columns)
        for (var rows = 1; rows <= 2; rows++) {
            var bits = new SeiWriter.Bits().u(8, 0xB5).u(16, 0x3C).u(16, 1).u(8, 4).u(8, 1).u(2, 1).u(27, 400)
                    .flag(true).u(5, rows).u(5, 2);
            for (var entry = 0; entry < 2 * rows; entry++) {
                bits.u(4, entry);
            }
            var matrix = bits.u(17, 1).u(17, 2).u(17, 3).u(17, 4).u(4, 0).u(10, 0).flag(false).flag(false).flag(false)
                    .bytes();
            assertEquals(rows == 2, MetadataSei.isHdr10Plus(matrix, 0, matrix.length), rows + " rows");
        }
        assertEquals(400, MetadataSeiCases.targetedLuminance(message));
    }

    @Test
    @DisplayName("active format and bar data come from their ATSC and DTG structures, captions and others are left")
    void activeFormatAndBars() {
        var messages = parseT35(MetadataSeiCases.afd(11), MetadataSeiCases.bars(-1, -1, 100, 540));
        assertEquals(11, messages.activeFormat());
        assertEquals(BarData.pillarbox(100, 540), messages.barData());
        // active_format_flag 0, a truncated structure, caption data and an unknown user identifier
        assertSame(MetadataSei.Messages.NONE, parseT35(new byte[]{(byte) 0xB5, 0, 0x31, 'D', 'T', 'G', '1', 0x01, -1},
                new byte[]{(byte) 0xB5, 0, 0x31, 'D', 'T', 'G', '1', 0x41},
                new byte[]{(byte) 0xB5, 0, 0x31, 'G', 'A', '9', '4', 3, (byte) 0xC1, -1, (byte) 0xFC, 1, 2, -1},
                new byte[]{(byte) 0xB5, 0, 0x31, 'G', 'A', '9', '4', 6, 0x0F},
                new byte[]{(byte) 0xB5, 0, 0x31, 'G', 'A', '9', '4', 6, (byte) 0x8F, (byte) 0xC0},
                new byte[]{(byte) 0xB5, 0, 0x31, 'X', 'Y', 'Z', '1', 0x41, (byte) 0xF9},
                new byte[]{(byte) 0x26, 0, 0x31, 'D', 'T', 'G', '1', 0x41, (byte) 0xF9}));
        assertEquals(new BarData(OptionalInt.of(0), OptionalInt.of(16383), OptionalInt.of(5), OptionalInt.of(6)),
                parseT35(MetadataSeiCases.bars(0, 16383, 5, 6)).barData());
    }

    @Test
    @DisplayName("pan-scan rectangles, their cancel and their persistence in both syntaxes")
    void panScan() {
        for (var hevc : new boolean[]{false, true}) {
            var sei = new MetadataSei();
            sei.parsePanScan(reader(MetadataSeiCases.panScan(hevc, 7, true, new int[]{1, -2, 3, -4},
                    new int[]{-100, 200, 0, 0}, new int[]{5, 5, 5, 5})), hevc);
            var message = sei.take(0).panScan();
            assertFalse(message.cancel());
            assertTrue(message.persists());
            assertEquals(new PanScan(List.of(new PanScan.Rectangle(1, -2, 3, -4), new PanScan.Rectangle(-100, 200, 0, 0),
                    new PanScan.Rectangle(5, 5, 5, 5))), message.panScan());
            sei.parsePanScan(reader(MetadataSeiCases.panScan(hevc, 0, false, new int[]{0, 0, 0, 0})), hevc);
            assertFalse(sei.take(0).panScan().persists());
            sei.parsePanScan(reader(MetadataSeiCases.panScanCancel(3)), hevc);
            assertTrue(sei.take(0).panScan().cancel());
            // four rectangles, and a message cut short, are ignored
            var bits = new SeiWriter.Bits().ue(0).flag(false).ue(3);
            sei.parsePanScan(reader(bits.bytes()), hevc);
            var cut = MetadataSeiCases.panScan(hevc, 0, false, new int[]{1000, 1000, 1000, 1000});
            sei.parsePanScan(reader(Arrays.copyOf(cut, cut.length - 3)), hevc);
            assertSame(MetadataSei.Messages.NONE, sei.take(0));
        }
    }

    @Test
    @DisplayName("HEVC time codes: full and partial timestamps, drop-frame counting, the rate and invalid values")
    void hevcTimeCodes() {
        var sei = new MetadataSei();
        var payload = MetadataSeiCases.timeCode(MetadataSeiCases.Clock.full(4, true, 2, 0, 1, 10),
                new MetadataSeiCases.Clock(0, false, 9, 30, 2, -1, false));
        sei.parseTimeCode(payload, 0, payload.length);
        assertEquals(List.of(new Timecode(10, 1, 0, 2, 30, true), new Timecode(10, 2, 30, 9, 30, false)),
                sei.take(30).timecodes());
        // the hours and minutes carry over; a rate that is not a multiple of 30 cannot drop frames
        payload = MetadataSeiCases.timeCode(new MetadataSeiCases.Clock(4, false, 3, 1, -1, -1, false));
        sei.parseTimeCode(payload, 0, payload.length);
        assertEquals(List.of(new Timecode(10, 2, 1, 3, 25, false)), sei.take(25).timecodes());
        // a frame number drop-frame counting skips keeps its address without dropping
        payload = MetadataSeiCases.timeCode(MetadataSeiCases.Clock.full(4, false, 0, 0, 1, 0));
        sei.parseTimeCode(payload, 0, payload.length);
        assertEquals(List.of(new Timecode(0, 1, 0, 0, 30, false)), sei.take(30).timecodes());
        // without timing information, with a frame count at the rate, or with hours past 23, nothing is reported
        for (var rate : new int[]{0, 3}) {
            payload = MetadataSeiCases.timeCode(MetadataSeiCases.Clock.full(0, false, 3, 0, 0, 0));
            sei.parseTimeCode(payload, 0, payload.length);
            assertSame(MetadataSei.Messages.NONE, sei.take(rate));
        }
        payload = MetadataSeiCases.timeCode(MetadataSeiCases.Clock.full(0, false, 3, 0, 0, 24));
        sei.parseTimeCode(payload, 0, payload.length);
        assertSame(MetadataSei.Messages.NONE, sei.take(30));
    }

    @Test
    @DisplayName("H.264 clock timestamps: one to three by pic_struct, behind the time offset")
    void h264ClockTimestamps() {
        var sei = new MetadataSei();
        var payload = MetadataSeiCases.pictureTiming(5, MetadataSeiCases.Clock.full(0, false, 1, 2, 3, 4),
                new MetadataSeiCases.Clock(0, false, 2, -1, -1, -1, false),
                new MetadataSeiCases.Clock(1, false, 3, 5, 6, -1, false));
        var reader = reader(payload);
        assertEquals(5, reader.readBits(4));
        assertEquals(List.of(new Timecode(4, 3, 2, 1, 24, false), new Timecode(4, 3, 2, 2, 24, false),
                new Timecode(4, 6, 5, 3, 24, false)), sei.clockTimestamps(reader, 5, 24, 24));
        reader = reader(MetadataSeiCases.pictureTiming(0, MetadataSeiCases.Clock.full(0, false, 1, 2, 3, 4)));
        reader.readBits(4);
        assertEquals(List.of(new Timecode(4, 3, 2, 1, 25, false)), sei.clockTimestamps(reader, 0, 24, 25));
        // a timestamp whose flag is clear takes no bits
        var bits = new SeiWriter.Bits().u(4, 3).flag(false).flag(false);
        reader = reader(bits.bytes());
        reader.readBits(4);
        assertEquals(List.of(), sei.clockTimestamps(reader, 3, 24, 25));
    }

    @Test
    @DisplayName("the nominal rate rounds the frame rate up")
    void nominalRate() {
        assertEquals(30, MetadataSei.nominalRate(30_000, 1001));
        assertEquals(30, MetadataSei.nominalRate(60_000, 2 * 1001));
        assertEquals(24, MetadataSei.nominalRate(24_000, 1001));
        assertEquals(25, MetadataSei.nominalRate(50, 2));
        assertEquals(60, MetadataSei.nominalRate(60, 1));
        assertEquals(0, MetadataSei.nominalRate(0, 1));
        assertEquals(0, MetadataSei.nominalRate(1000, 0));
        assertEquals(0, MetadataSei.nominalRate(1000, 1));
    }

    @Test
    @DisplayName("the encoders' payloads parse back to the side data they came from")
    void payloadsRoundTrip() {
        var hdr = MetadataSeiCases.hdr10Plus(321, 2, true);
        var side = FrameSideData.builder().hdr10Plus(hdr).activeFormat(13)
                .barData(new BarData(OptionalInt.of(1), OptionalInt.of(2), OptionalInt.empty(), OptionalInt.of(3)))
                .timecodes(List.of(new Timecode(23, 59, 59, 29, 30, false), new Timecode(0, 1, 0, 2, 30, true),
                        new Timecode(0, 1, 0, 3, 30, true)))
                .build();
        var payloads = MetadataSei.payloads(side, true);
        assertEquals(List.of(4, 4, 4, 136), payloads.stream().map(MetadataSei.Payload::type).toList());
        var sei = new MetadataSei();
        for (var payload : payloads) {
            var bytes = payload.payload();
            if (payload.type() == 4) {
                sei.parseT35(bytes, 0, bytes.length);
            } else {
                sei.parseTimeCode(bytes, 0, bytes.length);
            }
        }
        var messages = sei.take(30);
        assertArrayEquals(hdr, messages.hdr10Plus());
        assertEquals(13, messages.activeFormat());
        assertEquals(side.barData().orElseThrow(), messages.barData());
        assertEquals(side.timecodes(), messages.timecodes());
        assertTrue(MetadataSei.payloads(FrameSideData.NONE, true).isEmpty());
        assertEquals(List.of(4), MetadataSei.payloads(FrameSideData.builder().activeFormat(2)
                .timecodes(List.of(new Timecode(0, 0, 0, 0, 25, false))).build(), false).stream()
                .map(MetadataSei.Payload::type).toList());
    }

    @Test
    @DisplayName("random bytes behind each header never throw")
    void randomBytes() {
        var random = new Random(94);
        byte[][] prefixes = {{(byte) 0xB5, 0, 0x3C, 0, 1, 4, 1}, {(byte) 0xB5, 0, 0x3C, 0, 1, 4, 0},
                {(byte) 0xB5, 0, 0x31, 'D', 'T', 'G', '1'}, {(byte) 0xB5, 0, 0x31, 'G', 'A', '9', '4', 6}};
        for (var round = 0; round < 2000; round++) {
            var sei = new MetadataSei();
            var prefix = prefixes[round % prefixes.length];
            var payload = Arrays.copyOf(prefix, prefix.length + random.nextInt(80));
            for (var i = prefix.length; i < payload.length; i++) {
                payload[i] = (byte) random.nextInt(256);
            }
            sei.parseT35(payload, 0, payload.length);
            var other = new byte[random.nextInt(24)];
            random.nextBytes(other);
            sei.parsePanScan(reader(other), round % 2 == 0);
            sei.parseTimeCode(other, 0, other.length);
            var timing = reader(other);
            sei.clockTimestamps(timing, random.nextInt(9), random.nextInt(32), random.nextInt(61));
            sei.take(random.nextInt(61));
        }
    }
}
