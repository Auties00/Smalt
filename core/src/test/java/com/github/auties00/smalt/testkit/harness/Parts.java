package com.github.auties00.smalt.testkit.harness;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The parts a file is made of, each under the path of the structures around it with a digest of its bytes: segments,
 * chunks, blocks, boxes, elements, frames and the entries of TIFF directories. Comparing the parts of a file before and
 * after an edit shows everything the edit touched, in a format's own terms and without a codec or a parser of Smalt.
 *
 * <p>Positions are not parts: an entry that only locates other bytes (a strip offset, the {@code iloc} box) stands for
 * the bytes it locates, so data that moved is the same part and a position that went stale is not. Bytes that belong to
 * no structure the walk knows are a part of their own, so that nothing is lost in silence.
 */
public final class Parts {
    private final Map<String, List<String>> parts = new TreeMap<>();
    private final Map<String, Integer> malformed = new TreeMap<>();
    private final Map<String, List<Said>> values = new TreeMap<>();

    /** Where the data of the Matroska segment starts. */
    private int segment;

    private Parts() {
    }

    /**
     * Lists the parts of a file.
     *
     * @param file the file
     * @return the parts
     * @throws IllegalArgumentException if the format is not known or a structure ends early
     */
    public static Parts of(byte[] file) {
        var parts = new Parts();
        parts.walk("", file);
        return parts;
    }

    /**
     * Tells whether the entries of a path in an Exif block say the same in another file. The zeros and spaces that end a
     * text do not count, nor whether a number has 16 or 32 bits, between which TIFF lets a writer choose. A writer may
     * correct a type, but no text becomes anything else.
     *
     * @param path the path
     * @param edited the parts of the other file
     * @return whether they do
     */
    public boolean sameValues(String path, Parts edited) {
        var before = values.getOrDefault(path, List.of());
        var after = edited.values.getOrDefault(path, List.of());
        if (before.size() != after.size()) {
            return false;
        }
        for (var i = 0; i < before.size(); i++) {
            if (!before.get(i).value.equals(after.get(i).value) || before.get(i).text && !after.get(i).text) {
                return false;
            }
        }
        return true;
    }

    /** {@return how many entries of a path are malformed, by path, for the paths that have any} */
    public Map<String, Integer> malformed() {
        return malformed;
    }

    /** {@return no parts} */
    static Parts none() {
        return new Parts();
    }

    /** {@return the digests of the parts at each path, in file order} */
    public Map<String, List<String>> all() {
        return parts;
    }

    /**
     * Compares the parts of two files.
     *
     * @param after the parts of the other file
     * @return the paths whose parts are not the same, with what happened: {@code lost}, {@code new}, {@code changed} or
     *         {@code reordered}
     */
    public Map<String, String> differences(Parts after) {
        var differences = new TreeMap<String, String>();
        for (var path : parts.keySet()) {
            var here = parts.get(path);
            var there = after.parts.getOrDefault(path, List.of());
            if (here.equals(there)) {
                continue;
            }
            var sorted = here.stream().sorted().toList();
            differences.put(path, there.size() < here.size() ? "lost " + (here.size() - there.size()) + " of "
                    + here.size() : there.size() > here.size() ? "new" : sorted.equals(there.stream().sorted().toList())
                    ? "reordered" : "changed");
        }
        after.parts.keySet().stream().filter(path -> !parts.containsKey(path))
                .forEach(path -> differences.put(path, "new"));
        return differences;
    }

    private void add(String path, byte[] data) {
        add(path, data, 0, data.length);
    }

    private void add(String path, byte[] data, int from, int to) {
        parts.computeIfAbsent(path, key -> new ArrayList<>()).add(digest(data, from, to));
    }

    /** The value of an entry, and whether its type is that of a text. */
    private record Said(boolean text, String value) {
    }

    /** What an entry says, however it is written. */
    private static String said(Entry entry) {
        if (entry.type == 3 || entry.type == 4) {
            var data = ByteBuffer.wrap(entry.value).order(entry.order);
            var numbers = new StringBuilder();
            while (data.remaining() >= (entry.type == 3 ? 2 : 4)) {
                numbers.append(entry.type == 3 ? data.getShort() & 0xFFFF : data.getInt() & 0xFFFFFFFFL).append(' ');
            }
            return numbers.toString();
        }
        var length = entry.value.length;
        // Exif fills a text that is not known with spaces
        while (length > 0 && (entry.value[length - 1] == 0 || entry.type == 2 && entry.value[length - 1] == ' ')) {
            length--;
        }
        return digest(entry.value, 0, length);
    }

