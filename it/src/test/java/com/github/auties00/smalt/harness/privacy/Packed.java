package com.github.auties00.smalt.harness.privacy;

import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Planted;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * What a file holds packed, which a search of its bytes does not see: zlib and gzip streams wherever they start (texts
 * and profiles of PNG, frames of ID3, elements of Matroska, the index of old QuickTime files), deflate streams without a
 * header where {@link RawDeflate} says, the {@code brob} boxes of JPEG XL, Base64 and hexadecimal text, and what a format
 * cuts into pieces: extended XMP and unsynchronised ID3 tags.
 *
 * @param parts what was unpacked
 * @param unsearched what was not, because a limit was reached: a case that has any was not searched as a whole
 */
record Packed(List<byte[]> parts, Collection<String> unsearched) {
    /** The rule that nothing packed was left out of a search. */
    static final String WHOLE = "searched-whole";

    /**
     * How often something packed is looked for inside something packed. Base64 in a compressed text in a picture is two;
     * what is found by chance ends long before.
     */
    private static final int DEPTH = 8;

    /** The most that is unpacked of one stream, more than any text or table about a picture has. */
    private static final int LIMIT = 16 << 20;

    /** The most that is unpacked of one file: a small file can hold gigabytes, and the search has one of memory. */
    private static final int TOTAL = 64 << 20;

    /** The shortest text that is decoded: two 32-bit numbers in Base64. */
    private static final int SHORTEST = 11;

    /** The length from which a line of Base64 or of hexadecimal digits goes on in the next one. */
    private static final int LINE = 40;

    /** What was unpacked so far, up to {@link #TOTAL}. */
    private static final class Found {
        private final List<byte[]> all = new ArrayList<>();
        private final Collection<String> unsearched = new TreeSet<>();
        private int left = TOTAL;

        /** {@return how much of the next part is kept} */
        int room() {
            return Math.min(LIMIT, left);
        }

        /** Adds a part, or its start if it is longer than {@link #room}. */
        void add(byte[] part) {
            var room = room();
            if (part.length > room) {
                unsearched.add("more than " + (room < LIMIT ? TOTAL >> 20 : LIMIT >> 20) + " MB unpacked of one "
                        + (room < LIMIT ? "file" : "stream"));
            }
            var kept = part.length > room ? Arrays.copyOf(part, room) : part;
            left -= kept.length;
            if (kept.length > 0) {
                all.add(kept);
            }
        }

        /** {@return whether the limit of the file is reached, so that unpacking more finds nothing} */
        boolean full() {
            return left == 0 && !unsearched.isEmpty();
        }
    }

    /** {@return everything a file holds packed, unpacked, and what is packed inside that} */
    static Packed of(byte[] file) throws IOException {
        var found = new Found();
        var level = List.of(file);
        for (var depth = 0; depth < DEPTH && !level.isEmpty(); depth++) {
            var known = found.all.size();
            for (var data : level) {
                streams(data, found);
                headless(data, found);
                texts(data, found);
                if (depth == 0) {
                    extended(data, found);
                    synchronised(data, found);
                    brotli(data, found);
                }
            }
            level = List.copyOf(found.all.subList(known, found.all.size()));
        }
        if (!level.isEmpty()) {
            found.unsearched.add("packed more than " + DEPTH + " times");
        }
        return new Packed(found.all, found.unsearched);
    }

    /** Unpacks each zlib and gzip stream; the pixels of a PNG are none that hold a place. */
    private static void streams(byte[] file, Found found) throws IOException {
        var pixels = pixels(file);
        var inflater = new Inflater();
        try {
            for (var at = 0; at + 2 < file.length && !found.full(); at++) {
                var head = (file[at] & 0xFF) << 8 | file[at + 1] & 0xFF;
                if (head == 0x1F8B && file[at + 2] == 8) {
                    gzip(file, at, found);
                    continue;
                }
                // deflate, a window of at most 32 KB, no dictionary
                if ((head >> 8 & 0x0F) != 8 || head >> 12 > 7 || (head & 0x20) != 0 || head % 31 != 0) {
                    continue;
                }
                var start = at;
                if (pixels.stream().anyMatch(range -> start >= range[0] && start < range[1])) {
                    continue;
                }
                inflater.reset();
                inflater.setInput(file, at, file.length - at);
                var out = inflated(inflater, found.room());
                if (out != null && out.length >= 8) {
                    found.add(out);
                    at += Math.max(0, (int) Math.min(inflater.getBytesRead(), file.length) - 1);
                }
            }
        } finally {
            inflater.end();
        }
    }

    /**
     * Returns what a stream holds, or null if there is none; one that ends early or has a wrong checksum is one. Of one
     * longer than the room for it, a byte more than fits is returned.
     */
    private static byte[] inflated(Inflater inflater, int room) {
        var out = new ByteArrayOutputStream();
        var buffer = new byte[1 << 13];
        try {
            while (!inflater.finished() && out.size() <= room) {
                var length = inflater.inflate(buffer, 0, Math.min(buffer.length, room + 1 - out.size()));
                if (length == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
                    break;
                }
                out.write(buffer, 0, length);
            }
        } catch (DataFormatException broken) {
            if (!String.valueOf(broken.getMessage()).contains("incorrect data check")) {
                return null;
            }
        }
        return out.toByteArray();
    }

