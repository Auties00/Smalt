package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.jxl.internal.JxlCodestream;
import com.github.auties00.smalt.image.jxl.internal.jpeg.JpegReconstructor;
import com.github.auties00.smalt.internal.codec.XmpPackets;
import com.github.auties00.smalt.internal.compress.BrotliDecoder;
import com.github.auties00.smalt.internal.edit.EditPlan;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.XmpPacket;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads and edits the metadata of a JPEG XL file (ISO/IEC 18181-2): the {@code Exif} and
 * {@code xml } boxes of its container (also when Brotli-compressed in {@code brob} boxes) and the
 * ICC profile of its codestream.
 *
 * <p>An edit replaces the EXIF and XMP boxes: a changed kind loses every box that held it, plain
 * or compressed, and gains one plain box where the first one was, or before the codestream when
 * the file had none; a kept kind is copied byte for byte, compressed boxes included. A bare
 * codestream that gains metadata is wrapped in a container (signature, {@code ftyp}, the metadata
 * boxes and a {@code jxlc} box). The codestream, the {@code jbrd} JPEG reconstruction data and the
 * other structural boxes are copied unchanged; an edit that removes other metadata drops the
 * remaining boxes. The ICC profile is part of the codestream header and cannot change (removing
 * a profile from a codestream that embeds none changes nothing), nor can IPTC data, comments or
 * text be stored. Since JPEG reconstruction takes the EXIF and XMP
 * payloads from their boxes and requires the lengths the original JPEG file had, an edit of a
 * file with a {@code jbrd} box can neither remove such a payload nor make it longer, and a shorter
 * one is padded to that length (an EXIF block with zeros after its TIFF data, an XMP packet with
 * whitespace before its closing processing instruction).
 *
 * <p>JUMBF superboxes are the top-level {@code jumb} boxes, plain or compressed; the one of type
 * {@code c2pa} is the C2PA manifest store (C2PA Technical Specification 2.2, A.3.8), which a
 * change replaces in place, or writes right after {@code ftyp} when the file has none.
 */
final class JxlFile<X extends Exception, Y extends Exception> implements ImageFile<X, Y> {
    /**
     * The container signature box.
     */
    private static final byte[] SIGNATURE = {0, 0, 0, 0x0C, 'J', 'X', 'L', ' ', 0x0D, 0x0A, (byte) 0x87, 0x0A};

    /**
     * The file type box of a JPEG XL container: brand {@code jxl }, minor version 0, compatible
     * with {@code jxl }.
     */
    private static final byte[] FTYP = {0, 0, 0, 0x14, 'f', 't', 'y', 'p', 'j', 'x', 'l', ' ', 0, 0, 0, 0, 'j', 'x',
            'l', ' '};

    /**
     * The box types that carry or describe the image rather than metadata, kept by every edit.
     */
    private static final Set<String> STRUCTURAL = Set.of("JXL ", "ftyp", "jxll", "jxlc", "jxlp", "jbrd", "jxli");

    /**
     * The source.
     */
    private final Input<X, Y, ?> source;

    /**
     * The whole file.
     */
    private final byte[] data;

    /**
     * The parsed codestream headers and container.
     */
    private final JxlCodestream codestream;

    /**
     * The resource bounds.
     */
    private final MediaLimits limits;

    /**
     * Reads the file's container and image header.
     *
     * @param source the JPEG XL file
     * @param limits the resource bounds
     * @throws X if reading the input fails
     * @throws MediaException.Malformed     if the container or the header is corrupt
     * @throws MediaException.LimitExceeded if the file exceeds the byte limit
     * @throws Y if the thread is interrupted while it waits for the input
     */
    JxlFile(Input<X, Y, ?> source, MediaLimits limits)
            throws X, MediaException.Malformed, MediaException.LimitExceeded, Y {
        this.source = source;
        this.limits = limits;
        var size = source.size();
        LimitChecks.checkAllocation(limits, size);
        this.data = new byte[(int) size];
        ImageFiles.readFully(source, 0, data, 0, data.length);
        this.codestream = JxlCodestream.open(data, limits);
    }

    @Override
    public boolean holdsC2pa() {
        return true;
    }

