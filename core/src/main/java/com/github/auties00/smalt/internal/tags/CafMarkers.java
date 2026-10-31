package com.github.auties00.smalt.internal.tags;

import com.github.auties00.smalt.container.Chapter;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.io.ByteWriter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Reads the chapters of the marker ({@code mark}), region ({@code regn}) and strings ({@code strg}) chunks of a
 * Core Audio Format file, and writes chapters as regions.
 *
 * <p>Apple's Core Audio Format Specification lays the chunks out in big-endian order:
 * <ul>
 *   <li>{@code strg}: a 32-bit count, that many pairs of a 32-bit string identifier and a signed 64-bit offset
 *       into the strings that follow, and the NUL-terminated UTF-8 strings;</li>
 *   <li>{@code mark}: a 32-bit SMPTE time type, a 32-bit count and that many markers;</li>
 *   <li>{@code regn}: a 32-bit SMPTE time type, a 32-bit count and that many regions, each a 32-bit region
 *       identifier, 32-bit flags, a 32-bit marker count and its markers.</li>
 * </ul>
 * A marker is 28 bytes: a four-character type, a 64-bit floating-point frame position, a signed 32-bit marker
 * identifier, an 8-byte SMPTE time and a 32-bit channel. Marker and region identifiers name their string in the
 * {@code strg} chunk.
 *
 * <p>Each region with markers is a chapter, from its region start marker ({@code rbeg}) to its region end marker
 * ({@code rend}), or from its first to its last marker without them, titled by the region's string. A file without
 * such a region takes its chapters from the {@code mark} chunk: each generic, track start ({@code tbeg}) or index
 * ({@code indx}) marker starts a chapter titled by the marker's string, which ends at the track end marker
 * ({@code tend}) of the same identifier after it, or else where the next chapter starts or the audio ends. Frame
 * positions count sample frames of the {@code desc} sampling rate; a negative or non-finite one is skipped.
 */
public final class CafMarkers {
    /**
     * The size of a marker, in bytes.
     */
    private static final int MARKER = 28;

    /**
     * The generic marker type.
     */
    private static final int GENERIC = 0;

    /**
     * The track start marker type, {@code tbeg}.
     */
    private static final int TRACK_START = 0x74626567;

    /**
     * The track end marker type, {@code tend}.
     */
    private static final int TRACK_END = 0x74656E64;

    /**
     * The index marker type, {@code indx}.
     */
    private static final int INDEX = 0x696E6478;

    /**
     * The region start marker type, {@code rbeg}.
     */
    private static final int REGION_START = 0x72626567;

    /**
     * The region end marker type, {@code rend}.
     */
    private static final int REGION_END = 0x72656E64;

    /**
     * The largest number of chapters read.
     */
    private static final int MAX_CHAPTERS = 4096;

    private CafMarkers() {
        throw new AssertionError();
    }

    /**
     * Reads the chapters of the chunks.
     *
     * @param mark the body of the {@code mark} chunk, or {@code null}
     * @param regn the body of the {@code regn} chunk, or {@code null}
     * @param strg the body of the {@code strg} chunk, or {@code null}
     * @param rate the sampling rate of the {@code desc} chunk, in frames per second
     * @param durationMicros the duration of the audio, which ends a last chapter without end, or {@code -1} when
     * unknown, which ends it at its start
     * @return the chapters, in start order; empty without markers
     */
    public static List<Chapter> chapters(byte[] mark, byte[] regn, byte[] strg, double rate, long durationMicros) {
        if (!(rate > 0)) {
            return List.of();
        }
        var names = strings(strg);
        var regions = regions(regn, names, rate);
        if (!regions.isEmpty()) {
            regions.sort(Comparator.comparingLong(Chapter::startMicros));
            return List.copyOf(regions);
        }
        return markers(mark, names, rate, durationMicros);
    }

