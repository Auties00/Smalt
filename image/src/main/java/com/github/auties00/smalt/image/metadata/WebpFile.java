package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.webp.WebpContainer;
import com.github.auties00.smalt.image.webp.internal.lossless.Vp8lDecoder;
import com.github.auties00.smalt.image.webp.internal.riff.FourCc;
import com.github.auties00.smalt.image.webp.internal.riff.WebpParser;
import com.github.auties00.smalt.image.webp.internal.riff.WebpWriter;
import com.github.auties00.smalt.internal.codec.XmpPackets;
import com.github.auties00.smalt.internal.edit.EditPlan;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.metadata.XmpPacket;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Reads and rewrites the {@code EXIF}, {@code XMP } and {@code ICCP} chunks of a WebP file, walking its RIFF
 * chunks through the source: only the chunk headers and the payloads of the metadata chunks are read, and the
 * other chunks are copied by range.
 *
 * <p>A change of the EXIF, ICC or XMP chunks lays the file out as {@link WebpContainer} does: a {@code VP8X}
 * chunk whose flags follow the metadata, then the {@code ICCP}, {@code ANIM}, image, {@code EXIF}, {@code XMP }
 * and other chunks, each kind in file order. The C2PA manifest store is the content of a {@code C2PA} chunk,
 * which ends the RIFF payload (C2PA Technical Specification 2.2, A.3.6); a new store replaces the chunks of the
 * old one and is appended after every other chunk.
 */
final class WebpFile<X extends Exception, Y extends Exception> implements ImageFile<X, Y> {
    /**
     * The four-character code of the chunk of the C2PA manifest store.
     */
    private static final String C2PA = "C2PA";

    /**
     * The number of bytes of the first chunk's payload read to learn the canvas: a {@code VP8X} payload, or the
     * start of a {@code VP8 } or {@code VP8L} bitstream.
     */
    private static final int HEAD = 10;

    /**
     * The resource bounds.
     */
    private final MediaLimits limits;

    /**
     * The length of the source.
     */
    private final long size;

    /**
     * The top-level chunks, in file order.
     */
    private final List<Chunk> chunks;

    /**
     * The payload of the first {@code EXIF} chunk, or {@code null}.
     */
    private final byte[] exif;

    /**
     * The payload of the first {@code XMP } chunk, or {@code null}.
     */
    private final byte[] xmp;

    /**
     * The payload of the first {@code ICCP} chunk, or {@code null}.
     */
    private final byte[] icc;

    /**
     * The payloads of the {@code C2PA} chunks, in file order.
     */
    private final List<byte[]> c2pa;

    /**
     * The first bytes of the first chunk's payload, at most {@link #HEAD}, or {@code null} when the file holds no
     * chunk.
     */
    private final byte[] head;