    @Override
    public ImageMetadata metadata() throws MediaException {
        var container = codestream.container();
        XmpPacket xmp = null;
        if (container.xmp() != null) {
            try {
                xmp = XmpPackets.parse(container.xmp(), limits);
            } catch (MediaException.Malformed ignored) {
                // a packet that does not parse is left out
            }
        }
        var icc = codestream.icc();
        var jumbf = new ArrayList<JumbfBox>();
        if (!bare()) {
            for (var box : boxes()) {
                var superbox = box.kind().equals(JumbfBox.SUPERBOX) ? superbox(box) : null;
                if (superbox != null) {
                    jumbf.add(superbox);
                }
            }
        }
        return new ImageMetadata(ImageFormat.JXL, container.exif(), xmp, null, icc != null ? icc.clone() : null,
                List.of(), Map.of(), jumbf);
    }

    /**
     * {@return whether the file is a bare codestream, without a container}
     */
    private boolean bare() {
        return data.length >= 2 && (data[0] & 0xFF) == 0xFF && data[1] == 0x0A;
    }

    /**
     * Parses the JUMBF superbox a {@code jumb} box holds, decompressing a {@code brob} box.
     *
     * @param box a {@code jumb} box, or a {@code brob} box that compresses one
     * @return the superbox, or {@code null} when it is not well formed or its Brotli stream is corrupt
     */
    private JumbfBox superbox(Box box) throws MediaException {
        var at = (int) box.offset();
        if (!box.type().equals("brob")) {
            return ImageFiles.jumbf(data, at, (int) box.size(), limits);
        }
        var start = at + (ByteArrays.u32be(data, at) == 1 ? 16 : 8) + 4;
        byte[] content;
        try {
            content = BrotliDecoder.decompress(data, start, (int) (box.offset() + box.size() - start), limits.maxBytes());
        } catch (MediaException.Malformed exception) {
            return null;
        }
        var bytes = box(JumbfBox.SUPERBOX, content);
        return ImageFiles.jumbf(bytes, 0, bytes.length, limits);
    }

    /**
     * Returns whether a box holds the C2PA manifest store.
     *
     * @param box the box tested
     * @return {@code true} for a {@code jumb} box, plain or compressed, of type {@code c2pa}
     */
    private boolean isC2pa(Box box) throws MediaException {
        if (!box.kind().equals(JumbfBox.SUPERBOX)) {
            return false;
        }
        var superbox = superbox(box);
        return superbox != null && superbox.type().equals(C2paManifestStore.TYPE);
    }