    /**
     * Reads the chapters of a {@code regn} chunk.
     *
     * @param regn the chunk body, or {@code null}
     * @param names the strings by identifier
     * @param rate the sampling rate
     * @return the chapters, in chunk order; modifiable
     */
    private static List<Chapter> regions(byte[] regn, Map<Long, String> names, double rate) {
        var result = new ArrayList<Chapter>();
        if (regn == null || regn.length < 8) {
            return result;
        }
        var count = ByteArrays.u32be(regn, 4);
        var offset = 8;
        for (var index = 0L; index < count && regn.length - offset >= 12 && result.size() < MAX_CHAPTERS; index++) {
            var id = ByteArrays.u32be(regn, offset);
            var markers = ByteArrays.u32be(regn, offset + 8);
            offset += 12;
            if (markers > (regn.length - offset) / MARKER) {
                break;
            }
            long first = Long.MAX_VALUE;
            long last = -1;
            long begin = -1;
            long end = -1;
            for (var marker = 0; marker < markers; marker++, offset += MARKER) {
                var micros = micros(regn, offset, rate);
                if (micros < 0) {
                    continue;
                }
                first = Math.min(first, micros);
                last = Math.max(last, micros);
                var type = ByteArrays.i32be(regn, offset);
                if (type == REGION_START && begin < 0) {
                    begin = micros;
                } else if (type == REGION_END && end < 0) {
                    end = micros;
                }
            }
            if (last < 0) {
                continue;
            }
            var start = begin >= 0 ? begin : first;
            var stop = end >= start ? end : Math.max(start, last);
            result.add(new Chapter(start, stop, Optional.ofNullable(names.get(id))));
        }
        return result;
    }

    /**
     * Reads the chapters of a {@code mark} chunk.
     *
     * @param mark the chunk body, or {@code null}
     * @param names the strings by identifier
     * @param rate the sampling rate
     * @param durationMicros the duration of the audio, or {@code -1}
     * @return the chapters, in start order
     */
    private static List<Chapter> markers(byte[] mark, Map<Long, String> names, double rate, long durationMicros) {
        if (mark == null || mark.length < 8) {
            return List.of();
        }
        var count = Math.min(ByteArrays.u32be(mark, 4), (mark.length - 8) / MARKER);
        var starts = new ArrayList<long[]>();
        var ends = new ArrayList<long[]>();
        for (var index = 0; index < count; index++) {
            var offset = 8 + index * MARKER;
            var micros = micros(mark, offset, rate);
            if (micros < 0) {
                continue;
            }
            var type = ByteArrays.i32be(mark, offset);
            var id = ByteArrays.i32be(mark, offset + 12);
            if ((type == GENERIC || type == TRACK_START || type == INDEX) && starts.size() < MAX_CHAPTERS) {
                starts.add(new long[]{micros, id, type});
            } else if (type == TRACK_END) {
                ends.add(new long[]{micros, id});
            }
        }
        starts.sort(Comparator.comparingLong(start -> start[0]));
        var result = new ArrayList<Chapter>(starts.size());
        for (var index = 0; index < starts.size(); index++) {
            var start = starts.get(index);
            var stop = -1L;
            if (start[2] == TRACK_START) {
                for (var end : ends) {
                    if (end[1] == start[1] && end[0] >= start[0] && (stop < 0 || end[0] < stop)) {
                        stop = end[0];
                    }
                }
            }
            if (stop < 0) {
                stop = index + 1 < starts.size() ? starts.get(index + 1)[0] : Math.max(start[0], durationMicros);
            }
            result.add(new Chapter(start[0], stop, Optional.ofNullable(names.get(start[1] & 0xFFFFFFFFL))));
        }
        return List.copyOf(result);
    }

    /**
     * Converts the frame position of a marker to microseconds.
     *
     * @param data the bytes
     * @param offset the offset of the marker
     * @param rate the sampling rate
     * @return the position, or {@code -1} when it is negative, not finite or out of range
     */
    private static long micros(byte[] data, int offset, double rate) {
        var frames = Double.longBitsToDouble(ByteArrays.i64be(data, offset + 4));
        var micros = frames * 1_000_000 / rate;
        return micros >= 0 && micros < Long.MAX_VALUE / 2 ? Math.round(micros) : -1;
    }