    /** Unpacks a gzip stream (RFC 1952), whose deflate stream starts behind up to four fields. */
    private static void gzip(byte[] file, int at, Found found) {
        var flags = at + 3 < file.length ? file[at + 3] : 0;
        var from = at + 10;
        if ((flags & 4) != 0 && from + 2 <= file.length) {
            from += 2 + (file[from] & 0xFF) + ((file[from + 1] & 0xFF) << 8);
        }
        for (var texts = Integer.bitCount(flags & 0x18); texts > 0; texts--) {
            while (from < file.length && file[from] != 0) {
                from++;
            }
            from++;
        }
        headless(file, from + (flags & 2), file.length, found);
    }

    private static void headless(byte[] file, Found found) {
        for (var start : RawDeflate.starts(file).entrySet()) {
            headless(file, start.getKey(), start.getValue(), found);
        }
    }

    /** Unpacks a deflate stream without a header. */
    private static void headless(byte[] file, int from, int to, Found found) {
        if (from >= to || found.full()) {
            return;
        }
        var inflater = new Inflater(true);
        try {
            inflater.setInput(file, from, to - from);
            var out = inflated(inflater, found.room());
            if (out != null && out.length >= 8) {
                found.add(out);
            }
        } finally {
            inflater.end();
        }
    }

    private static List<int[]> pixels(byte[] file) {
        var ranges = new ArrayList<int[]>();
        if (Planted.indexOf(Arrays.copyOf(file, 4), new byte[]{(byte) 0x89, 'P', 'N', 'G'}, 0) != 0) {
            return ranges;
        }
        var data = ByteBuffer.wrap(file);
        for (var at = 8; at + 12 <= file.length && data.getInt(at) >= 0; at += 12 + data.getInt(at)) {
            var type = new String(file, at + 4, 4, StandardCharsets.ISO_8859_1);
            if (type.equals("IDAT") || type.equals("fdAT")) {
                ranges.add(new int[]{at + 8, (int) Math.min(file.length, at + 8L + data.getInt(at))});
            }
            if (data.getInt(at) > file.length - at - 12) {
                break;
            }
        }
        return ranges;
    }

    /** Decodes each run of Base64 (either alphabet) and of hexadecimal digits, over the ends of long lines. */
    private static void texts(byte[] file, Found found) {
        for (var at = 0; at < file.length && !found.full(); at++) {
            if (!isBase64(file[at])) {
                continue;
            }
            var text = new StringBuilder();
            var line = 0;
            for (; at < file.length; at++) {
                if (isBase64(file[at])) {
                    text.append(file[at] == '-' ? '+' : file[at] == '_' ? '/' : (char) file[at]);
                    line++;
                    continue;
                }
                var next = at;
                while (next < file.length && (file[next] == '\r' || file[next] == '\n' || file[next] == ' '
                        || file[next] == '\t')) {
                    next++;
                }
                // the end of a line in an attribute of XML
                while (next + 5 <= file.length && new String(file, next, 5, StandardCharsets.ISO_8859_1)
                        .matches("&#(xA|xD|10|13);")) {
                    next += 5;
                }
                if (line < LINE || next == at || next == file.length || !isBase64(file[next])) {
                    break;
                }
                at = next - 1;
                line = 0;
            }
            if (text.length() < SHORTEST) {
                continue;
            }
            var hexadecimal = text.chars().allMatch(digit -> Character.digit(digit, 16) >= 0);
            if (hexadecimal) {
                found.add(java.util.HexFormat.of().parseHex(text.substring(0, text.length() & ~1)));
            }
            text.setLength(text.length() % 4 == 1 ? text.length() - 1 : text.length());
            found.add(Base64.getDecoder().decode(text.toString()));
        }
    }

    private static boolean isBase64(byte value) {
        return value >= 'a' && value <= 'z' || value >= 'A' && value <= 'Z' || value >= '0' && value <= '9' || value == '+'
                || value == '/' || value == '-' || value == '_';
    }