    @Override
    public EditPlan plan(Resolved target) throws MediaException {
        // removing a profile the codestream does not embed leaves the file as it is
        if (!(target.icc() instanceof ImageMetadataEdit.Change.Keep)
                && (target.iccProfile() != null || codestream.icc() != null)) {
            throw new MediaException.Unsupported.Feature("jxl",
                    "the ICC profile of jxl files is part of the codestream and "
                    + "cannot be edited");
        }
        if ((target.iptc() instanceof ImageMetadataEdit.Change.Replace && target.iptcData() != null
                && !target.iptcData().isEmpty())
                || (target.comments() instanceof ImageMetadataEdit.Change.Replace && !target.commentList().isEmpty())
                || (target.text() instanceof ImageMetadataEdit.Change.Replace && !target.textEntries().isEmpty())) {
            throw ImageFiles.unsupported(ImageFormat.JXL, "IPTC data, comments or text");
        }
        if (target.keepsAll()) {
            return EditPlan.builder().copy(0, data.length).build();
        }
        var changeExif = !(target.exif() instanceof ImageMetadataEdit.Change.Keep);
        var changeXmp = !(target.xmp() instanceof ImageMetadataEdit.Change.Keep);
        var exif = target.exifBytes();
        var xmp = target.xmpPacket() != null ? target.xmpPacket().toBytes() : null;
        var lengths = reconstructionLengths(changeExif || changeXmp);
        if (changeExif && lengths[0] > 0) {
            exif = fitExif(exif, lengths[0]);
        }
        if (changeXmp && lengths[1] > 0) {
            xmp = fitXmp(target.xmpPacket(), lengths[1]);
        }
        byte[] exifBox = null;
        if (exif != null) {
            var payload = new byte[4 + exif.length];
            System.arraycopy(exif, 0, payload, 4, exif.length);
            exifBox = box("Exif", payload);
        }
        var xmpBox = xmp != null ? box("xml ", xmp) : null;
        var c2paBox = target.c2paBytes();
        var plan = EditPlan.builder();
        if (bare()) {
            if (exifBox == null && xmpBox == null && c2paBox == null) {
                return plan.copy(0, data.length).build();
            }
            plan.bytes(SIGNATURE).bytes(FTYP);
            if (c2paBox != null) {
                plan.bytes(c2paBox);
            }
            if (exifBox != null) {
                plan.bytes(exifBox);
            }
            if (xmpBox != null) {
                plan.bytes(xmpBox);
            }
            plan.bytes(boxHeader("jxlc", data.length)).copy(0, data.length);
            return plan.build();
        }
        var boxes = boxes();
        var hasExif = boxes.stream().anyMatch(box -> box.kind().equals("Exif"));
        var hasXmp = boxes.stream().anyMatch(box -> box.kind().equals("xml "));
        var hasStore = false;
        for (var box : boxes) {
            hasStore |= isC2pa(box);
        }
        var c2paPending = c2paBox;
        var exifPending = exifBox;
        var xmpPending = xmpBox;
        for (var box : boxes) {
            var kind = box.kind();
            if (isC2pa(box)) {
                if (target.changesC2pa()) {
                    if (c2paPending != null) {
                        plan.bytes(c2paPending);
                        c2paPending = null;
                    }
                } else {
                    plan.copy(box.offset(), box.size());
                }
                continue;
            }
            if (box.isCodestream()) {
                if (exifPending != null && !hasExif) {
                    plan.bytes(exifPending);
                    exifPending = null;
                }
                if (xmpPending != null && !hasXmp) {
                    plan.bytes(xmpPending);
                    xmpPending = null;
                }
            }
            if (kind.equals("Exif") && changeExif) {
                if (exifPending != null) {
                    plan.bytes(exifPending);
                    exifPending = null;
                }
            } else if (kind.equals("xml ") && changeXmp) {
                if (xmpPending != null) {
                    plan.bytes(xmpPending);
                    xmpPending = null;
                }
            } else if (STRUCTURAL.contains(box.type()) || kind.equals("Exif") || kind.equals("xml ")
                    || !target.removeOther()) {
                plan.copy(box.offset(), box.size());
            }
            if (box.type().equals("ftyp") && !hasStore && c2paPending != null) {
                plan.bytes(c2paPending);
                c2paPending = null;
            }
        }
        return plan.build();
    }

    /**
     * Returns the metadata lengths the JPEG reconstruction data records.
     *
     * @param changes whether the edit changes the EXIF block or the XMP packet
     * @return the EXIF and XMP payload lengths, in that order, 0 for a kind whose length is free: one the
     * original JPEG file did not hold, or any when the file has no reconstruction data that parses or the edit
     * changes neither
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     */
    private long[] reconstructionLengths(boolean changes) throws MediaException.LimitExceeded {
        var jbrd = codestream.container().jbrd();
        if (jbrd == null || !changes) {
            return new long[2];
        }
        try {
            return JpegReconstructor.metadataLengths(jbrd, limits);
        } catch (MediaException.Malformed exception) {
            // reconstruction data that does not parse cannot be reconstructed anyway
            return new long[2];
        }
    }

    /**
     * Fits a new EXIF block to the length the JPEG reconstruction data records, so that the JPEG
     * file it rebuilds keeps its EXIF segment: a shorter block is padded with zeros after its TIFF
     * data.
     *
     * @param exif the new block, or {@code null} when it is removed
     * @param length the recorded length
     * @return the block of the recorded length
     * @throws MediaException.Unsupported.Feature if the block is removed or longer than the recorded
     * length
     * @throws MediaException.LimitExceeded if the recorded length exceeds the limits
     */
    private byte[] fitExif(byte[] exif, long length) throws MediaException.Unsupported.Feature,
            MediaException.LimitExceeded {
        if (exif == null || exif.length > length) {
            throw new MediaException.Unsupported.Feature("jxl", "the EXIF block of a jxl file with JPEG "
                    + "reconstruction data cannot be removed or grow past its length of " + length + " bytes");
        }
        LimitChecks.checkAllocationLimits(limits, length);
        return Arrays.copyOf(exif, (int) length);
    }