    private static String digest(byte[] data, int from, int to) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(data, from, to - from);
            return (to - from) + ":" + HexFormat.of().formatHex(digest.digest(), 0, 8);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private void walk(String prefix, byte[] file) {
        var text = new String(file, 0, Math.min(16, file.length), StandardCharsets.ISO_8859_1);
        if (text.startsWith("\u00FF\u00D8")) {
            jpeg(prefix + "jpeg", file);
        } else if (text.startsWith("\u0089PNG")) {
            png(prefix + "png", file);
        } else if (text.startsWith("GIF8")) {
            gif(prefix + "gif", file);
        } else if (text.startsWith("II*\0") || text.startsWith("MM\0*")) {
            tiff(prefix + "tiff", file, 0, file.length);
        } else if (text.startsWith("RIFF") || text.startsWith("RF64") || text.startsWith("FORM")) {
            riff(prefix, file);
        } else if (text.startsWith("ftyp", 4) || text.startsWith("JXL ", 4) || text.startsWith("moov", 4)
                || text.startsWith("wide", 4) || text.startsWith("mdat", 4) || text.startsWith("free", 4)) {
            boxes(prefix, file);
        } else if (text.startsWith("\u001A\u0045\u00DF\u00A3")) {
            elements(prefix, file, 0, file.length);
        } else if (text.startsWith("OggS")) {
            ogg(prefix + "ogg", file);
        } else if (text.startsWith("caff")) {
            caf(prefix + "caf", file);
        } else if (text.startsWith("BM")) {
            bmp(prefix + "bmp", file);
        } else if (text.startsWith("\0\0\1\0") || text.startsWith("\0\0\2\0")) {
            icon(prefix + "ico", file);
        } else if (text.startsWith("G") && file.length % 188 == 0) {
            transport(prefix + "ts", file);
        } else {
            tagged(prefix, file);
        }
    }

    // ---- JPEG

    private void jpeg(String prefix, byte[] file) {
        add(prefix + "/SOI", file, 0, 2);
        var at = 2;
        while (true) {
            if (at + 2 > file.length || (file[at] & 0xFF) != 0xFF) {
                throw new IllegalArgumentException("no marker at " + at + " of the JPEG");
            }
            var marker = file[at + 1] & 0xFF;
            if (marker == 0xFF) {
                at++;
                continue;
            }
            if (marker == 0xD9) {
                at += 2;
                break;
            }
            var length = u16(file, at + 2);
            var from = at + 4;
            var end = at + 2 + length;
            var name = prefix + "/" + (marker >= 0xE0 && marker <= 0xEF ? "APP" + (marker - 0xE0) : marker == 0xFE
                    ? "COM" : String.format("%02X", marker));
            if (marker == 0xE1 && starts(file, from, "Exif\0\0")) {
                tiff(name + " Exif", file, from + 6, end);
            } else if (marker == 0xE2 && starts(file, from, "MPF\0")) {
                multiPicture(prefix, file, from + 4, end);
            } else if (marker == 0xED && starts(file, from, "Photoshop 3.0\0")) {
                resources(name + " Photoshop", file, from + 14, end);
            } else {
                add(name + (marker >= 0xE0 && marker <= 0xEF ? " " + identifier(file, from, end) : ""), file, from, end);
            }
            at = end;
            if (marker == 0xDA) {
                var scan = at;
                while (at + 1 < file.length && !((file[at] & 0xFF) == 0xFF && file[at + 1] != 0
                        && (file[at + 1] & 0xF8) != 0xD0)) {
                    at++;
                }
                if (at + 1 >= file.length) {
                    // a file that ends inside its scan has no end of image and nothing after it
                    add(prefix + "/scan", file, scan, file.length);
                    return;
                }
                add(prefix + "/scan", file, scan, at);
            }
        }
        trailer(prefix, file, at);
    }

    /** Splits what follows the end of an image: further images, then anything else. */
    private void trailer(String prefix, byte[] file, int from) {
        if (from >= file.length) {
            return;
        }
        if (starts(file, from, "\u00FF\u00D8\u00FF")) {
            jpeg(prefix + "/next", Arrays.copyOfRange(file, from, file.length));
        } else {
            add(prefix + "/trailer", file, from, file.length);
        }
    }

    /** The index of a multi-picture file: its entries stand for the images they locate. */
    private void multiPicture(String prefix, byte[] file, int from, int end) {
        for (var entry : directories(file, from, end)) {
            if (entry.tag != 0xB002) {
                add(prefix + "/MPF/" + entry.name(), entry.value);
                continue;
            }
            for (var at = 0; at + 16 <= entry.value.length; at += 16) {
                var values = ByteBuffer.wrap(entry.value).order(entry.order);
                var size = values.getInt(at + 4);
                var offset = values.getInt(at + 8);
                add(prefix + "/MPF/kind", entry.value, at, at + 4);
                if (offset != 0) {
                    var start = from + offset;
                    var whole = size > 4 && start > 0 && start + size <= file.length;
                    // the image is a part of its own: here it only matters that the entry still finds one
                    add(prefix + "/MPF/image " + at / 16, (whole && starts(file, start, "\u00FF\u00D8\u00FF")
                            ? "found" : "not found").getBytes(StandardCharsets.US_ASCII));
                }
            }
        }
    }

    private void resources(String prefix, byte[] file, int from, int end) {
        var at = from;
        while (at + 12 <= end && starts(file, at, "8BIM")) {
            var id = u16(file, at + 4);
            var name = 1 + (file[at + 6] & 0xFF);
            var data = at + 6 + name + (name & 1);
            var size = u32(file, data);
            add(String.format("%s/%04X", prefix, id), file, data + 4, Math.min(end, data + 4 + size));
            at = data + 4 + size + (size & 1);
        }
        if (at < end) {
            add(prefix + "/rest", file, at, end);
        }
    }

    // ---- TIFF

