package com.github.auties00.smalt.harness.privacy;

import com.github.auties00.smalt.testkit.harness.Planted;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Says where a deflate stream without a zlib or gzip header may start. Nothing marks such a stream, and tried at every
 * byte the decoder takes noise for one again and again, so it is tried only where a format starts something of its own:
 *
 * <ul>
 * <li>the entries of a ZIP archive and the items of HEIF and AVIF files, whose content encoding may be {@code deflate}:
 * the two places a specification names;
 * <li>the parts in which a writer may put data of its own, packed as it likes: the chunks of PNG besides the pixels, the
 * segments of JPEG, the chunks of RIFF and AIFF, the boxes of ISO base media and JPEG XL files, the elements of Matroska,
 * the frames of ID3 and the metadata blocks of FLAC.
 * </ul>
 *
 * Inside such a part a stream starts at its first byte, behind a field of 4 bytes (version and flags, an identifier) or of
 * 16 (the UUID of a box), or behind one of the first names that end in a zero, with up to a byte for the method. Files
 * inside a file are found by their signatures. The values of TIFF and Exif entries and the inside of maker notes are left
 * out: no writer is known to put such a stream there, and there is no telling where in them it would start.
 */
final class RawDeflate {
    /** How far into a part the names in front of the data reach, and how many there may be: a compressed text has three. */
    private static final int NAMES = 128;
    private static final int NAMED = 4;

    /** How deep boxes and elements are nested. */
    private static final int NESTED = 12;

    private final byte[] file;
    private final ByteBuffer data;
    /** The end of the part each start is in, the farthest if there are several. */
    private final TreeMap<Integer, Integer> starts = new TreeMap<>();
    private final TreeSet<Integer> walked = new TreeSet<>();

    private RawDeflate(byte[] file) {
        this.file = file;
        this.data = ByteBuffer.wrap(file);
    }

    /** {@return where a stream may start, and the end of the part it is in} */
    static TreeMap<Integer, Integer> starts(byte[] file) {
        var places = new RawDeflate(file);
        for (var at : places.all("\u0089PNG\r\n\u001A\n")) {
            places.png(at + 8);
        }
        for (var at : places.all("\u00FF\u00D8\u00FF")) {
            places.jpeg(at + 2);
        }
        for (var name : List.of("RIFF", "FORM")) {
            for (var at : places.all(name)) {
                places.chunks(at + 12, file.length, name.equals("RIFF"), 0);
            }
        }
        for (var at : places.all("ftyp")) {
            places.boxes(at - 4, file.length, false, 0);
        }
        // a QuickTime file without a brand
        places.boxes(0, file.length, false, 0);
        for (var at : places.all("iloc")) {
            places.items(at);
        }
        for (var at : places.all("\u001A\u0045\u00DF\u00A3")) {
            places.elements(at, file.length, false, 0);
        }
        for (var at : places.all("ID3")) {
            places.frames(at);
        }
        for (var at : places.all("fLaC")) {
            places.blocks(at + 4);
        }
        for (var at : places.all("PK\u0003\u0004")) {
            if (at + 30 <= file.length && places.little(at + 8, 2) == 8) {
                places.starts.merge(at + 30 + places.little(at + 26, 2) + places.little(at + 28, 2), file.length,
                        Math::max);
            }
        }
        return places.starts;
    }

    private List<Integer> all(String signature) {
        var bytes = signature.getBytes(StandardCharsets.ISO_8859_1);
        var all = new ArrayList<Integer>();
        for (var at = Planted.indexOf(file, bytes, 0); at >= 0; at = Planted.indexOf(file, bytes, at + 1)) {
            all.add(at);
        }
        return all;
    }

    private void part(int from, int to) {
        if (to - from < 4) {
            return;
        }
        for (var start : new int[]{0, 4, 16}) {
            start(from + start, to);
        }
        var names = 0;
        for (var at = from; at < Math.min(to, from + NAMES) && names < NAMED; at++) {
            if (file[at] == 0) {
                start(at + 1, to);
                start(at + 2, to);
                names++;
            }
        }
    }