    /**
     * Reads the strings of a {@code strg} chunk.
     *
     * @param strg the chunk body, or {@code null}
     * @return the non-empty strings by identifier, the first of an identifier that repeats
     */
    private static Map<Long, String> strings(byte[] strg) {
        var result = new HashMap<Long, String>();
        if (strg == null || strg.length < 4) {
            return result;
        }
        var count = ByteArrays.u32be(strg, 0);
        if (count > (strg.length - 4) / 12) {
            return result;
        }
        var base = 4 + (int) count * 12;
        for (var index = 0; index < count; index++) {
            var entry = 4 + index * 12;
            var id = ByteArrays.u32be(strg, entry);
            var offset = ByteArrays.i64be(strg, entry + 4);
            if (offset < 0 || offset >= strg.length - base) {
                continue;
            }
            var start = base + (int) offset;
            var end = start;
            while (end < strg.length && strg[end] != 0) {
                end++;
            }
            if (end > start) {
                result.putIfAbsent(id, new String(strg, start, end - start, StandardCharsets.UTF_8));
            }
        }
        return result;
    }

    /**
     * Encodes chapters as the body of a {@code regn} chunk: one region per chapter, identified by its position from
     * 1, with a region start and a region end marker.
     *
     * @param chapters the chapters to encode, in order
     * @param rate the sampling rate
     * @return the body
     */
    public static byte[] regionsBody(List<Chapter> chapters, double rate) {
        var out = new ByteWriter(8 + chapters.size() * (12 + 2 * MARKER));
        out.u32be(0);
        out.u32be(chapters.size());
        for (var index = 0; index < chapters.size(); index++) {
            var chapter = chapters.get(index);
            out.u32be(index + 1L);
            out.u32be(0);
            out.u32be(2);
            marker(out, REGION_START, chapter.startMicros(), rate);
            marker(out, REGION_END, chapter.endMicros(), rate);
        }
        return out.toByteArray();
    }

    /**
     * Writes a marker with no identifier, SMPTE time or channel.
     *
     * @param out the destination
     * @param type the marker type
     * @param micros the position in microseconds
     * @param rate the sampling rate
     */
    private static void marker(ByteWriter out, int type, long micros, double rate) {
        out.u32be(type & 0xFFFFFFFFL);
        out.u64be(Double.doubleToLongBits(Math.rint(micros * rate / 1_000_000)));
        out.u32be(0);
        out.zeros(8);
        out.u32be(0);
    }

    /**
     * Encodes the titles of chapters as the body of a {@code strg} chunk, each under the identifier of the region
     * {@link #regionsBody} writes for it.
     *
     * @param chapters the chapters whose titles are encoded, in order
     * @return the body, or {@code null} when no chapter has a title
     */
    public static byte[] stringsBody(List<Chapter> chapters) {
        var ids = new ArrayList<Integer>();
        var text = new ByteWriter(256);
        var offsets = new ArrayList<Integer>();
        for (var index = 0; index < chapters.size(); index++) {
            var title = chapters.get(index).title();
            if (title.isEmpty() || title.get().isEmpty()) {
                continue;
            }
            ids.add(index + 1);
            offsets.add(text.size());
            text.bytes(title.get().replace('\0', ' ').getBytes(StandardCharsets.UTF_8));
            text.u8(0);
        }
        if (ids.isEmpty()) {
            return null;
        }
        var out = new ByteWriter(4 + ids.size() * 12 + text.size());
        out.u32be(ids.size());
        for (var index = 0; index < ids.size(); index++) {
            out.u32be(ids.get(index));
            out.u64be(offsets.get(index));
        }
        out.bytes(text.toByteArray());
        return out.toByteArray();
    }
}