    /**
     * An entry of a directory: its value, or what it locates. It is malformed if its type is none of TIFF 6.0 and of the
     * two that later standards add, or if its value ends after the block.
     */
    private record Entry(String directory, int tag, int type, long count, byte[] value, int at, ByteOrder order,
                         boolean malformed) {
        String name() {
            return directory + "/" + String.format("%04X", tag);
        }
    }

    private static final int[] SIZES = {0, 1, 1, 2, 4, 8, 1, 1, 2, 4, 8, 4, 8, 4, 0, 0, 8, 8, 8};

    /** The entries that locate a directory, by the name of that directory. */
    private static final Map<Integer, String> DIRECTORIES = Map.of(0x8769, "Exif", 0x8825, "GPS", 0xA005, "Interop",
            0x014A, "Sub");

    /** The entries whose values are the positions of data, with the entries that hold the lengths. */
    private static final Map<Integer, Integer> LOCATED = Map.of(0x0111, 0x0117, 0x0144, 0x0145, 0x0201, 0x0202, 0x0120,
            0x0121);

    private void tiff(String prefix, byte[] file, int from, int end) {
        var entries = directories(file, from, end);
        var lengths = new HashMap<String, byte[]>();
        entries.forEach(entry -> lengths.put(entry.name(), entry.value));
        for (var entry : entries) {
            var name = prefix + "/" + entry.name();
            if (entry.malformed) {
                malformed.merge(name, 1, Integer::sum);
            }
            if (LOCATED.containsKey(entry.tag) && lengths.containsKey(entry.directory + "/"
                    + String.format("%04X", LOCATED.get(entry.tag)))) {
                var sizes = numbers(lengths.get(entry.directory + "/" + String.format("%04X", LOCATED.get(entry.tag))),
                        entry.order);
                var offsets = numbers(entry.value, entry.order);
                for (var i = 0; i < Math.min(sizes.length, offsets.length); i++) {
                    var start = from + offsets[i];
                    if (start < from || start + sizes[i] > end) {
                        add(name + " data", "outside".getBytes(StandardCharsets.US_ASCII));
                    } else {
                        add(name + " data", file, (int) start, (int) (start + sizes[i]));
                    }
                }
            } else if (!DIRECTORIES.containsKey(entry.tag)) {
                values.computeIfAbsent(name, key -> new ArrayList<>()).add(new Said(entry.type == 2, said(entry)));
                add(name, (entry.type + "x" + entry.count + "=" + HexFormat.of().formatHex(entry.value))
                        .getBytes(StandardCharsets.US_ASCII));
                if (entry.tag == 0x927C) {
                    // the offsets inside a maker note count from the start of the block, so it must not move
                    add(name + " position", Integer.toString(entry.at).getBytes(StandardCharsets.US_ASCII));
                }
            }
        }
    }

    /**
     * Returns the entry of a tag of a TIFF structure.
     *
     * @param tiff the bytes that hold the structure
     * @param from its start
     * @param directory the directory: {@code IFD0}, {@code IFD0-GPS}, {@code IFD0-Exif} and so on
     * @param tag the tag
     * @return where the value starts and ends in {@code tiff}, or {@code null}
     */
    public static int[] locate(byte[] tiff, int from, String directory, int tag) {
        var located = locateAll(tiff, from, directory, tag);
        return located.isEmpty() ? null : located.getFirst();
    }

    /** {@return where the value of every entry of a tag starts and ends, as {@link #locate} gives that of the first} */
    public static List<int[]> locateAll(byte[] tiff, int from, String directory, int tag) {
        return directories(tiff, from, tiff.length).stream().filter(entry -> entry.directory.equals(directory)
                && entry.tag == tag).map(entry -> new int[]{from + entry.at, from + entry.at + entry.value.length})
                .toList();
    }

    private static List<Entry> directories(byte[] file, int from, int end) {
        var entries = new ArrayList<Entry>();
        var order = starts(file, from, "II") ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN;
        var data = ByteBuffer.wrap(file, from, end - from).slice().order(order);
        if (data.limit() < 8) {
            return entries;
        }
        var next = data.getInt(4);
        for (var index = 0; next != 0 && index < 64; index++) {
            next = directory(data, next, "IFD" + index, order, entries);
        }
        return entries;
    }

    private static int directory(ByteBuffer data, int at, String name, ByteOrder order, List<Entry> entries) {
        if (at < 8 || at + 2 > data.limit() || name.length() > 60) {
            return 0;
        }
        var count = data.getShort(at) & 0xFFFF;
        for (var i = 0; i < count; i++) {
            var entry = at + 2 + 12 * i;
            if (entry + 12 > data.limit()) {
                return 0;
            }
            var tag = data.getShort(entry) & 0xFFFF;
            var type = data.getShort(entry + 2) & 0xFFFF;
            var values = data.getInt(entry + 4) & 0xFFFFFFFFL;
            var size = type < SIZES.length ? SIZES[type] * values : 0;
            var start = size <= 4 ? entry + 8 : data.getInt(entry + 8) & 0xFFFFFFFFL;
            var malformed = type == 0 || type > 13 || start + size > data.limit();
            if (start + size > data.limit()) {
                // the value is not in the file: the entry itself is the part
                start = entry;
                size = 12;
            }
            var value = new byte[(int) size];
            data.get((int) start, value);
            entries.add(new Entry(name, tag, type, values, value, (int) start, order, malformed));
            if (DIRECTORIES.containsKey(tag) && (type == 4 || type == 13)) {
                var located = numbers(value, order);
                for (var j = 0; j < located.length; j++) {
                    directory(data, (int) located[j], name + "-" + DIRECTORIES.get(tag) + (j == 0 ? "" : j), order,
                            entries);
                }
            }
        }
        var link = at + 2 + 12 * count;
        return link + 4 > data.limit() ? 0 : data.getInt(link);
    }