    private void start(int at, int to) {
        if (at < to) {
            starts.merge(at, to, Math::max);
        }
    }

    private void png(int at) {
        while (at >= 0 && at + 12 <= file.length && data.getInt(at) >= 0 && data.getInt(at) <= file.length - at - 12) {
            var end = at + 8 + data.getInt(at);
            if (!List.of("IDAT", "fdAT").contains(name(at + 4))) {
                part(at + 8, end);
            }
            at = end + 4;
        }
    }

    private void jpeg(int at) {
        while (at + 4 <= file.length && file[at] == (byte) 0xFF && file[at + 1] != (byte) 0xDA) {
            var end = at + 2 + (data.getShort(at + 2) & 0xFFFF);
            if (end > file.length || end < at + 4) {
                return;
            }
            var marker = file[at + 1] & 0xFF;
            if (marker >= 0xE0 && marker <= 0xEF || marker == 0xFE) {
                part(at + 4, end);
            }
            at = end;
        }
    }

    private void chunks(int at, int to, boolean little, int depth) {
        while (at >= 0 && at + 8 <= to && isName(at)) {
            var size = little ? little(at + 4, 4) : data.getInt(at + 4);
            if (size < 0 || size > to - at - 8) {
                return;
            }
            if (name(at).equals("LIST") && size >= 4 && depth < NESTED) {
                chunks(at + 12, at + 8 + size, little, depth + 1);
            } else {
                part(at + 8, at + 8 + size);
            }
            at += 8 + size + (size & 1);
        }
    }

    /** Walks boxes; with {@code whole} only if they fill the range, which tells a box of boxes from one of data. */
    private boolean boxes(int from, int to, boolean whole, int depth) {
        var found = new ArrayList<int[]>();
        var at = from;
        while (at >= 0 && at + 8 <= to && isName(at + 4)) {
            var size = data.getInt(at) & 0xFFFFFFFFL;
            var body = at + 8;
            if (size == 1 && at + 16 <= to) {
                size = data.getLong(at + 8);
                body = at + 16;
            } else if (size == 0) {
                size = to - at;
            }
            if (size < body - at || size > to - at) {
                break;
            }
            found.add(new int[]{at, body, (int) (at + size)});
            at += (int) size;
        }
        if (found.isEmpty() || whole && at != to) {
            return false;
        }
        for (var box : found) {
            if (!walked.add(box[0])) {
                continue;
            }
            // a box of boxes may start with its version and flags, one of samples with their number as well
            if (depth == NESTED || name(box[0] + 4).equals("mdat") || !boxes(box[1], box[2], true, depth + 1)
                    && !boxes(box[1] + 4, box[2], true, depth + 1) && !boxes(box[1] + 8, box[2], true, depth + 1)) {
                part(box[1], box[2]);
            }
        }
        return true;
    }

    /** Adds the start of each item that an {@code iloc} box locates in the file or in the {@code idat} box. */
    private void items(int name) {
        try {
            var box = data.duplicate().position(name + 4);
            var version = box.getInt() >>> 24;
            var sizes = box.getShort();
            var count = version < 2 ? box.getShort() & 0xFFFF : box.getInt();
            for (var item = 0; item < count && version <= 2; item++) {
                box.position(box.position() + (version < 2 ? 2 : 4));
                var method = version == 0 ? 0 : box.getShort() & 0xF;
                box.getShort();
                var base = number(box, sizes >> 4 & 0xF);
                var extents = box.getShort() & 0xFFFF;
                for (var extent = 0; extent < extents; extent++) {
                    if (version > 0) {
                        number(box, sizes & 0xF);
                    }
                    var at = base + number(box, sizes >> 12 & 0xF);
                    var length = number(box, sizes >> 8 & 0xF);
                    for (var inside : method == 1 ? all("idat") : List.of(-4)) {
                        var from = at + inside + 4;
                        if (extent == 0 && from >= 0 && from < file.length) {
                            // one in several pieces is read as far as the first goes, which finds a stream that is cut
                            start((int) from, (int) (length <= 0 || length > file.length - from ? file.length
                                    : from + length));
                        }
                    }
                }
            }
        } catch (java.nio.BufferUnderflowException | IllegalArgumentException noBox) {
            // the letters by chance, or a box that is cut
        }
    }

