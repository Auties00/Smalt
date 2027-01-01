package com.github.auties00.smalt.harness.hosted;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * What a picture file holds beside its picture, where a camera keeps its own data: the boxes of HEIC and AVIF at the level of the file, and the
 * trailer of Samsung behind a JPEG. Found by the layout of the file alone, without Smalt.
 *
 * @param name the kind of the box, or {@code SEFT} for the trailer
 * @param start the first byte of its content
 * @param end the place behind its last byte
 */
record Beside(String name, int start, int end) {
    /** The boxes that the picture itself may need. */
    private static final Set<String> PICTURE = Set.of("ftyp", "meta", "mdat", "moov", "moof", "mfra", "mini", "etyp", "styp", "sidx", "jP  ");

    /** The bytes that are compared at a time. */
    private static final int WINDOW = 8;

    /** {@return the regions of a file, none where it is neither of the two} */
    static List<Beside> of(byte[] file) {
        var found = new ArrayList<Beside>();
        if (file.length > 12 && new String(file, 4, 4, StandardCharsets.ISO_8859_1).equals("ftyp")) {
            for (var at = 0L; at + 8 <= file.length; ) {
                var header = (int) at;
                var size = Integer.toUnsignedLong(ByteBuffer.wrap(file).getInt(header));
                var start = header + 8;
                if (size == 1 && at + 16 <= file.length) {
                    size = ByteBuffer.wrap(file).getLong(header + 8);
                    start += 8;
                } else if (size == 0) {
                    size = file.length - at;
                }
                if (size < start - header || size > file.length - at) {
                    break;
                }
                var name = new String(file, header + 4, 4, StandardCharsets.ISO_8859_1);
                if (!PICTURE.contains(name)) {
                    found.add(new Beside(name, start, (int) (at + size)));
                }
                at += size;
            }
        } else if (file.length > 12 && file[0] == (byte) 0xFF && file[1] == (byte) 0xD8) {
            trailer(file).ifPresent(found::add);
        }
        return found;
    }

    /** {@return the blocks of Samsung at the end of a file: data, then SEFH with a list of them, its length and SEFT} */
    private static Optional<Beside> trailer(byte[] file) {
        var bytes = ByteBuffer.wrap(file).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        if (!new String(file, file.length - 4, 4, StandardCharsets.ISO_8859_1).equals("SEFT")) {
            return Optional.empty();
        }
        var list = file.length - 8 - bytes.getInt(file.length - 8);
        if (list < 0 || !new String(file, list, 4, StandardCharsets.ISO_8859_1).equals("SEFH")) {
            return Optional.empty();
        }
        var start = list;
        for (var entry = 0; entry < bytes.getInt(list + 8) && list + 24 + 12 * entry <= file.length; entry++) {
            start = Math.min(start, list - bytes.getInt(list + 12 + 12 * entry + 4));
        }
        return Optional.of(new Beside("SEFT", Math.max(0, start), file.length));
    }

    /**
     * Returns what of these regions is still in a file made from theirs: each region with the first bytes of it that stayed, as text. Bytes that
     * the picture itself holds too say nothing, and neither do runs of a few values.
     */
    static Map<String, String> left(byte[] file, List<Beside> regions, byte[] made) {
        var windows = new HashMap<Long, Integer>();
        for (var index = 0; index < regions.size(); index++) {
            var region = regions.get(index);
            for (var at = region.start(); at + WINDOW <= region.end(); at++) {
                if (distinct(file, at) >= 5) {
                    windows.putIfAbsent(window(file, at), index);
                }
            }
        }
        for (var at = 0; at + WINDOW <= file.length && !windows.isEmpty(); at++) {
            var place = at;
            if (regions.stream().noneMatch(region -> place + WINDOW > region.start() && place < region.end())) {
                windows.remove(window(file, at));
            }
        }
        var left = new java.util.TreeMap<String, String>();
        var count = new HashMap<String, Integer>();
        for (var at = 0; at + WINDOW <= made.length && !windows.isEmpty(); at++) {
            var index = windows.get(window(made, at));
            if (index != null) {
                var name = regions.get(index).name();
                count.merge(name, 1, Integer::sum);
                left.putIfAbsent(name, new String(made, at, Math.min(40, made.length - at), StandardCharsets.ISO_8859_1).replaceAll("[^ -~]", "."));
            }
        }
        left.replaceAll((name, text) -> count.get(name) + " places, the first \"" + text + "\"");
        return left;
    }

    private static long window(byte[] bytes, int at) {
        return (long) LONG.get(bytes, at);
    }

    private static final java.lang.invoke.VarHandle LONG = java.lang.invoke.MethodHandles.byteArrayViewVarHandle(long[].class, java.nio.ByteOrder.BIG_ENDIAN);

    private static int distinct(byte[] bytes, int at) {
        var seen = 0;
        for (var index = 0; index < WINDOW; index++) {
            var first = true;
            for (var before = 0; before < index; before++) {
                first &= bytes[at + before] != bytes[at + index];
            }
            seen += first ? 1 : 0;
        }
        return seen;
    }
}
