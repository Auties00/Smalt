package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Chromaticity;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.internal.zlib.Zlib;
import com.github.auties00.smalt.internal.codec.XmpPackets;
import com.github.auties00.smalt.internal.edit.EditPlan;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.XmpPacket;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Reads and rewrites the metadata chunks of a PNG or APNG file.
 *
 * <p>The metadata lives in {@code eXIf}, {@code iTXt} (the XMP packet under the keyword
 * {@code XML:com.adobe.xmp}), {@code iCCP}, and the {@code tEXt}, {@code zTXt} and {@code iTXt}
 * text chunks. A rewrite drops the chunks of every changed kind, writes a new {@code iCCP} right
 * after {@code IHDR} (where it must precede {@code PLTE}, dropping a {@code sRGB} chunk it
 * contradicts), and writes the other new chunks just before the first {@code fcTL} or
 * {@code IDAT}; every other chunk, the image data included, is copied unchanged.
 *
 * <p>IPTC-IIM data is kept in the {@code Raw profile type iptc} text chunk of the ImageMagick
 * raw profile convention, which exiftool reads and writes too: a {@code zTXt} chunk whose text is
 * a line feed, the profile name, the decimal length of the profile and the profile in hexadecimal
 * digits, 72 to a line. The profile is Photoshop image resources holding an {@code IPTC-NAA}
 * resource, as exiftool writes it, or bare IIM data. The C2PA manifest store is the content of
 * the {@code caBX} chunk (C2PA Technical Specification 2.2, A.3.2), written right after
 * {@code IHDR} or in place of the chunk it replaces.
 */