    private static long number(ByteBuffer box, int size) {
        return switch (size) {
            case 4 -> box.getInt() & 0xFFFFFFFFL;
            case 8 -> box.getLong();
            default -> 0;
        };
    }

    /** Walks the elements of Matroska; with {@code whole} only if they fill the range. */
    private boolean elements(int from, int to, boolean whole, int depth) {
        var found = new ArrayList<int[]>();
        var at = from;
        while (at + 2 <= to) {
            var identifier = Integer.numberOfLeadingZeros(file[at] & 0xFF) - 23;
            if (identifier > 4 || at + identifier >= to) {
                break;
            }
            var length = Integer.numberOfLeadingZeros(file[at + identifier] & 0xFF) - 23;
            var body = at + identifier + length;
            if (length > 8 || body > to) {
                break;
            }
            var size = file[at + identifier] & (0xFFL >> length);
            var open = size == 0xFF >> length;
            for (var i = 1; i < length; i++) {
                size = size << 8 | file[at + identifier + i] & 0xFF;
                open &= file[at + identifier + i] == (byte) 0xFF;
            }
            // a length of ones is that of a recording whose end was not known
            size = open ? to - body : size;
            if (size > to - body) {
                break;
            }
            found.add(new int[]{at, body, (int) (body + size)});
            at = (int) (body + size);
        }
        if (found.isEmpty() || whole && at != to) {
            return false;
        }
        for (var element : found) {
            // data may look like elements by chance, so that it counts as a part as well
            part(element[1], element[2]);
            if (depth < NESTED) {
                elements(element[1], element[2], depth > 0, depth + 1);
            }
        }
        return true;
    }

    private void frames(int tag) {
        if (tag + 10 > file.length || file[tag + 3] < 2 || file[tag + 3] > 4) {
            return;
        }
        var version = file[tag + 3];
        var end = Math.min(file.length, tag + 10 + seven(tag + 6));
        var head = version == 2 ? 6 : 10;
        for (var at = tag + 10; at + head <= end && file[at] >= 'A' && file[at] <= 'Z'; ) {
            var size = version == 2 ? data.getInt(at + 2) & 0xFFFFFF : version == 3 ? data.getInt(at + 4) : seven(at + 4);
            if (size <= 0 || size > end - at - head) {
                return;
            }
            part(at + head, at + head + size);
            at += head + size;
        }
    }

    private int seven(int at) {
        return (file[at] & 0x7F) << 21 | (file[at + 1] & 0x7F) << 14 | (file[at + 2] & 0x7F) << 7 | file[at + 3] & 0x7F;
    }

    private void blocks(int at) {
        while (at + 4 <= file.length) {
            var size = data.getInt(at) & 0xFFFFFF;
            if (size > file.length - at - 4) {
                return;
            }
            part(at + 4, at + 4 + size);
            if (file[at] < 0) {
                return;
            }
            at += 4 + size;
        }
    }

    private int little(int at, int size) {
        var value = 0;
        for (var i = size - 1; i >= 0; i--) {
            value = value << 8 | file[at + i] & 0xFF;
        }
        return value;
    }

    private String name(int at) {
        return new String(file, at, 4, StandardCharsets.ISO_8859_1);
    }

    /** {@return whether four bytes may name a box or a chunk; the names of QuickTime start with a copyright sign} */
    private boolean isName(int at) {
        for (var i = at; i < at + 4; i++) {
            if (file[i] != (byte) 0xA9 && (file[i] < ' ' || file[i] > '~')) {
                return false;
            }
        }
        return true;
    }
}