    /**
     * Walks the chunks of the file and reads its metadata payloads.
     *
     * @param source the WebP file
     * @param limits the resource bounds
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the RIFF structure is invalid
     * @throws MediaException.LimitExceeded if the chunks or the metadata payloads exceed the limits
     * @throws Y if the thread is interrupted while it waits for the input
     */
    WebpFile(Input<X, Y, ?> source, MediaLimits limits)
            throws X, MediaException.Malformed, MediaException.LimitExceeded, Y {
        this.limits = limits;
        this.size = source.size();
        if (size < 12) {
            throw new MediaException.Malformed("WebP file of " + size + " bytes is shorter than its RIFF header");
        }
        var header = ImageFiles.read(source, 0, 12, limits);
        if (!isTag(header, 0, "RIFF") || !isTag(header, 8, "WEBP")) {
            throw new MediaException.Malformed("not a RIFF WebP file");
        }
        var riffSize = ByteArrays.u32le(header, 4);
        if (riffSize < 4) {
            throw new MediaException.Malformed("RIFF size " + riffSize + " is too small");
        }
        if (riffSize > size - 8) {
            throw new MediaException.Malformed("WebP file truncated: RIFF declares " + (riffSize + 8)
                    + " bytes, the input holds " + size);
        }
        var end = riffSize + 8;
        var list = new ArrayList<Chunk>();
        byte[] exif = null;
        byte[] xmp = null;
        byte[] icc = null;
        var c2pa = new ArrayList<byte[]>();
        byte[] head = null;
        var total = 0L;
        var position = 12L;
        while (position < end) {
            if (end - position < 8) {
                throw new MediaException.Malformed("truncated chunk header at offset " + position);
            }
            LimitChecks.checkEntries(limits, list.size() + 1L, "WebP chunks");
            var bytes = ImageFiles.read(source, position, 8, limits);
            var type = new String(bytes, 0, 4, StandardCharsets.ISO_8859_1);
            var length = ByteArrays.u32le(bytes, 4);
            if (length > end - position - 8) {
                throw new MediaException.Malformed(type + " chunk of " + length + " bytes overruns the RIFF payload");
            }
            var chunk = new Chunk(type, position, length);
            list.add(chunk);
            var read = switch (type) {
                case "EXIF" -> exif == null;
                case "XMP " -> xmp == null;
                case "ICCP" -> icc == null;
                case C2PA -> true;
                default -> false;
            };
            if (read) {
                total += length;
                LimitChecks.checkAllocation(limits, total);
                var payload = ImageFiles.read(source, position + 8, length, limits);
                switch (type) {
                    case "EXIF" -> exif = payload;
                    case "XMP " -> xmp = payload;
                    case "ICCP" -> icc = payload;
                    default -> c2pa.add(payload);
                }
            }
            if (head == null) {
                head = ImageFiles.read(source, position + 8, Math.min(length, HEAD), limits);
            }
            if (chunk.end() > end) {
                // the padding byte of the last chunk is missing
                break;
            }
            position = chunk.end();
        }
        this.chunks = List.copyOf(list);
        this.exif = exif;
        this.xmp = xmp;
        this.icc = icc;
        this.c2pa = List.copyOf(c2pa);
        this.head = head;
    }

    @Override
    public boolean holdsC2pa() {
        return true;
    }

    @Override
    public ImageMetadata metadata() throws MediaException {
        var exif = this.exif;
        if (exif != null && exif.length >= 6 && exif[0] == 'E' && exif[1] == 'x' && exif[2] == 'i' && exif[3] == 'f'
                && exif[4] == 0 && exif[5] == 0) {
            exif = Arrays.copyOfRange(exif, 6, exif.length);
        }
        XmpPacket xmp = null;
        if (this.xmp != null) {
            try {
                xmp = XmpPackets.parse(this.xmp, limits);
            } catch (MediaException.Malformed ignored) {
                // a packet that does not parse is left out
            }
        }
        var jumbf = new ArrayList<JumbfBox>();
        for (var store : c2pa) {
            jumbf.addAll(ImageFiles.c2pa(store, limits));
        }
        return new ImageMetadata(ImageFormat.WEBP, exif, xmp, null, icc, List.of(), Map.of(), jumbf);
    }