    /** Returns the values of an entry of 16-bit or 32-bit numbers, told apart by the caller's use: counts of bytes. */
    private static long[] numbers(byte[] value, ByteOrder order) {
        var data = ByteBuffer.wrap(value).order(order);
        if (value.length == 2) {
            return new long[]{data.getShort(0) & 0xFFFF};
        }
        var numbers = new long[value.length / 4];
        for (var i = 0; i < numbers.length; i++) {
            numbers[i] = data.getInt(4 * i) & 0xFFFFFFFFL;
        }
        return numbers;
    }

    // ---- chunks

    private void png(String prefix, byte[] file) {
        var at = 8;
        while (at + 12 <= file.length) {
            var size = u32(file, at);
            var type = latin(file, at + 4, 4);
            var end = at + 8 + size;
            var name = prefix + "/" + type;
            if (type.equals("eXIf")) {
                tiff(name, file, at + 8, end);
            } else {
                add(name + (type.equals("tEXt") || type.equals("zTXt") || type.equals("iTXt") ? " "
                        + identifier(file, at + 8, end) : ""), file, at + 8, end);
            }
            at = end + 4;
        }
        if (at < file.length) {
            add(prefix + "/trailer", file, at, file.length);
        }
    }

    private void riff(String prefix, byte[] file) {
        var little = !starts(file, 0, "FORM");
        var form = prefix + latin(file, 8, 4).trim();
        var at = 12;
        while (at + 8 <= file.length) {
            var type = latin(file, at, 4);
            var size = little ? Integer.reverseBytes(u32(file, at + 4)) : u32(file, at + 4);
            var end = size < 0 || (long) at + 8 + size > file.length ? file.length : at + 8 + size;
            var name = form + "/" + type.trim();
            if (type.equals("LIST")) {
                name += " " + latin(file, at + 8, 4);
                for (var item = at + 12; item + 8 <= end; ) {
                    var length = Integer.reverseBytes(u32(file, item + 4));
                    add(name + "/" + latin(file, item, 4), file, item + 8, Math.min(end, item + 8 + length));
                    item += 8 + length + (length & 1);
                }
            } else if (type.equals("EXIF")) {
                tiff(name, file, at + 8 + (starts(file, at + 8, "Exif\0\0") ? 6 : 0), end);
            } else if (type.equalsIgnoreCase("id3 ")) {
                id3(name, Arrays.copyOfRange(file, at + 8, end));
            } else {
                add(name, file, at + 8, end);
            }
            at = end + (end - at & 1);
        }
        if (at < file.length) {
            add(form + "/trailer", file, at, file.length);
        }
    }

    private void caf(String prefix, byte[] file) {
        add(prefix + "/header", file, 0, 8);
        var at = 8;
        while (at + 12 <= file.length) {
            var size = ByteBuffer.wrap(file).getLong(at + 4);
            var end = size < 0 ? file.length : (int) Math.min(file.length, at + 12 + size);
            add(prefix + "/" + latin(file, at, 4), file, at + 12, end);
            at = end;
        }
    }

    private void gif(String prefix, byte[] file) {
        var tables = (file[10] & 0x80) != 0 ? 3 << (file[10] & 7) + 1 : 0;
        // the version says no more than which blocks may follow
        add(prefix + "/version", file, 0, 6);
        add(prefix + "/screen", file, 6, 13 + tables);
        var at = 13 + tables;
        while (at < file.length && file[at] != 0x3B) {
            var start = at;
            String name;
            if (file[at] == 0x2C) {
                name = "image";
                at += 10 + ((file[at + 9] & 0x80) != 0 ? 3 << (file[at + 9] & 7) + 1 : 0) + 1;
            } else if (file[at] == 0x21) {
                name = String.format("%02X", file[at + 1] & 0xFF);
                if (name.equals("FF")) {
                    name += " " + latin(file, at + 3, 11);
                }
                at += 2;
                if (name.startsWith("FF XMP DataXMP")) {
                    // the packet is not in sub-blocks: a trailer of 258 bytes ends it for readers that expect them
                    at += 12;
                    while (!(file[at] == 1 && (file[at + 1] & 0xFF) == 0xFF && (file[at + 2] & 0xFF) == 0xFE)) {
                        at++;
                    }
                    at += 258;
                    add(prefix + "/" + name, file, start, at);
                    continue;
                }
            } else {
                throw new IllegalArgumentException("no block at " + at + " of the GIF");
            }
            while (file[at] != 0) {
                at += 1 + (file[at] & 0xFF);
            }
            at++;
            add(prefix + "/" + name, file, start, at);
        }
        if (at + 1 < file.length) {
            add(prefix + "/trailer", file, at + 1, file.length);
        }
    }

