package com.github.auties00.smalt.harness.players;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Reads how long the samples of movie fragments with one track last (ISO/IEC 14496-12 section 8.8), without Smalt. */
final class Fragments {
    private Fragments() {
        throw new AssertionError();
    }

    /**
     * Returns how long the samples of some fragments are presented: what the edit of the track leaves out at its start, the
     * priming of a sound, counts for nothing.
     *
     * @param head the initialization segment
     * @param data the fragments
     * @return the seconds, or NaN where there is none
     */
    static double seconds(byte[] head, byte[] data) {
        var first = ByteBuffer.wrap(head);
        var clock = find(head, "mdhd", 0, head.length);
        var track = find(head, "trex", 0, head.length);
        if (clock < 0 || track < 0) {
            return Double.NaN;
        }
        var scale = Integer.toUnsignedLong(first.getInt(clock + (head[clock + 4] == 1 ? 24 : 16)));
        // the identifier and the description before it
        var usual = Integer.toUnsignedLong(first.getInt(track + 16));
        var left = 0L;
        var edit = find(head, "elst", 0, head.length);
        for (var entry = 0; edit >= 0 && entry < first.getInt(edit + 8); entry++) {
            var wide = head[edit + 4] == 1;
            var at = edit + 12 + entry * (wide ? 20 : 12);
            // an entry with -1 is a pause before the sound
            left = Math.max(left, wide ? first.getLong(at + 8) : first.getInt(at + 4));
        }
        var buffer = ByteBuffer.wrap(data);
        var ticks = -1L;
        for (var at = 0; at + 8 <= data.length; ) {
            var size = buffer.getInt(at);
            if (size < 8 || at + size > data.length) {
                return Double.NaN;
            }
            if (new String(data, at + 4, 4, StandardCharsets.ISO_8859_1).equals("moof")) {
                var header = find(data, "tfhd", at, at + size);
                var flags = buffer.getInt(header + 4);
                var each = (flags & 8) == 0 ? usual : Integer.toUnsignedLong(buffer.getInt(header + 12 + ((flags & 1) != 0 ? 8 : 0)
                        + ((flags & 2) != 0 ? 4 : 0)));
                var starts = find(data, "tfdt", at, at + size);
                var begins = starts < 0 ? 0 : data[starts + 4] == 1 ? buffer.getLong(starts + 8) : Integer.toUnsignedLong(buffer.getInt(
                        starts + 8));
                var lasts = 0L;
                for (var run = find(data, "trun", at, at + size); run >= 0; run = find(data, "trun", run + 4, at + size)) {
                    var has = buffer.getInt(run + 4);
                    var count = buffer.getInt(run + 8);
                    var fields = Integer.bitCount(has & 0xF00);
                    var samples = run + 12 + ((has & 1) != 0 ? 4 : 0) + ((has & 4) != 0 ? 4 : 0);
                    for (var sample = 0; sample < count; sample++) {
                        lasts += (has & 0x100) == 0 ? each : Integer.toUnsignedLong(buffer.getInt(samples + 4 * fields * sample));
                    }
                }
                ticks = Math.max(ticks, 0) + Math.max(0, begins + lasts - Math.max(begins, left));
            }
            at += size;
        }
        return ticks < 0 ? Double.NaN : (double) ticks / scale;
    }

    /** Returns the place of the type of a box, or -1. */
    private static int find(byte[] data, String type, int from, int to) {
        for (var at = from; at + 4 <= to; at++) {
            if (data[at] == type.charAt(0) && data[at + 1] == type.charAt(1) && data[at + 2] == type.charAt(2)
                    && data[at + 3] == type.charAt(3)) {
                return at;
            }
        }
        return -1;
    }
}