    /**
     * Joins the pieces of extended XMP, which a JPEG cuts every 64 KB, in the middle of a number or of a Base64 text. Each
     * says where in the packet of which digest it belongs, and may stand anywhere; where writers state wrong offsets, the
     * order of the file is another way to read them.
     */
    private static void extended(byte[] file, Found found) {
        var signature = "http://ns.adobe.com/xmp/extension/\0".getBytes(StandardCharsets.ISO_8859_1);
        var packets = new TreeMap<String, List<Piece>>();
        for (var at = Planted.indexOf(file, signature, 4); at >= 0; at = Planted.indexOf(file, signature, at + 1)) {
            var end = at - 2 + ((file[at - 2] & 0xFF) << 8 | file[at - 1] & 0xFF);
            // a digest of 32 characters, the length of all and the offset of this piece
            var from = at + signature.length + 40;
            if (from < end && end <= file.length) {
                packets.computeIfAbsent(new String(file, from - 40, 32, StandardCharsets.ISO_8859_1), key ->
                        new ArrayList<>()).add(new Piece(ByteBuffer.wrap(file).getInt(from - 4) & 0xFFFFFFFFL,
                        from, end));
            }
        }
        for (var pieces : packets.values()) {
            var stated = pieces.stream().sorted(Comparator.comparingLong(Piece::offset)).toList();
            for (var order : stated.equals(pieces) ? List.of(pieces) : List.of(stated, pieces)) {
                var joined = new ByteArrayOutputStream();
                order.forEach(piece -> joined.write(file, piece.from, piece.end - piece.from));
                found.add(joined.toByteArray());
            }
        }
    }

    private record Piece(long offset, int from, int end) {
    }

    /** Takes the zeros out that unsynchronisation puts after each FF of an ID3v2 tag. */
    private static void synchronised(byte[] file, Found found) {
        for (var at = Planted.indexOf(file, new byte[]{'I', 'D', '3'}, 0); at >= 0 && at + 10 < file.length;
                at = Planted.indexOf(file, new byte[]{'I', 'D', '3'}, at + 3)) {
            if (file[at + 3] < 2 || file[at + 3] > 4 || (file[at + 6] | file[at + 7] | file[at + 8] | file[at + 9]) < 0) {
                continue;
            }
            var end = Math.min(file.length, at + 10 + (file[at + 6] << 21 | file[at + 7] << 14 | file[at + 8] << 7
                    | file[at + 9]));
            var tag = new ByteArrayOutputStream();
            for (var i = at + 10; i < end; i++) {
                if (file[i] != 0 || file[i - 1] != (byte) 0xFF) {
                    tag.write(file[i]);
                }
            }
            if (tag.size() < end - at - 10) {
                found.add(tag.toByteArray());
            }
        }
    }

    /**
     * Has ExifTool unpack the {@code brob} boxes of a JPEG XL file. It does so for the kinds it knows only, so each box is
     * given to it as one of XMP, in a file of its own.
     */
    private static void brotli(byte[] file, Found found) throws IOException {
        if (Planted.indexOf(Arrays.copyOf(file, 12), new byte[]{0, 0, 0, 12, 'J', 'X', 'L', ' '}, 0) != 0) {
            return;
        }
        var data = ByteBuffer.wrap(file);
        for (var at = 0; at + 8 <= file.length && !found.full(); ) {
            var size = data.getInt(at) == 0 ? file.length - at : data.getInt(at) == 1 && at + 16 <= file.length
                    ? data.getLong(at + 8) : data.getInt(at) & 0xFFFFFFFFL;
            var body = at + (data.getInt(at) == 1 ? 16 : 8);
            if (size < body - at || size > file.length - at) {
                return;
            }
            var end = (int) (at + size);
            if (data.getInt(at + 4) == 0x62726F62 && body + 4 < end) {
                found.add(unpacked(Arrays.copyOfRange(file, body + 4, end), found.room()));
            }
            at = end;
        }
    }

    /** Returns what a box holds, or a byte more than there is room for. */
    private static byte[] unpacked(byte[] brotli, int room) throws IOException {
        var box = ByteBuffer.allocate(12 + 20 + 12 + brotli.length + 10).putInt(12).put("JXL \r\n\u0087\n".getBytes(
                StandardCharsets.ISO_8859_1)).putInt(20).put("ftypjxl \0\0\0\0jxl ".getBytes(StandardCharsets.ISO_8859_1))
                .putInt(12 + brotli.length).put("brobxml ".getBytes(StandardCharsets.ISO_8859_1)).put(brotli).putInt(10)
                .put("jxlc".getBytes(StandardCharsets.ISO_8859_1)).put((byte) 0xFF).put((byte) 0x0A);
        var directory = Files.createTempDirectory(Scratch.directory("privacy"), "brob");
        var single = directory.resolve("brob.jxl");
        try {
            Files.write(single, box.array());
            Oracle.assume(Oracle.Tool.EXIFTOOL);
            var out = new ByteArrayOutputStream();
            Oracle.run(Oracle.Tool.EXIFTOOL, Duration.ofMinutes(1), List.of("-m", "-b", "-XMP", single.toString()),
                    new OutputStream() {
                        @Override
                        public void write(int value) {
                            write(new byte[]{(byte) value}, 0, 1);
                        }

                        @Override
                        public void write(byte[] bytes, int from, int length) {
                            out.write(bytes, from, Math.min(length, room + 1 - out.size()));
                        }
                    });
            if (out.size() == 0) {
                // an ExifTool without the Perl module for Brotli would make every such box look clean
                throw new IllegalStateException("ExifTool does not unpack a brob box of " + brotli.length + " bytes");
            }
            return out.toByteArray();
        } finally {
            Files.deleteIfExists(single);
            Files.delete(directory);
        }
    }
}