    @Override
    public EditPlan plan(Resolved target) throws MediaException {
        if (target.iptc() instanceof ImageMetadataEdit.Change.Replace && target.iptcData() != null && !target.iptcData().isEmpty()) {
            throw ImageFiles.unsupported(ImageFormat.WEBP, "IPTC-IIM data");
        }
        if (target.comments() instanceof ImageMetadataEdit.Change.Replace && !target.commentList().isEmpty()) {
            throw ImageFiles.unsupported(ImageFormat.WEBP, "comments");
        }
        if (target.text() instanceof ImageMetadataEdit.Change.Replace && !target.textEntries().isEmpty()) {
            throw ImageFiles.unsupported(ImageFormat.WEBP, "text");
        }
        var replaceExif = !(target.exif() instanceof ImageMetadataEdit.Change.Keep);
        var replaceIcc = !(target.icc() instanceof ImageMetadataEdit.Change.Keep);
        var replaceXmp = !(target.xmp() instanceof ImageMetadataEdit.Change.Keep);
        var changeC2pa = target.changesC2pa();
        if (!replaceExif && !replaceIcc && !replaceXmp && !changeC2pa) {
            return EditPlan.builder().copy(0, size).build();
        }
        // the pieces after the RIFF header: a chunk copied from the source, or bytes
        var pieces = new ArrayList<Object>();
        if (replaceExif || replaceIcc || replaceXmp) {
            rebuild(pieces, replaceExif, target.exifBytes(), replaceIcc, target.iccProfile(), replaceXmp,
                    target.xmpPacket() != null ? target.xmpPacket().toBytes() : null, changeC2pa);
        } else {
            for (var chunk : chunks) {
                if (!chunk.type().equals(C2PA)) {
                    pieces.add(chunk);
                }
            }
        }
        if (changeC2pa && target.c2paBytes() != null) {
            var store = target.c2paBytes();
            var header = new byte[8];
            System.arraycopy(C2PA.getBytes(StandardCharsets.ISO_8859_1), 0, header, 0, 4);
            ByteArrays.put32le(header, 4, store.length);
            pieces.add(header);
            pieces.add(store);
            if ((store.length & 1) != 0) {
                pieces.add(new byte[1]);
            }
        }
        var total = 12L;
        for (var piece : pieces) {
            total += piece instanceof Chunk chunk ? chunk.end() - chunk.offset() : ((byte[]) piece).length;
        }
        if (total - 8 > WebpParser.MAX_CHUNK_PAYLOAD) {
            throw new MediaException.CapacityExceeded("WebP file of " + total + " bytes exceeds a RIFF file");
        }
        var riff = new byte[12];
        System.arraycopy("RIFF".getBytes(StandardCharsets.ISO_8859_1), 0, riff, 0, 4);
        ByteArrays.put32le(riff, 4, total - 8);
        System.arraycopy("WEBP".getBytes(StandardCharsets.ISO_8859_1), 0, riff, 8, 4);
        var plan = EditPlan.builder().bytes(riff);
        for (var piece : pieces) {
            if (piece instanceof Chunk chunk) {
                var stored = Math.min(chunk.end(), size) - chunk.offset();
                plan.copy(chunk.offset(), stored);
                if (stored < chunk.end() - chunk.offset()) {
                    // the padding byte the last chunk lacks
                    plan.bytes(new byte[1]);
                }
            } else {
                plan.bytes((byte[]) piece);
            }
        }
        return plan.build();
    }