    private void bmp(String prefix, byte[] file) {
        var data = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN);
        var pixels = data.getInt(10);
        var header = data.getInt(14);
        add(prefix + "/geometry", file, 18, 38);
        add(prefix + "/density", file, 38, 46);
        add(prefix + "/colors", file, 46, 54);
        if (header >= 124) {
            var profile = data.getInt(14 + 112);
            var size = data.getInt(14 + 116);
            if (size > 0) {
                add(prefix + "/profile", file, 14 + profile, 14 + profile + size);
            }
        }
        // the size may be left out of uncompressed pixels
        add(prefix + "/pixels", file, pixels, data.getInt(34) == 0 ? data.getInt(2) : pixels + data.getInt(34));
    }

    private void icon(String prefix, byte[] file) {
        var data = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN);
        for (var i = 0; i < data.getShort(4); i++) {
            var entry = 6 + 16 * i;
            var start = data.getInt(entry + 12);
            add(prefix + "/entry", file, entry, entry + 8);
            add(prefix + "/image", file, start, start + data.getInt(entry + 8));
        }
    }

    // ---- ISO base media

    private static final Set<String> CONTAINERS = Set.of("moov", "trak", "mdia", "minf", "dinf", "stbl", "edts", "udta",
            "mvex", "moof", "traf", "iprp", "ipco", "ilst", "tref", "gmhd", "mfra");

    private void boxes(String prefix, byte[] file) {
        boxes(prefix, file, 0, file.length);
        items(prefix, file);
    }

    private void boxes(String prefix, byte[] file, int from, int to) {
        var at = from;
        while (at + 8 <= to) {
            long size = u32(file, at) & 0xFFFFFFFFL;
            var type = latin(file, at + 4, 4);
            var header = 8;
            if (size == 1) {
                size = ByteBuffer.wrap(file).getLong(at + 8);
                header = 16;
            } else if (size == 0) {
                size = to - at;
            }
            if (size < header || at + size > to) {
                break;
            }
            var end = (int) (at + size);
            var body = at + header;
            var name = prefix + (prefix.isEmpty() || prefix.endsWith("/") ? "" : "/") + type;
            if (CONTAINERS.contains(type) || prefix.endsWith("/ilst")) {
                if (type.equals("trak")) {
                    name += track(file, body, end);
                }
                boxes(name, file, body, end);
            } else if (type.equals("meta")) {
                // QuickTime's has no version and flags
                boxes(name, file, starts(file, body + 4, "hdlr") ? body : body + 4, end);
            } else if (type.equals("mvhd")) {
                // without the identifier for the next track, the last field, which only has to be free
                add(name, file, at + 4, end - 4);
            } else if (type.equals("tfhd") && (file[body + 3] & 1) != 0) {
                // without the position of the fragment's data, which ffprobe follows to the packets
                add(name, file, body, body + 8);
                add(name, file, body + 16, end);
            } else if (!type.equals("Exif")) {
                add(name, file, type.equals("mdat") ? body : at + 4, end);
            } else {
                tiff(name, file, body + 4 + u32(file, body), end);
            }
            at = end;
        }
        // four zero bytes end the user data of a QuickTime movie
        if (at < to && !(prefix.endsWith("udta") && to - at == 4 && u32(file, at) == 0)) {
            add(prefix + "/rest", file, at, to);
        }
    }

    private static String track(byte[] file, int from, int to) {
        for (var at = from; at + 28 <= to; at += Math.max(8, u32(file, at))) {
            if (starts(file, at + 4, "tkhd")) {
                return " " + u32(file, at + (file[at + 8] == 1 ? 28 : 20));
            }
        }
        return "";
    }

    /** Lists the items of a HEIF file with the bytes their locations give. */
    private void items(String prefix, byte[] file) {
        var meta = find(file, 0, file.length, "meta");
        if (meta == null) {
            return;
        }
        var info = find(file, meta[0] + 4, meta[1], "iinf");
        var locations = find(file, meta[0] + 4, meta[1], "iloc");
        if (info == null || locations == null) {
            return;
        }
        var data = find(file, meta[0] + 4, meta[1], "idat");
        var types = new LinkedHashMap<Integer, String>();
        var version = file[info[0]];
        for (var at = info[0] + (version == 0 ? 6 : 8); at + 8 <= info[1]; at += u32(file, at)) {
            var wide = file[at + 8] == 3;
            var id = wide ? u32(file, at + 12) : u16(file, at + 12);
            types.put(id, file[at + 8] < 2 ? "item" : latin(file, at + (wide ? 18 : 16), 4));
        }
        var at = locations[0];
        version = file[at];
        var offsetSize = (file[at + 4] & 0xFF) >> 4;
        var lengthSize = file[at + 4] & 15;
        var baseSize = (file[at + 5] & 0xFF) >> 4;
        var indexSize = version == 0 ? 0 : file[at + 5] & 15;
        var count = version < 2 ? u16(file, at + 6) : u32(file, at + 6);
        at += version < 2 ? 8 : 10;
        for (var i = 0; i < count; i++) {
            var id = version < 2 ? u16(file, at) : u32(file, at);
            at += version < 2 ? 2 : 4;
            var method = version == 0 ? 0 : u16(file, at) & 15;
            at += version == 0 ? 2 : 4;
            var base = sized(file, at, baseSize);
            at += baseSize;
            var extents = u16(file, at);
            at += 2;
            var bytes = new java.io.ByteArrayOutputStream();
            for (var j = 0; j < extents; j++) {
                at += indexSize;
                var start = base + sized(file, at, offsetSize) + (method == 1 && data != null ? data[0] : 0);
                at += offsetSize;
                var length = sized(file, at, lengthSize);
                at += lengthSize;
                if (method > 1 || start < 0 || start + length > file.length) {
                    bytes.writeBytes("outside".getBytes(StandardCharsets.US_ASCII));
                } else {
                    bytes.write(file, (int) start, (int) length);
                }
            }
            var type = types.getOrDefault(id, "none");
            var item = bytes.toByteArray();
            // identifiers may be given again: items of a type are told apart by their order
            if (type.equals("Exif") && item.length > 12) {
                tiff(prefix + "item Exif", item, 4 + u32(item, 0), item.length);
            } else {
                add(prefix + "item " + type, item);
            }
        }
    }

    private static int[] find(byte[] file, int from, int to, String wanted) {
        for (var at = from; at + 8 <= to; ) {
            long size = u32(file, at) & 0xFFFFFFFFL;
            var header = 8;
            if (size == 1) {
                size = ByteBuffer.wrap(file).getLong(at + 8);
                header = 16;
            } else if (size == 0) {
                size = to - at;
            }
            if (size < header || at + size > to) {
                return null;
            }
            if (starts(file, at + 4, wanted)) {
                return new int[]{at + header, (int) (at + size)};
            }
            at += (int) size;
        }
        return null;
    }

    private static long sized(byte[] file, int at, int size) {
        return switch (size) {
            case 0 -> 0;
            case 4 -> u32(file, at) & 0xFFFFFFFFL;
            case 8 -> ByteBuffer.wrap(file).getLong(at);
            default -> throw new IllegalArgumentException("a field of " + size + " bytes");
        };
    }

    // ---- Matroska

    /** The master elements the walk opens, by identifier, with the names of the Matroska specification. */
    private static final Map<Integer, String> MASTERS = Map.ofEntries(Map.entry(0x1A45DFA3, "EBML"),
            Map.entry(0x18538067, "Segment"), Map.entry(0x1549A966, "Info"), Map.entry(0x1654AE6B, "Tracks"),
            Map.entry(0xAE, "Track"), Map.entry(0xE0, "Video"), Map.entry(0xE1, "Audio"), Map.entry(0x55B0, "Color"),
            Map.entry(0x1254C367, "Tags"), Map.entry(0x7373, "Tag"), Map.entry(0x63C0, "Targets"),
            Map.entry(0x67C8, "Simple"), Map.entry(0x1043A770, "Chapters"), Map.entry(0x45B9, "Edition"),
            Map.entry(0xB6, "Chapter"), Map.entry(0x80, "Display"), Map.entry(0x1941A469, "Attachments"),
            Map.entry(0x61A7, "File"), Map.entry(0x1C53BB6B, "Cues"), Map.entry(0xBB, "Point"),
            Map.entry(0xB7, "Positions"), Map.entry(0x114D9B74, "SeekHead"), Map.entry(0x4DBB, "Seek"));

    /** The elements whose value is the position of another element, counted from the start of the segment's data. */
    private static final Set<Integer> POSITIONS = Set.of(0xF1, 0x53AC);

    /** The elements worth a name in a report. */
    private static final Map<Integer, String> ELEMENTS = Map.of(0x1F43B675, "Cluster", 0xF1, "ClusterPosition",
            0x53AC, "SeekPosition", 0xEC, "Void", 0xBF, "CRC-32", 0x7BA9, "Title", 0x22B59C, "Language", 0x88,
            "FlagDefault", 0x536E, "Name", 0x4487, "String");

    private void elements(String prefix, byte[] file, int from, int to) {
        var at = from;
        while (at < to) {
            var idLength = Integer.numberOfLeadingZeros(file[at] & 0xFF) - 23;
            var id = (int) number(file, at, idLength);
            var sizeAt = at + idLength;
            var sizeLength = Integer.numberOfLeadingZeros(file[sizeAt] & 0xFF) - 23;
            var size = number(file, sizeAt, sizeLength) & (1L << 7 * sizeLength) - 1;
            var body = sizeAt + sizeLength;
            // all ones is an unknown size, which only the last element of a stream has here
            var end = size == (1L << 7 * sizeLength) - 1 ? to : (int) Math.min(to, body + size);
            var master = MASTERS.get(id);
            var name = prefix + (prefix.isEmpty() ? "" : "/") + (master != null ? master : ELEMENTS.getOrDefault(id,
                    Integer.toHexString(id)));
            if (id == 0x18538067) {
                segment = body;
            }
            if (POSITIONS.contains(id)) {
                // the element it finds, not where: a stale position finds something else
                var target = segment + number(file, body, end - body);
                add(name, (target + 4 <= file.length ? Long.toHexString(number(file, (int) target, 4)) : "outside")
                        .getBytes(StandardCharsets.US_ASCII));
            } else if ((id == 0x447A || id == 0x447B) && latin(file, body, end - body).equals("und")
                    || id == 0x4484 && number(file, body, end - body) == 1
                    || id == 0x68CA && number(file, body, end - body) == 50) {
                // the default values of a tag (RFC 9559, 5.1.8): written or not, they say the same
                at = end;
                continue;
            } else if (master == null) {
                add(name, file, body, end);
            } else {
                if (id == 0x61A7) {
                    var title = find(file, body, end, 0x466E);
                    name += title == null ? "" : " " + new String(file, title[0], title[1] - title[0], StandardCharsets.UTF_8);
                } else if (id == 0xAE) {
                    name += " " + trackNumber(file, body, end);
                } else if (id == 0x7373) {
                    name += target(file, body, end);
                } else if (id == 0x67C8) {
                    name += " " + tagName(file, body, end);
                }
                elements(name, file, body, end);
            }
            at = end;
        }
    }

    private static String trackNumber(byte[] file, int from, int to) {
        var at = find(file, from, to, 0xD7);
        return at == null ? "" : Long.toString(number(file, at[0], at[1] - at[0]));
    }

    /** Returns what a tag is about: the identifier of a track or a chapter, or nothing for the file. */
    private static String target(byte[] file, int from, int to) {
        var targets = find(file, from, to, 0x63C0);
        for (var id : new int[]{0x63C5, 0x63C4, 0x63C9, 0x63C6}) {
            var at = targets == null ? null : find(file, targets[0], targets[1], id);
            if (at != null) {
                return " " + Long.toHexString(number(file, at[0], at[1] - at[0]));
            }
        }
        return "";
    }

    private static String tagName(byte[] file, int from, int to) {
        var at = find(file, from, to, 0x45A3);
        return at == null ? "" : new String(file, at[0], at[1] - at[0], StandardCharsets.UTF_8);
    }

    private static int[] find(byte[] file, int from, int to, int wanted) {
        for (var at = from; at < to; ) {
            var idLength = Integer.numberOfLeadingZeros(file[at] & 0xFF) - 23;
            var sizeLength = Integer.numberOfLeadingZeros(file[at + idLength] & 0xFF) - 23;
            var body = at + idLength + sizeLength;
            var end = body + (int) (number(file, at + idLength, sizeLength) & (1L << 7 * sizeLength) - 1);
            if (number(file, at, idLength) == wanted) {
                return new int[]{body, end};
            }
            at = end;
        }
        return null;
    }

    private static long number(byte[] file, int at, int length) {
        var number = 0L;
        for (var i = 0; i < length; i++) {
            number = number << 8 | file[at + i] & 0xFF;
        }
        return number;
    }

    // ---- audio files

    private void ogg(String prefix, byte[] file) {
        var packets = new LinkedHashMap<Integer, java.io.ByteArrayOutputStream>();
        var counts = new HashMap<Integer, Integer>();
        // for each stream of FLAC, which of its metadata blocks, each a packet of its own, says it is the last (RFC 9639, 10.1)
        var blocks = new HashMap<Integer, StringBuilder>();
        var at = 0;
        while (at + 27 <= file.length && starts(file, at, "OggS")) {
            var serial = u32(file, at + 14);
            var segments = file[at + 26] & 0xFF;
            var body = at + 27 + segments;
            // the granule position times the packets that end on the page
            add(prefix + "/granules", file, at + 6, at + 14);
            for (var i = 0; i < segments; i++) {
                var length = file[at + 27 + i] & 0xFF;
                var packet = packets.computeIfAbsent(serial, key -> new java.io.ByteArrayOutputStream());
                packet.write(file, body, length);
                body += length;
                if (length < 255) {
                    var bytes = packet.toByteArray();
                    packets.remove(serial);
                    var number = counts.merge(serial, 1, Integer::sum);
                    // no block has the type 127, so 0xFF starts the first frame, whatever the flags of the blocks say
                    var flags = blocks.get(serial);
                    if (flags != null && bytes.length >= 4 && bytes[0] != -1) {
                        flags.append(bytes[0] < 0 ? '1' : '0');
                        var type = bytes[0] & 0x7F;
                        if (type == 4) {
                            fields(prefix + "/vorbis", bytes, 4, bytes.length);
                        } else {
                            add(prefix + "/flac/block " + type, bytes, 4, bytes.length);
                        }
                        continue;
                    }
                    if (flags != null) {
                        last(prefix, blocks.remove(serial));
                    }
                    if (number == 1 && starts(bytes, 1, "FLAC")) {
                        blocks.put(serial, new StringBuilder());
                    }
                    comments(prefix + (number <= 3 && header(bytes) ? "/" + identifier(bytes, header(bytes)
                            && bytes[0] < 0x20 ? 1 : 0, bytes.length) : "/audio"), bytes);
                }
            }
            at = body;
        }
        blocks.values().forEach(flags -> last(prefix, flags));
        if (at < file.length) {
            add(prefix + "/trailer", file, at, file.length);
        }
    }

    /** Lists whether the last metadata block, and no other, says it is the last, however many blocks there are. */
    private void last(String prefix, CharSequence flags) {
        add(prefix + "/flac/last-block flag", (java.util.regex.Pattern.matches("0*1", flags) ? "on the last block only" : "wrong: "
                + flags).getBytes(StandardCharsets.UTF_8));
    }

    private static boolean header(byte[] packet) {
        return starts(packet, 0, "Opus") || starts(packet, 1, "vorbis") || starts(packet, 1, "FLAC");
    }

    /** Lists the fields of a Vorbis comment packet, or the packet. */
    private void comments(String name, byte[] packet) {
        var from = starts(packet, 0, "OpusTags") ? 8 : starts(packet, 0, "\u0003vorbis") ? 7 : -1;
        if (from < 0) {
            add(name, packet);
        } else {
            fields(name, packet, from, packet.length);
        }
    }

    private void fields(String name, byte[] data, int from, int to) {
        var little = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        var at = from + 4 + little.getInt(from);
        add(name + "/vendor", data, from + 4, at);
        var count = little.getInt(at);
        at += 4;
        for (var i = 0; i < count; i++) {
            var length = little.getInt(at);
            var text = new String(data, at + 4, length, StandardCharsets.UTF_8);
            add(name + "/" + text.substring(0, Math.max(0, text.indexOf('='))).toUpperCase(java.util.Locale.ROOT), data,
                    at + 4 + Math.max(0, text.indexOf('=')), at + 4 + length);
            at += 4 + length;
        }
    }

    /** A stream of frames with tags around it, or a FLAC file. */
    private void tagged(String prefix, byte[] file) {
        var at = 0;
        var end = file.length;
        while (starts(file, at, "ID3")) {
            var size = 10 + synchsafe(file, at + 6);
            id3(prefix + "id3v2", Arrays.copyOfRange(file, at, at + size));
            at += size;
        }
        if (end - at >= 128 && starts(file, end - 128, "TAG")) {
            add(prefix + "id3v1", file, end - 128, end);
            end -= 128;
        }
        if (end - at >= 32 && starts(file, end - 32, "APETAGEX")) {
            var size = Integer.reverseBytes(u32(file, end - 20));
            var start = end - size;
            for (var item = start; item + 8 < end - 32; ) {
                var length = Integer.reverseBytes(u32(file, item));
                var key = identifier(file, item + 8, end);
                add(prefix + "ape/" + key, file, item + 8 + key.length() + 1, item + 9 + key.length() + length);
                item += 9 + key.length() + length;
            }
            end = starts(file, start - 32, "APETAGEX") ? start - 32 : start;
        }
        if (starts(file, at, "fLaC")) {
            at += 4;
            for (var last = false; !last; ) {
                last = file[at] < 0;
                var type = file[at] & 0x7F;
                var size = u32(file, at) & 0xFFFFFF;
                if (type == 4) {
                    fields(prefix + "flac/comment", file, at + 4, at + 4 + size);
                } else {
                    add(prefix + "flac/block " + type, file, at + 4, at + 4 + size);
                }
                at += 4 + size;
            }
        }
        if (at == 0 && end == file.length && (file[0] & 0xFF) != 0xFF && !starts(file, 0, "\u000B\u0077")
                && !starts(file, 0, "#!AMR")) {
            throw new IllegalArgumentException("an unknown format: " + HexFormat.of().formatHex(file, 0,
                    Math.min(8, file.length)));
        }
        add(prefix + "frames", file, at, end);
    }

    private void id3(String prefix, byte[] tag) {
        if (!starts(tag, 0, "ID3") || tag[3] < 3) {
            add(prefix, tag);
            return;
        }
        add(prefix + "/version", tag, 3, 5);
        var end = Math.min(tag.length, 10 + synchsafe(tag, 6));
        for (var at = 10; at + 10 <= end && tag[at] != 0; ) {
            var size = tag[3] == 4 ? synchsafe(tag, at + 4) : u32(tag, at + 4);
            add(prefix + "/" + latin(tag, at, 4), tag, at + 10, Math.min(end, at + 10 + size));
            at += 10 + size;
        }
    }

    /** Lists the packets of each PID of a transport stream, without the counters and the stuffing. */
    private void transport(String prefix, byte[] file) {
        for (var at = 0; at < file.length; at += 188) {
            var pid = u16(file, at + 1) & 0x1FFF;
            add(String.format("%s/%04X", prefix, pid), file, at + 4, at + 188);
        }
    }

    // ---- bytes

    private static int synchsafe(byte[] data, int at) {
        return data[at] << 21 | data[at + 1] << 14 | data[at + 2] << 7 | data[at + 3];
    }

    private static boolean starts(byte[] data, int at, String text) {
        if (at < 0 || at + text.length() > data.length) {
            return false;
        }
        for (var i = 0; i < text.length(); i++) {
            if ((data[at + i] & 0xFF) != text.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static String latin(byte[] data, int at, int length) {
        return new String(data, at, length, StandardCharsets.ISO_8859_1);
    }

    /** Returns the text up to a zero byte, as segments and chunks name their contents. */
    private static String identifier(byte[] data, int from, int to) {
        var end = from;
        while (end < to && end - from < 40 && data[end] >= 0x20 && data[end] < 0x7F) {
            end++;
        }
        return latin(data, from, end - from);
    }

    private static int u16(byte[] data, int at) {
        return (data[at] & 0xFF) << 8 | data[at + 1] & 0xFF;
    }

    private static int u32(byte[] data, int at) {
        return u16(data, at) << 16 | u16(data, at + 2);
    }
}