    /**
     * Fits a new XMP packet to the length the JPEG reconstruction data records, so that the JPEG
     * file it rebuilds keeps its XMP segment: a shorter packet gets whitespace padding before its
     * closing processing instruction.
     *
     * @param xmp the new packet, or {@code null} when it is removed
     * @param length the recorded length
     * @return the serialized packet of the recorded length
     * @throws MediaException.Unsupported.Feature if the packet is removed or longer than the recorded
     * length
     * @throws MediaException.LimitExceeded if the recorded length exceeds the limits
     */
    private byte[] fitXmp(XmpPacket xmp, long length) throws MediaException.Unsupported.Feature,
            MediaException.LimitExceeded {
        var unpadded = xmp != null ? xmp.toBytes().length : Long.MAX_VALUE;
        if (unpadded > length) {
            throw new MediaException.Unsupported.Feature("jxl", "the XMP packet of a jxl file with JPEG "
                    + "reconstruction data cannot be removed or grow past its length of " + length + " bytes");
        }
        LimitChecks.checkAllocationLimits(limits, length);
        // the padding is ASCII, one byte a character
        return xmp.toXml((int) (length - unpadded)).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Lists the top-level boxes of the container.
     *
     * @return the boxes, in file order
     * @throws MediaException.Malformed if a box header is truncated or invalid
     */
    private List<Box> boxes() throws MediaException.Malformed {
        var result = new ArrayList<Box>();
        var offset = 0L;
        while (offset < data.length) {
            if (data.length - offset < 8) {
                throw new MediaException.Malformed("truncated JPEG XL box header");
            }
            var at = (int) offset;
            var size = ByteArrays.u32be(data, at);
            var type = new String(data, at + 4, 4, StandardCharsets.ISO_8859_1);
            var header = 8;
            long boxSize;
            if (size == 1) {
                if (data.length - offset < 16) {
                    throw new MediaException.Malformed("truncated JPEG XL box header");
                }
                boxSize = ByteArrays.i64be(data, at + 8);
                header = 16;
            } else if (size == 0) {
                boxSize = data.length - offset;
            } else {
                boxSize = size;
            }
            if (boxSize < header || boxSize > data.length - offset) {
                throw new MediaException.Malformed("invalid JPEG XL box size " + boxSize + " at offset " + offset);
            }
            var kind = type;
            if (type.equals("brob") && boxSize >= header + 4) {
                kind = new String(data, at + header, 4, StandardCharsets.ISO_8859_1);
            }
            result.add(new Box(type, kind, offset, boxSize));
            offset += boxSize;
        }
        return result;
    }

    /**
     * Builds a box.
     *
     * @param type the four-character box type
     * @param payload the box content after its header
     * @return the box
     */
    private static byte[] box(String type, byte[] payload) {
        var header = boxHeader(type, payload.length);
        var result = new byte[header.length + payload.length];
        System.arraycopy(header, 0, result, 0, header.length);
        System.arraycopy(payload, 0, result, header.length, payload.length);
        return result;
    }

    /**
     * Builds a box header, with a 64-bit size when the box does not fit a 32-bit one.
     *
     * @param type the four-character box type
     * @param payloadLength the payload length
     * @return the header
     */
    private static byte[] boxHeader(String type, long payloadLength) {
        var large = payloadLength + 8 > 0xFFFF_FFFFL;
        var header = new byte[large ? 16 : 8];
        ByteArrays.put32be(header, 0, large ? 1 : payloadLength + 8);
        System.arraycopy(type.getBytes(StandardCharsets.ISO_8859_1), 0, header, 4, 4);
        if (large) {
            ByteArrays.put64be(header, 8, payloadLength + 16);
        }
        return header;
    }

    /**
     * Holds one top-level box.
     *
     * @param type the box type
     * @param kind the box type, or the type of the box a {@code brob} box compresses
     * @param offset the offset of the box
     * @param size the size of the box, header included
     */
    private record Box(String type, String kind, long offset, long size) {
        /**
         * {@return whether the box holds codestream data}
         */
        boolean isCodestream() {
            return type.equals("jxlc") || type.equals("jxlp");
        }
    }
}