    /**
     * Lays out the chunks of the file in the extended format with its EXIF, ICC profile and XMP chunks replaced,
     * as {@link WebpContainer} does.
     *
     * @param pieces the pieces after the RIFF header, filled
     * @param replaceExif whether the EXIF chunk is replaced
     * @param exifPayload the new EXIF payload, or {@code null} for none
     * @param replaceIcc whether the ICC profile chunk is replaced
     * @param iccPayload the new ICC profile, or {@code null} for none
     * @param replaceXmp whether the XMP chunk is replaced
     * @param xmpPayload the new XMP packet, or {@code null} for none
     * @param dropC2pa whether the {@code C2PA} chunks are left out
     * @throws MediaException.Malformed if the file holds no chunk or no image data, starts with another chunk
     * than {@code VP8X}, {@code VP8 } or {@code VP8L}, holds a second {@code VP8X} chunk, or its first chunk is
     * too short for its header
     * @throws MediaException.CapacityExceeded if a new chunk exceeds the largest Java array
     */
    private void rebuild(List<Object> pieces, boolean replaceExif, byte[] exifPayload, boolean replaceIcc,
                         byte[] iccPayload, boolean replaceXmp, byte[] xmpPayload, boolean dropC2pa)
            throws MediaException.Malformed, MediaException.CapacityExceeded {
        if (chunks.isEmpty()) {
            throw new MediaException.Malformed("WebP file holds no chunk");
        }
        var first = chunks.getFirst();
        int flags;
        int width;
        int height;
        List<Chunk> rest;
        switch (first.type()) {
            case "VP8X" -> {
                if (first.size() < WebpParser.VP8X_SIZE) {
                    throw new MediaException.Malformed("VP8X chunk of " + first.size() + " bytes is too short");
                }
                flags = (int) ByteArrays.u32le(head, 0);
                width = 1 + ByteArrays.u24le(head, 4);
                height = 1 + ByteArrays.u24le(head, 7);
                rest = chunks.subList(1, chunks.size());
            }
            case "VP8L" -> {
                var header = Vp8lDecoder.readHeader(head, 0, head.length);
                width = header[0];
                height = header[1];
                flags = header[2] != 0 ? WebpParser.FLAG_ALPHA : 0;
                rest = chunks;
            }
            case "VP8 " -> {
                if (first.size() < 10) {
                    throw new MediaException.Malformed("VP8 chunk of " + first.size() + " bytes is shorter than its header");
                }
                var dims = WebpParser.vp8Dimensions(head, first.size());
                width = dims[0];
                height = dims[1];
                flags = 0;
                rest = chunks;
            }
            default -> throw new MediaException.Malformed("WebP file starts with an unexpected " + first.type()
                    + " chunk");
        }
        var iccp = new ArrayList<Object>();
        var anim = new ArrayList<Object>();
        var image = new ArrayList<Object>();
        var exif = new ArrayList<Object>();
        var xmp = new ArrayList<Object>();
        var unknown = new ArrayList<Object>();
        for (var chunk : rest) {
            switch (chunk.type()) {
                case "VP8X" -> throw new MediaException.Malformed("second VP8X chunk");
                case "ICCP" -> {
                    if (!replaceIcc) {
                        iccp.add(chunk);
                    }
                }
                case "ANIM" -> anim.add(chunk);
                case "ALPH", "VP8 ", "VP8L", "ANMF" -> image.add(chunk);
                case "EXIF" -> {
                    if (!replaceExif) {
                        exif.add(chunk);
                    }
                }
                case "XMP " -> {
                    if (!replaceXmp) {
                        xmp.add(chunk);
                    }
                }
                case C2PA -> {
                    if (!dropC2pa) {
                        unknown.add(chunk);
                    }
                }
                default -> unknown.add(chunk);
            }
        }
        if (image.isEmpty()) {
            throw new MediaException.Malformed("WebP file holds no image data");
        }
        if (replaceExif) {
            if (exifPayload != null) {
                flags |= WebpParser.FLAG_EXIF;
                exif.add(WebpWriter.chunk(FourCc.EXIF, exifPayload));
            } else {
                flags &= ~WebpParser.FLAG_EXIF;
            }
        }
        if (replaceIcc) {
            if (iccPayload != null) {
                flags |= WebpParser.FLAG_ICCP;
                iccp.add(WebpWriter.chunk(FourCc.ICCP, iccPayload));
            } else {
                flags &= ~WebpParser.FLAG_ICCP;
            }
        }
        if (replaceXmp) {
            if (xmpPayload != null) {
                flags |= WebpParser.FLAG_XMP;
                xmp.add(WebpWriter.chunk(FourCc.XMP, xmpPayload));
            } else {
                flags &= ~WebpParser.FLAG_XMP;
            }
        }
        pieces.add(WebpWriter.vp8x(flags, width, height));
        pieces.addAll(iccp);
        pieces.addAll(anim);
        pieces.addAll(image);
        pieces.addAll(exif);
        pieces.addAll(xmp);
        pieces.addAll(unknown);
    }

    /**
     * Returns whether the bytes at an offset spell a tag.
     *
     * @param data the array to read
     * @param offset the index of the first byte of the tag
     * @param tag the four-character tag
     * @return whether they match
     */
    private static boolean isTag(byte[] data, int offset, String tag) {
        for (var i = 0; i < 4; i++) {
            if (data[offset + i] != (byte) tag.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /**
     * A top-level chunk.
     *
     * @param type the four-character tag
     * @param offset the offset of the chunk header in the file
     * @param size the payload size in bytes, without the padding byte
     */
    private record Chunk(String type, long offset, long size) {
        /**
         * {@return the offset just past the chunk, its padding byte included}
         */
        long end() {
            return offset + 8 + size + (size & 1);
        }
    }
}