final class PngFile<X extends Exception, Y extends Exception> implements ImageFile<X, Y> {
    /**
     * The PNG signature.
     */
    private static final byte[] SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};

    /**
     * The keyword of the XMP packet.
     */
    static final String XMP_KEYWORD = "XML:com.adobe.xmp";

    /**
     * The keyword of the raw IPTC profile.
     */
    static final String IPTC_KEYWORD = "Raw profile type iptc";

    /**
     * The profile name this editor writes in a raw IPTC profile, as exiftool writes it.
     */
    private static final String IPTC_PROFILE_NAME = "IPTC profile";

    /**
     * The number of bytes a line of a raw profile holds.
     */
    private static final int PROFILE_LINE = 36;

    /**
     * The type of the chunk that holds the C2PA manifest store.
     */
    private static final String C2PA = "caBX";

    /**
     * The chunk types whose data is read.
     */
    private static final Set<String> READ = Set.of("IHDR", "eXIf", "iCCP", "iTXt", "tEXt", "zTXt", C2PA);

    /**
     * The source.
     */
    private final Input<X, Y, ?> source;

    /**
     * The resource bounds.
     */
    private final MediaLimits limits;

    /**
     * The chunks, in order.
     */
    private final List<Chunk> chunks;

    /**
     * The offset where the chunks end.
     */
    private final long chunksEnd;

    /**
     * Parses the chunk list.
     *
     * @param source the PNG file
     * @param limits the resource bounds
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the signature is missing or a chunk runs past the file
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws Y if the thread is interrupted while it waits for the input
     */
    PngFile(Input<X, Y, ?> source, MediaLimits limits)
            throws X, MediaException.Malformed, MediaException.LimitExceeded, Y {
        this.source = source;
        this.limits = limits;
        var size = source.size();
        var signature = ImageFiles.readAvailable(source, 0, 8);
        if (!Arrays.equals(signature, SIGNATURE)) {
            throw new MediaException.Malformed("PNG file without its signature");
        }
        var list = new ArrayList<Chunk>();
        var position = 8L;
        var total = 0L;
        while (size - position >= 12) {
            LimitChecks.checkEntries(limits, list.size() + 1L, "PNG chunks");
            var header = ImageFiles.read(source, position, 8, limits);
            var length = ((header[0] & 0xFFL) << 24) | ((header[1] & 0xFFL) << 16) | ((header[2] & 0xFFL) << 8)
                    | (header[3] & 0xFFL);
            var type = new String(header, 4, 4, StandardCharsets.ISO_8859_1);
            if (length > 0x7FFFFFFFL || length > size - position - 12) {
                throw new MediaException.Malformed("PNG " + type + " chunk of " + length + " bytes runs past the file");
            }
            byte[] data = null;
            if (READ.contains(type)) {
                total += length;
                LimitChecks.checkAllocation(limits, total);
                data = ImageFiles.read(source, position + 8, length, limits);
            }
            list.add(new Chunk(type, position, length, data));
            position += 12 + length;
            if (type.equals("IEND")) {
                break;
            }
        }
        if (list.isEmpty() || !list.getFirst().type().equals("IHDR")) {
            throw new MediaException.Malformed("PNG file does not start with an IHDR chunk");
        }
        this.chunks = List.copyOf(list);
        this.chunksEnd = position;
    }

    @Override
    public boolean holdsC2pa() {
        return true;
    }

    @Override
    public ImageMetadata metadata() throws MediaException {
        byte[] exif = null;
        XmpPacket xmp = null;
        IptcData iptc = null;
        byte[] icc = null;
        var jumbf = new ArrayList<JumbfBox>();
        var comments = new ArrayList<String>();
        var text = new LinkedHashMap<String, String>();
        for (var chunk : chunks) {
            var data = chunk.data();
            switch (chunk.type()) {
                case "eXIf" -> {
                    if (exif == null) {
                        exif = data.length >= 6 && data[0] == 'E' && data[1] == 'x' && data[2] == 'i' && data[3] == 'f'
                                && data[4] == 0 && data[5] == 0 ? Arrays.copyOfRange(data, 6, data.length) : data;
                    }
                }
                case "iCCP" -> {
                    if (icc == null) {
                        var name = terminator(data, 0);
                        if (name >= 0 && name + 2 <= data.length) {
                            icc = inflate(data, name + 2, data.length - name - 2, limits);
                        }
                    }
                }
                case "tEXt", "zTXt", "iTXt" -> {
                    var entry = decodeText(chunk.type(), data);
                    if (entry == null) {
                        continue;
                    }
                    if (entry[0].equals(IPTC_KEYWORD)) {
                        var parsed = iptc(entry[1]);
                        if (parsed != null) {
                            if (iptc == null) {
                                iptc = parsed;
                            }
                            continue;
                        }
                    }
                    if (entry[0].equals(XMP_KEYWORD)) {
                        if (xmp == null) {
                            try {
                                xmp = XmpPackets.parse(entry[1], limits);
                            } catch (MediaException.Malformed ignored) {
                                // a packet that does not parse is left out
                            }
                        }
                    } else if (entry[0].equals(ImageMetadata.COMMENT_KEYWORD)) {
                        comments.add(entry[1]);
                    } else {
                        text.putIfAbsent(entry[0], entry[1]);
                    }
                }
                case C2PA -> jumbf.addAll(ImageFiles.c2pa(data, limits));
                default -> {
                }
            }
        }
        return new ImageMetadata(ImageFormat.PNG, exif, xmp, iptc != null && !iptc.isEmpty() ? iptc : null, icc, comments,
                text, jumbf);
    }

    /**
     * Decodes a raw IPTC profile.
     *
     * @param text the text of the {@code Raw profile type iptc} chunk
     * @return the IPTC data, or {@code null} when the text is not a raw profile
     */
    private static IptcData iptc(String text) {
        var lines = text.split("\n", 4);
        if (lines.length < 4 || !lines[0].isEmpty()) {
            return null;
        }
        long length;
        try {
            length = Long.parseLong(lines[2].trim());
        } catch (NumberFormatException exception) {
            return null;
        }
        var hex = lines[3];
        if (length < 0 || length > hex.length() / 2) {
            return null;
        }
        var bytes = new byte[(int) length];
        var count = 0;
        var high = -1;
        for (var i = 0; i < hex.length() && count < bytes.length; i++) {
            var digit = Character.digit(hex.charAt(i), 16);
            if (digit < 0) {
                if (!Character.isWhitespace(hex.charAt(i))) {
                    return null;
                }
                continue;
            }
            if (high < 0) {
                high = digit;
            } else {
                bytes[count++] = (byte) (high << 4 | digit);
                high = -1;
            }
        }
        if (count != bytes.length) {
            return null;
        }
        if (bytes.length >= 4 && bytes[0] == '8' && bytes[1] == 'B' && bytes[2] == 'I' && bytes[3] == 'M') {
            return PhotoshopResources.iptc(PhotoshopResources.parse(bytes, 0, bytes.length));
        }
        return IptcData.parse(bytes);
    }

    /**
     * Builds the {@code zTXt} chunk of a raw IPTC profile: Photoshop image resources holding the
     * {@code IPTC-NAA} resource.
     *
     * @param iptc the IPTC data
     * @return the chunk
     */
    private static byte[] iptcChunk(IptcData iptc) {
        var profile = PhotoshopResources.encode(PhotoshopResources.withIptc(List.of(), iptc));
        var text = new StringBuilder(profile.length * 2 + profile.length / PROFILE_LINE + 32);
        text.append('\n').append(IPTC_PROFILE_NAME).append('\n').append(String.format(Locale.ROOT, "%8d", profile.length))
                .append('\n');
        for (var i = 0; i < profile.length; i++) {
            text.append(Character.forDigit((profile[i] >>> 4) & 0x0F, 16)).append(Character.forDigit(profile[i] & 0x0F, 16));
            if ((i + 1) % PROFILE_LINE == 0 || i == profile.length - 1) {
                text.append('\n');
            }
        }
        var keyword = IPTC_KEYWORD.getBytes(StandardCharsets.ISO_8859_1);
        var compressed = Zlib.deflate(text.toString().getBytes(StandardCharsets.ISO_8859_1), Deflater.BEST_COMPRESSION);
        var data = new byte[keyword.length + 2 + compressed.length];
        System.arraycopy(keyword, 0, data, 0, keyword.length);
        System.arraycopy(compressed, 0, data, keyword.length + 2, compressed.length);
        return chunk("zTXt", data);
    }

    /**
     * Decodes a text chunk.
     *
     * @param type the chunk type
     * @param data the chunk data
     * @return the keyword and the text, or {@code null} when the chunk is malformed
     */
    private String[] decodeText(String type, byte[] data)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        var keywordEnd = terminator(data, 0);
        if (keywordEnd <= 0) {
            return null;
        }
        var keyword = new String(data, 0, keywordEnd, StandardCharsets.ISO_8859_1);
        var position = keywordEnd + 1;
        switch (type) {
            case "tEXt" -> {
                return new String[]{keyword, new String(data, position, data.length - position, StandardCharsets.ISO_8859_1)};
            }
            case "zTXt" -> {
                if (position >= data.length) {
                    return null;
                }
                var inflated = inflate(data, position + 1, data.length - position - 1, limits);
                return inflated == null ? null : new String[]{keyword, new String(inflated, StandardCharsets.ISO_8859_1)};
            }
            default -> {
                if (position + 2 > data.length) {
                    return null;
                }
                var compressed = data[position] != 0;
                position += 2;
                var languageEnd = terminator(data, position);
                if (languageEnd < 0) {
                    return null;
                }
                var translatedEnd = terminator(data, languageEnd + 1);
                if (translatedEnd < 0) {
                    return null;
                }
                position = translatedEnd + 1;
                var bytes = compressed ? inflate(data, position, data.length - position, limits)
                        : Arrays.copyOfRange(data, position, data.length);
                return bytes == null ? null : new String[]{keyword, new String(bytes, StandardCharsets.UTF_8)};
            }
        }
    }

    /**
     * Returns the index of the next NUL byte.
     *
     * @param data  the bytes
     * @param start the index to search from
     * @return the index, or {@code -1} when there is none
     */
    private static int terminator(byte[] data, int start) {
        for (var i = start; i < data.length; i++) {
            if (data[i] == 0) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Decompresses zlib data under the allocation limit.
     *
     * @param data   the bytes
     * @param offset the index of the compressed data
     * @param length the length of the compressed data
     * @param limits the resource bounds
     * @return the decompressed bytes, or {@code null} when they are corrupt
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.LimitExceeded if the output exceeds the allocation limit
     */
    static byte[] inflate(byte[] data, int offset, int length, MediaLimits limits)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        if (length < 0) {
            return null;
        }
        var inflater = new Inflater();
        try {
            inflater.setInput(data, offset, length);
            var out = new ByteArrayOutputStream(Math.max(64, length * 2));
            var buffer = new byte[8192];
            while (!inflater.finished()) {
                var count = inflater.inflate(buffer);
                if (count == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
                    return null;
                }
                out.write(buffer, 0, count);
                LimitChecks.checkAllocation(limits, out.size());
            }
            return out.toByteArray();
        } catch (DataFormatException exception) {
            return null;
        } finally {
            inflater.end();
        }
    }

    @Override
    public EditPlan plan(Resolved target) throws MediaException.Malformed, MediaException.LimitExceeded {
        var iccChunk = target.icc() instanceof ImageMetadataEdit.Change.Replace ? iccChunk(target.iccProfile()) : null;
        var hdrChunks = iccChunk != null && target.hdrColor() != null ? hdrChunks(target.hdrColor()) : List.<byte[]>of();
        if (!hdrChunks.isEmpty() && grayscale()) {
            // the RGB ICC form of a high-dynamic-range profile cannot describe a grayscale image; cICP alone does
            iccChunk = null;
        }
        var early = new ArrayList<byte[]>();
        if (target.exif() instanceof ImageMetadataEdit.Change.Replace) {
            early.add(chunk("eXIf", target.exifBytes()));
        }
        if (target.xmp() instanceof ImageMetadataEdit.Change.Replace) {
            early.add(textChunk(XMP_KEYWORD, target.xmpPacket().toXml(), true));
        }
        if (target.text() instanceof ImageMetadataEdit.Change.Replace) {
            for (var entry : target.textEntries().entrySet()) {
                early.add(textChunk(entry.getKey(), entry.getValue(), false));
            }
        }
        if (target.comments() instanceof ImageMetadataEdit.Change.Replace) {
            for (var comment : target.commentList()) {
                early.add(textChunk(ImageMetadata.COMMENT_KEYWORD, comment, false));
            }
        }
        if (target.iptcData() != null && !target.iptcData().isEmpty()) {
            early.add(iptcChunk(target.iptcData()));
        }
        var c2paChunk = target.c2paBytes() != null ? chunk(C2PA, target.c2paBytes()) : null;
        var hasC2pa = chunks.stream().anyMatch(chunk -> chunk.type().equals(C2PA));
        var plan = EditPlan.builder();
        plan.copy(0, 8);
        var earlyDone = false;
        for (var chunk : chunks) {
            var type = chunk.type();
            if (!earlyDone && (type.equals("IDAT") || type.equals("fcTL") || type.equals("IEND"))) {
                for (var bytes : early) {
                    plan.bytes(bytes);
                }
                earlyDone = true;
            }
            if (type.equals(C2PA) && target.changesC2pa()) {
                if (c2paChunk != null) {
                    plan.bytes(c2paChunk);
                    c2paChunk = null;
                }
                continue;
            }
            if (dropped(chunk, target)) {
                continue;
            }
            plan.copy(chunk.offset(), 12 + chunk.length());
            if (type.equals("IHDR")) {
                if (c2paChunk != null && !hasC2pa) {
                    plan.bytes(c2paChunk);
                    c2paChunk = null;
                }
                for (var bytes : hdrChunks) {
                    plan.bytes(bytes);
                }
                if (iccChunk != null) {
                    plan.bytes(iccChunk);
                }
            }
        }
        if (!earlyDone) {
            for (var bytes : early) {
                plan.bytes(bytes);
            }
        }
        plan.copy(chunksEnd, source.size() - chunksEnd);
        return plan.build();
    }

    /**
     * Returns whether a chunk is removed by the rewrite.
     *
     * @param chunk  the chunk of the source file
     * @param target the resolved metadata
     * @return {@code true} when the chunk's kind changes
     */
    private boolean dropped(Chunk chunk, Resolved target)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        return switch (chunk.type()) {
            case "eXIf" -> !(target.exif() instanceof ImageMetadataEdit.Change.Keep);
            case "iCCP" -> !(target.icc() instanceof ImageMetadataEdit.Change.Keep);
            case "sRGB", "cICP", "mDCV", "mDCv", "cLLI", "cLLi" -> target.icc() instanceof ImageMetadataEdit.Change.Replace;
            case "tIME" -> target.removeOther();
            case "tEXt", "zTXt", "iTXt" -> {
                var keywordEnd = terminator(chunk.data(), 0);
                var keyword = keywordEnd > 0 ? new String(chunk.data(), 0, keywordEnd, StandardCharsets.ISO_8859_1) : "";
                if (keyword.equals(XMP_KEYWORD)) {
                    yield !(target.xmp() instanceof ImageMetadataEdit.Change.Keep);
                }
                if (keyword.equals(IPTC_KEYWORD)) {
                    var entry = decodeText(chunk.type(), chunk.data());
                    if (entry != null && iptc(entry[1]) != null) {
                        yield !(target.iptc() instanceof ImageMetadataEdit.Change.Keep);
                    }
                }
                if (keyword.equals(ImageMetadata.COMMENT_KEYWORD)) {
                    yield !(target.comments() instanceof ImageMetadataEdit.Change.Keep);
                }
                yield !(target.text() instanceof ImageMetadataEdit.Change.Keep);
            }
            default -> false;
        };
    }

    /**
     * Returns whether the image is stored in a grayscale color type.
     *
     * @return {@code true} when the {@code IHDR} color type is 0 or 4
     */
    private boolean grayscale() {
        for (var chunk : chunks) {
            if (chunk.type().equals("IHDR") && chunk.data().length >= 10) {
                var type = chunk.data()[9];
                return type == 0 || type == 4;
            }
        }
        return false;
    }

    /**
     * Builds the {@code cICP} chunk of a high-dynamic-range profile, followed by an {@code mDCV} chunk when it
     * describes a mastering display and a {@code cLLI} chunk when it describes a content light level.
     *
     * @param color the color description of the profile
     * @return the chunks
     */
    private static List<byte[]> hdrChunks(ColorInfo color) {
        var chunks = new ArrayList<byte[]>();
        chunks.add(chunk("cICP", new byte[]{(byte) color.primaries().code(), (byte) color.transfer().code(), 0, 1}));
        color.masteringDisplay().ifPresent(display -> {
            var mdcv = new byte[24];
            var points = new Chromaticity[]{display.red(), display.green(), display.blue(), display.whitePoint()};
            for (var i = 0; i < points.length; i++) {
                ByteArrays.put16be(mdcv, i * 4, fixed(points[i].x(), 50000, 0xFFFF));
                ByteArrays.put16be(mdcv, i * 4 + 2, fixed(points[i].y(), 50000, 0xFFFF));
            }
            ByteArrays.put32be(mdcv, 16, fixed(display.maxLuminance(), 10000, Integer.MAX_VALUE));
            ByteArrays.put32be(mdcv, 20, fixed(display.minLuminance(), 10000, Integer.MAX_VALUE));
            chunks.add(chunk("mDCV", mdcv));
        });
        color.contentLightLevel().ifPresent(level -> {
            var clli = new byte[8];
            ByteArrays.put32be(clli, 0, level.maxContentLightLevel() * 10000);
            ByteArrays.put32be(clli, 4, level.maxFrameAverageLightLevel() * 10000);
            chunks.add(chunk("cLLI", clli));
        });
        return chunks;
    }

    /**
     * Rounds a real value to a fixed-point field, saturating at its largest value.
     *
     * @param value the value, not negative
     * @param scale the units per 1.0
     * @param max the largest field value
     * @return the field value
     */
    private static int fixed(double value, double scale, int max) {
        return (int) Math.min(max, Math.round(value * scale));
    }

    /**
     * Builds an {@code iCCP} chunk.
     *
     * @param profile the ICC profile bytes
     * @return the chunk
     */
    private static byte[] iccChunk(byte[] profile) {
        var name = "ICC Profile".getBytes(StandardCharsets.ISO_8859_1);
        var compressed = Zlib.deflate(profile, Deflater.BEST_COMPRESSION);
        var data = new byte[name.length + 2 + compressed.length];
        System.arraycopy(name, 0, data, 0, name.length);
        System.arraycopy(compressed, 0, data, name.length + 2, compressed.length);
        return chunk("iCCP", data);
    }

    /**
     * Builds a text chunk: {@code tEXt} for ISO-8859-1 text, {@code iTXt} otherwise.
     *
     * @param keyword the keyword, cut to 79 ISO-8859-1 characters
     * @param text    the text to store
     * @param forceInternational whether to write {@code iTXt} whatever the text
     * @return the chunk
     */
    private static byte[] textChunk(String keyword, String text, boolean forceInternational) {
        var name = keyword.getBytes(StandardCharsets.ISO_8859_1);
        if (name.length == 0) {
            name = new byte[]{'?'};
        }
        if (name.length > 79) {
            name = Arrays.copyOf(name, 79);
        }
        var latin1 = !forceInternational && StandardCharsets.ISO_8859_1.newEncoder().canEncode(text);
        var out = new ByteArrayOutputStream(name.length + text.length() + 8);
        out.writeBytes(name);
        out.write(0);
        if (latin1) {
            out.writeBytes(text.getBytes(StandardCharsets.ISO_8859_1));
            return chunk("tEXt", out.toByteArray());
        }
        out.write(0);
        out.write(0);
        out.write(0);
        out.write(0);
        out.writeBytes(text.getBytes(StandardCharsets.UTF_8));
        return chunk("iTXt", out.toByteArray());
    }

    /**
     * Builds a chunk with its length and CRC.
     *
     * @param type the chunk type
     * @param data the chunk payload
     * @return the chunk
     */
    private static byte[] chunk(String type, byte[] data) {
        var chunk = new byte[12 + data.length];
        chunk[0] = (byte) (data.length >>> 24);
        chunk[1] = (byte) (data.length >>> 16);
        chunk[2] = (byte) (data.length >>> 8);
        chunk[3] = (byte) data.length;
        System.arraycopy(type.getBytes(StandardCharsets.ISO_8859_1), 0, chunk, 4, 4);
        System.arraycopy(data, 0, chunk, 8, data.length);
        var crc = new CRC32();
        crc.update(chunk, 4, 4 + data.length);
        var value = crc.getValue();
        chunk[8 + data.length] = (byte) (value >>> 24);
        chunk[9 + data.length] = (byte) (value >>> 16);
        chunk[10 + data.length] = (byte) (value >>> 8);
        chunk[11 + data.length] = (byte) value;
        return chunk;
    }

    /**
     * Holds one chunk.
     *
     * @param type   the four-letter chunk type
     * @param offset the offset of the chunk length field
     * @param length the data length
     * @param data   the data of a metadata chunk, or {@code null}
     */
    private record Chunk(String type, long offset, long length, byte[] data) {
    }
}
