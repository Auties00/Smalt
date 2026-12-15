package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.jpeg.internal.JpegExif;
import com.github.auties00.smalt.image.jpeg.internal.JpegIcc;
import com.github.auties00.smalt.internal.edit.EditPlan;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.io.MediaSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Reads and rewrites the metadata segments of a JPEG file.
 *
 * <p>The segments between the start-of-image marker and the first start-of-scan marker are
 * parsed; everything from the start-of-scan marker on (the entropy-coded data, the end-of-image
 * marker and whatever follows it, such as the secondary images of a Multi-Picture Format file) is
 * copied unchanged. A rewrite replaces the segments of each changed kind at the position of the
 * first of them, and inserts the segments of a new kind after the {@code APP0} segments that open
 * the file.
 *
 * <p>JUMBF superboxes are carried in {@code APP11} JPEG XT marker segments (ISO/IEC 19566-5, D.2):
 * each segment holds the common identifier {@code JP}, the box instance number {@code En}, the
 * packet sequence number {@code Z} and the box header, then a part of the box; the segments of
 * one instance number joined in sequence order make the box. The C2PA manifest store is one such
 * box, rewritten as a kind of its own.
 *
 * <p>The offsets of a kept {@code APP2 MPF} segment, relative to the segment itself, are corrected
 * when the bytes between it and the scan change size.
 */
final class JpegFile<X extends Exception, Y extends Exception> implements ImageFile<X, Y> {
    /**
     * The identifier this editor writes before the EXIF block of an {@code APP1} segment.
     */
    static final byte[] EXIF_ID = "Exif\0\0".getBytes(StandardCharsets.ISO_8859_1);

    /**
     * The identifier of the XMP {@code APP1} segment.
     */
    static final byte[] XMP_ID = "http://ns.adobe.com/xap/1.0/\0".getBytes(StandardCharsets.ISO_8859_1);

    /**
     * The identifier of the Extended XMP {@code APP1} segments.
     */
    static final byte[] EXTENDED_XMP_ID = "http://ns.adobe.com/xmp/extension/\0".getBytes(StandardCharsets.ISO_8859_1);

    /**
     * The identifier of the Photoshop {@code APP13} segment.
     */
    static final byte[] PHOTOSHOP_ID = "Photoshop 3.0\0".getBytes(StandardCharsets.ISO_8859_1);

    /**
     * The identifier of the Multi-Picture Format {@code APP2} segment.
     */
    static final byte[] MPF_ID = "MPF\0".getBytes(StandardCharsets.ISO_8859_1);

    /**
     * The largest payload of a segment, bounded by its 16-bit length field.
     */
    static final int MAX_PAYLOAD = 65533;

    /**
     * The number of bytes of a JUMBF superbox each {@code APP11} segment carries, as the C2PA
     * reference implementation writes them; the header of the box is repeated before each part but
     * the first.
     */
    private static final int JUMBF_PART = 64000;

    /**
     * The length of the JPEG XT fields that open an {@code APP11} payload: the common identifier,
     * the box instance number and the packet sequence number.
     */
    private static final int JPEG_XT_FIELDS = 8;

    /**
     * The box instance number of a new C2PA manifest store, the one the C2PA reference
     * implementation writes.
     */
    private static final int C2PA_INSTANCE = 0x0211;

    /**
     * The kinds of segment the editor tells apart.
     */
    enum Kind {
        /**
         * {@code APP0 JFIF} or {@code JFXX}, which must open the file.
         */
        JFIF,

        /**
         * {@code APP1 Exif}.
         */
        EXIF,

        /**
         * The main XMP packet in {@code APP1}.
         */
        XMP,

        /**
         * A chunk of an Extended XMP packet in {@code APP1}.
         */
        XMP_EXTENDED,

        /**
         * A chunk of an ICC profile in {@code APP2}.
         */
        ICC,

        /**
         * The Multi-Picture Format index in {@code APP2}.
         */
        MPF,

        /**
         * Photoshop image resources in {@code APP13}, which carry IPTC-IIM data.
         */
        PHOTOSHOP,

        /**
         * {@code APP14 Adobe}, which tells how to convert the colors.
         */
        ADOBE,

        /**
         * A part of the C2PA manifest store in {@code APP11}.
         */
        C2PA,

        /**
         * Another application segment.
         */
        OTHER_APP,

        /**
         * A comment.
         */
        COMMENT,

        /**
         * A segment of the coding structure (tables, frame header, restart interval).
         */
        STRUCTURE
    }

    /**
     * The source.
     */
    private final Input<X, Y, ?> source;

    /**
     * The resource bounds.
     */
    private final MediaLimits limits;

    /**
     * The segments before the first scan, in order.
     */
    private final List<Segment> segments;

    /**
     * The offset of the first start-of-scan marker, or of the end of the file.
     */
    private final long scanStart;

    /**
     * The JUMBF superboxes of the {@code APP11} segments, keyed by box instance number, in the order
     * of their first segment.
     */
    private final Map<Integer, byte[]> jumbf;

    /**
     * The box instance number of the C2PA manifest store, or {@code -1}.
     */
    private final int c2paInstance;

    /**
     * Parses the segments before the first scan.
     *
     * @param source the JPEG file
     * @param limits the resource bounds
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the file does not start with a start-of-image marker or a
     * segment is corrupt
     * @throws MediaException if the content cannot be handled for another reason
     * @throws Y if the thread is interrupted while it waits for the input
     */
    JpegFile(Input<X, Y, ?> source, MediaLimits limits) throws X, MediaException, Y {
        this.source = source;
        this.limits = limits;
        var size = source.size();
        var head = ImageFiles.readAvailable(source, 0, 2);
        if (head.length < 2 || (head[0] & 0xFF) != 0xFF || (head[1] & 0xFF) != 0xD8) {
            throw new MediaException.Malformed("JPEG file without a start-of-image marker");
        }
        var list = new ArrayList<Segment>();
        var position = 2L;
        var total = 0L;
        long scan = size;
        while (position < size) {
            LimitChecks.checkEntries(limits, list.size() + 1L, "JPEG segments before the scan");
            var start = position;
            var bytes = ImageFiles.readAvailable(source, position, 2);
            if (bytes.length < 2 || (bytes[0] & 0xFF) != 0xFF) {
                throw new MediaException.Malformed("expected a JPEG marker at offset " + position);
            }
            position++;
            var marker = bytes[1] & 0xFF;
            while (marker == 0xFF) {
                position++;
                var next = ImageFiles.readAvailable(source, position, 1);
                if (next.length == 0) {
                    throw new MediaException.Malformed("JPEG file ends inside a marker");
                }
                marker = next[0] & 0xFF;
            }
            position++;
            if (marker == 0xDA || marker == 0xD9) {
                scan = start;
                break;
            }
            if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                list.add(new Segment(Kind.STRUCTURE, start, position - start, null, marker));
                continue;
            }
            var lengthBytes = ImageFiles.readAvailable(source, position, 2);
            if (lengthBytes.length < 2) {
                throw new MediaException.Malformed("JPEG file ends inside a segment header");
            }
            var length = ByteArrays.u16be(lengthBytes, 0);
            if (length < 2 || position + length > size) {
                throw new MediaException.Malformed("JPEG segment of " + length + " bytes at offset " + start + " is invalid");
            }
            byte[] payload = null;
            if ((marker >= 0xE0 && marker <= 0xEF) || marker == 0xFE) {
                total += length;
                LimitChecks.checkAllocation(limits, total);
                payload = ImageFiles.read(source, position + 2, length - 2, limits);
            }
            position += length;
            list.add(new Segment(classify(marker, payload), start, position - start, payload, marker));
        }
        this.jumbf = joinJumbf(list);
        var store = -1;
        for (var entry : jumbf.entrySet()) {
            var box = ImageFiles.jumbf(entry.getValue(), 0, entry.getValue().length, limits);
            if (box != null && box.type().equals(C2paManifestStore.TYPE)) {
                store = entry.getKey();
                break;
            }
        }
        this.c2paInstance = store;
        if (store >= 0) {
            for (var index = 0; index < list.size(); index++) {
                var segment = list.get(index);
                if (jumbfInstance(segment) == store) {
                    list.set(index, new Segment(Kind.C2PA, segment.offset(), segment.length(), segment.payload(),
                            segment.marker()));
                }
            }
        }
        this.segments = List.copyOf(list);
        this.scanStart = scan;
    }

    /**
     * Returns the box instance number of an {@code APP11} segment that carries a part of a JUMBF
     * superbox.
     *
     * @param segment the segment tested
     * @return the box instance number, or {@code -1} when the segment is not a JPEG XT segment of a
     * {@code jumb} box
     */
    private static int jumbfInstance(Segment segment) {
        var payload = segment.payload();
        if (segment.kind() != Kind.OTHER_APP || segment.marker() != 0xEB || payload.length < JPEG_XT_FIELDS + 8
                || payload[0] != 'J' || payload[1] != 'P'
                || !JumbfBox.SUPERBOX.equals(JumbfBox.type(payload, JPEG_XT_FIELDS))) {
            return -1;
        }
        return ByteArrays.u16be(payload, 2);
    }

    /**
     * Joins the {@code APP11} segments of each JUMBF superbox: the parts of one box instance number,
     * in packet sequence order, the box header that starts each part but the first dropped.
     *
     * @param segments the segments of the file
     * @return the joined boxes, keyed by box instance number in the order of their first segment; a
     * box whose parts do not add up to its declared length is left out
     */
    private static Map<Integer, byte[]> joinJumbf(List<Segment> segments) {
        var parts = new LinkedHashMap<Integer, TreeMap<Long, byte[]>>();
        for (var segment : segments) {
            var instance = jumbfInstance(segment);
            if (instance >= 0) {
                var payload = segment.payload();
                parts.computeIfAbsent(instance, _ -> new TreeMap<>()).putIfAbsent(ByteArrays.u32be(payload, 4), payload);
            }
        }
        var result = new LinkedHashMap<Integer, byte[]>();
        for (var entry : parts.entrySet()) {
            var out = new ByteArrayOutputStream();
            var complete = true;
            var first = true;
            for (var payload : entry.getValue().values()) {
                var header = ByteArrays.u32be(payload, JPEG_XT_FIELDS) == 1 ? 16 : 8;
                if (payload.length < JPEG_XT_FIELDS + header) {
                    complete = false;
                    break;
                }
                var start = first ? JPEG_XT_FIELDS : JPEG_XT_FIELDS + header;
                out.write(payload, start, payload.length - start);
                first = false;
            }
            var box = out.toByteArray();
            try {
                if (complete && JumbfBox.length(box, 0, box.length) == box.length) {
                    result.put(entry.getKey(), box);
                }
            } catch (MediaException.Malformed exception) {
                // a box whose parts do not add up is left out
            }
        }
        return result;
    }

    /**
     * Splits a JUMBF superbox into {@code APP11} segments.
     *
     * @param box the superbox
     * @param instance the box instance number
     * @return the segments, marker included
     */
    private static List<byte[]> jumbfSegments(byte[] box, int instance) throws MediaException.CapacityExceeded {
        var header = ByteArrays.u32be(box, 0) == 1 ? 16 : 8;
        var result = new ArrayList<byte[]>();
        var sequence = 1L;
        for (var offset = 0; offset < box.length; offset += JUMBF_PART, sequence++) {
            var length = Math.min(JUMBF_PART, box.length - offset);
            var repeated = offset == 0 ? 0 : header;
            var prefix = new byte[JPEG_XT_FIELDS + repeated];
            prefix[0] = 'J';
            prefix[1] = 'P';
            ByteArrays.put16be(prefix, 2, instance);
            ByteArrays.put32be(prefix, 4, sequence);
            System.arraycopy(box, 0, prefix, JPEG_XT_FIELDS, repeated);
            result.add(segment(0xEB, prefix, box, offset, length));
        }
        return result;
    }

    /**
     * Returns the box instance number of a new C2PA manifest store: the number of the store the
     * file has, or else {@link #C2PA_INSTANCE} when no other JUMBF superbox uses it, or else the
     * smallest number from 1 none uses.
     *
     * @return the box instance number
     */
    private int c2paInstance() {
        if (c2paInstance >= 0) {
            return c2paInstance;
        }
        if (!jumbf.containsKey(C2PA_INSTANCE)) {
            return C2PA_INSTANCE;
        }
        var instance = 1;
        while (jumbf.containsKey(instance)) {
            instance++;
        }
        return instance;
    }

    /**
     * Classifies a segment.
     *
     * @param marker the marker code
     * @param payload the payload of an application or comment segment, or {@code null}
     * @return the kind
     */
    private static Kind classify(int marker, byte[] payload) {
        return switch (marker) {
            case 0xE0 -> startsWith(payload, "JFIF\0") || startsWith(payload, "JFXX\0") ? Kind.JFIF : Kind.OTHER_APP;
            case 0xE1 -> payload != null && JpegExif.prefixLength(payload, 0, payload.length) != 0 ? Kind.EXIF
                    : startsWith(payload, XMP_ID) ? Kind.XMP
                    : startsWith(payload, EXTENDED_XMP_ID) ? Kind.XMP_EXTENDED : Kind.OTHER_APP;
            case 0xE2 -> payload != null && JpegIcc.matches(payload, 0, payload.length) ? Kind.ICC
                    : startsWith(payload, MPF_ID) ? Kind.MPF : Kind.OTHER_APP;
            case 0xED -> startsWith(payload, PHOTOSHOP_ID) ? Kind.PHOTOSHOP : Kind.OTHER_APP;
            case 0xEE -> startsWith(payload, "Adobe") ? Kind.ADOBE : Kind.OTHER_APP;
            case 0xFE -> Kind.COMMENT;
            default -> marker >= 0xE0 && marker <= 0xEF ? Kind.OTHER_APP : Kind.STRUCTURE;
        };
    }

    /**
     * Returns whether a payload starts with an identifier.
     *
     * @param payload the payload, or {@code null}
     * @param prefix the identifier
     * @return {@code true} on a match
     */
    private static boolean startsWith(byte[] payload, byte[] prefix) {
        return payload != null && payload.length >= prefix.length && Arrays.equals(payload, 0, prefix.length, prefix, 0,
                prefix.length);
    }

    /**
     * Returns whether a payload starts with an ISO-8859-1 identifier.
     *
     * @param payload the payload, or {@code null}
     * @param prefix the identifier
     * @return {@code true} on a match
     */
    private static boolean startsWith(byte[] payload, String prefix) {
        return startsWith(payload, prefix.getBytes(StandardCharsets.ISO_8859_1));
    }

    @Override
    public boolean holdsC2pa() {
        return true;
    }

    @Override
    public ImageMetadata metadata() throws MediaException {
        byte[] exif = null;
        byte[] xmpBytes = null;
        var extended = new ArrayList<byte[]>();
        var icc = new JpegIcc();
        var resources = new ArrayList<PhotoshopResources.Resource>();
        var comments = new ArrayList<String>();
        for (var segment : segments) {
            var payload = segment.payload();
            switch (segment.kind()) {
                case EXIF -> {
                    if (exif == null) {
                        exif = Arrays.copyOfRange(payload, JpegExif.PREFIX, payload.length);
                    }
                }
                case XMP -> {
                    if (xmpBytes == null) {
                        xmpBytes = Arrays.copyOfRange(payload, XMP_ID.length, payload.length);
                    }
                }
                case XMP_EXTENDED -> extended.add(payload);
                case ICC -> icc.add(payload, 0, payload.length);
                case PHOTOSHOP -> resources.addAll(PhotoshopResources.parse(payload, PHOTOSHOP_ID.length, payload.length));
                case COMMENT -> comments.add(ImageFiles.text(payload, 0, payload.length));
                default -> {
                }
            }
        }
        var xmp = xmpBytes != null ? ExtendedXmp.merge(xmpBytes, extended, limits) : null;
        var iptc = resources.isEmpty() ? null : PhotoshopResources.iptc(resources);
        var boxes = new ArrayList<JumbfBox>();
        for (var box : jumbf.values()) {
            var parsed = ImageFiles.jumbf(box, 0, box.length, limits);
            if (parsed != null) {
                boxes.add(parsed);
            }
        }
        return new ImageMetadata(ImageFormat.JPEG, exif, xmp, iptc, icc.profile(), comments, Map.of(), boxes);
    }

    /**
     * {@inheritDoc}
     *
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the file ends before a scan or an end-of-image marker, so that it holds
     * no image an edited copy could keep
     * @throws Y if the thread is interrupted while it waits for the input
     */
    @Override
    public EditPlan plan(Resolved target)
            throws X, MediaException.Malformed, MediaException.LimitExceeded, MediaException.CapacityExceeded, Y {
        if (scanStart >= source.size()) {
            throw new MediaException.Malformed("JPEG file ends before its image data");
        }
        var replacements = new EnumMap<Kind, List<byte[]>>(Kind.class);
        if (!(target.exif() instanceof ImageMetadataEdit.Change.Keep)) {
            replacements.put(Kind.EXIF, target.exifBytes() == null ? List.of()
                    : List.of(segment(0xE1, EXIF_ID, target.exifBytes(), 0, target.exifBytes().length)));
        }
        if (!(target.xmp() instanceof ImageMetadataEdit.Change.Keep)) {
            replacements.put(Kind.XMP, target.xmpPacket() == null ? List.of() : ExtendedXmp.segments(target.xmpPacket()));
        }
        if (!(target.icc() instanceof ImageMetadataEdit.Change.Keep)) {
            replacements.put(Kind.ICC, target.iccProfile() == null ? List.of() : JpegIcc.segments(target.iccProfile()));
        }
        if (!(target.iptc() instanceof ImageMetadataEdit.Change.Keep) || (target.removeOther() && hasKind(Kind.PHOTOSHOP))) {
            replacements.put(Kind.PHOTOSHOP, photoshopSegments(target));
        }
        if (!(target.comments() instanceof ImageMetadataEdit.Change.Keep)) {
            var list = new ArrayList<byte[]>();
            for (var comment : target.commentList()) {
                var bytes = comment.getBytes(StandardCharsets.UTF_8);
                list.add(segment(0xFE, new byte[0], bytes, 0, bytes.length));
            }
            replacements.put(Kind.COMMENT, list);
        }
        if (target.changesC2pa()) {
            var store = target.c2paBytes();
            replacements.put(Kind.C2PA, store == null ? List.of() : jumbfSegments(store, c2paInstance()));
        }
        var pieces = new ArrayList<Piece>();
        pieces.add(new Copy(0, 2));
        var emitted = EnumSet.noneOf(Kind.class);
        var anchored = false;
        var mpfPiece = -1;
        for (var segment : segments) {
            if (!anchored && segment.kind() != Kind.JFIF) {
                emitNew(replacements, emitted, pieces);
                anchored = true;
            }
            var kind = segment.kind() == Kind.XMP_EXTENDED ? Kind.XMP : segment.kind();
            if (replacements.containsKey(kind)) {
                if (emitted.add(kind)) {
                    addAll(pieces, replacements.get(kind));
                }
                continue;
            }
            if (target.removeOther() && kind == Kind.OTHER_APP) {
                continue;
            }
            if (kind == Kind.MPF && mpfPiece < 0) {
                mpfPiece = pieces.size();
            }
            pieces.add(new Copy(segment.offset(), segment.length()));
        }
        if (!anchored) {
            emitNew(replacements, emitted, pieces);
        }
        if (mpfPiece >= 0) {
            patchMultiPicture(pieces, mpfPiece);
        }
        var plan = EditPlan.builder();
        for (var piece : pieces) {
            switch (piece) {
                case Bytes(var bytes) -> plan.bytes(bytes);
                case Copy(var offset, var length) -> plan.copy(offset, length);
            }
        }
        plan.copy(scanStart, source.size() - scanStart);
        return plan.build();
    }

    /**
     * Returns whether the file has a segment of a kind.
     *
     * @param kind the kind of segment to look for
     * @return {@code true} when present
     */
    private boolean hasKind(Kind kind) {
        for (var segment : segments) {
            if (segment.kind() == kind) {
                return true;
            }
        }
        return false;
    }

    /**
     * Emits the replacement segments of the kinds the file lacks, in canonical order.
     *
     * @param replacements the replacement segments by kind
     * @param emitted the kinds already emitted, updated
     * @param pieces the output pieces
     */
    private void emitNew(Map<Kind, List<byte[]>> replacements, EnumSet<Kind> emitted, List<Piece> pieces) {
        for (var kind : new Kind[]{Kind.C2PA, Kind.EXIF, Kind.XMP, Kind.ICC, Kind.PHOTOSHOP, Kind.COMMENT}) {
            if (replacements.containsKey(kind) && !hasKind(kind) && !(kind == Kind.XMP && hasKind(Kind.XMP_EXTENDED))
                    && emitted.add(kind)) {
                addAll(pieces, replacements.get(kind));
            }
        }
    }

    /**
     * Builds the Photoshop segments for the resolved IPTC data.
     *
     * @param target the resolved metadata
     * @return the segments, empty when nothing remains
     * @throws MediaException.CapacityExceeded if the resources exceed one segment
     */
    private List<byte[]> photoshopSegments(Resolved target) throws MediaException.CapacityExceeded {
        var resources = new ArrayList<PhotoshopResources.Resource>();
        for (var segment : segments) {
            if (segment.kind() == Kind.PHOTOSHOP) {
                resources.addAll(PhotoshopResources.parse(segment.payload(), PHOTOSHOP_ID.length, segment.payload().length));
            }
        }
        List<PhotoshopResources.Resource> updated = switch (target.iptc()) {
            case ImageMetadataEdit.Change.Keep<IptcData> _ -> resources;
            case ImageMetadataEdit.Change.Remove<IptcData> _ -> PhotoshopResources.withIptc(resources, null);
            case ImageMetadataEdit.Change.Replace<IptcData>(var iptc) -> PhotoshopResources.withIptc(resources, iptc);
        };
        if (target.removeOther()) {
            updated = target.iptc() instanceof ImageMetadataEdit.Change.Replace
                    ? PhotoshopResources.withIptc(List.of(), target.iptcData()) : List.of();
        }
        if (updated.isEmpty()) {
            return List.of();
        }
        var bytes = PhotoshopResources.encode(updated);
        if (bytes.length + PHOTOSHOP_ID.length > MAX_PAYLOAD) {
            throw new MediaException.CapacityExceeded("Photoshop resources of " + bytes.length + " bytes exceed a JPEG segment");
        }
        return List.of(segment(0xED, PHOTOSHOP_ID, bytes, 0, bytes.length));
    }

    /**
     * Appends new segments to the output pieces.
     *
     * @param pieces the output pieces
     * @param segments the segments, marker included
     */
    private static void addAll(List<Piece> pieces, List<byte[]> segments) {
        for (var segment : segments) {
            pieces.add(new Bytes(segment));
        }
    }

    /**
     * Builds a segment.
     *
     * @param marker the marker code
     * @param prefix the identifier written before the data
     * @param data the bytes holding the data
     * @param offset the index of the data
     * @param length the length of the data
     * @return the segment, marker included
     * @throws MediaException.CapacityExceeded if the payload exceeds a segment
     */
    static byte[] segment(int marker, byte[] prefix, byte[] data, int offset, int length)
            throws MediaException.CapacityExceeded {
        var payload = prefix.length + length;
        if (payload > MAX_PAYLOAD) {
            throw new MediaException.CapacityExceeded("JPEG segment payload of " + payload + " bytes exceeds " + MAX_PAYLOAD);
        }
        var segment = new byte[4 + payload];
        segment[0] = (byte) 0xFF;
        segment[1] = (byte) marker;
        segment[2] = (byte) ((payload + 2) >>> 8);
        segment[3] = (byte) (payload + 2);
        System.arraycopy(prefix, 0, segment, 4, prefix.length);
        System.arraycopy(data, offset, segment, 4 + prefix.length, length);
        return segment;
    }

    /**
     * Corrects the image offsets of a kept Multi-Picture Format segment by the change in size of
     * the bytes between it and the scan.
     *
     * @param pieces the output pieces, the MPF segment being a copied range
     * @param index the index of the MPF piece
     */
    private void patchMultiPicture(List<Piece> pieces, int index)
            throws X, MediaException.Malformed, MediaException.LimitExceeded, Y {
        var range = (Copy) pieces.get(index);
        var after = 0L;
        for (var i = index + 1; i < pieces.size(); i++) {
            after += pieces.get(i).length();
        }
        var delta = after - (scanStart - range.offset() - range.length());
        if (delta == 0) {
            return;
        }
        var segment = ImageFiles.read(source, range.offset(), range.length(), limits);
        var markerEnd = 0;
        while (markerEnd < segment.length && (segment[markerEnd] & 0xFF) == 0xFF) {
            markerEnd++;
        }
        var header = markerEnd + 1 + 2 + MPF_ID.length;
        if (MultiPicture.shift(segment, header, delta)) {
            pieces.set(index, new Bytes(segment));
        }
    }

    /**
     * Holds one segment.
     *
     * @param kind what the segment holds
     * @param offset the offset of the segment, fill bytes included
     * @param length the length of the segment, marker and fill bytes included
     * @param payload the payload of an application or comment segment, or {@code null}
     * @param marker the marker code
     */
    private record Segment(Kind kind, long offset, long length, byte[] payload, int marker) {
    }

    /**
     * One part of the rewritten file before the scan.
     */
    private sealed interface Piece permits Bytes, Copy {
        /**
         * {@return the number of bytes the piece adds to the output}
         */
        long length();
    }

    /**
     * New bytes, a segment written by the editor.
     *
     * @param data the bytes, marker included
     */
    private record Bytes(byte[] data) implements Piece {
        @Override
        public long length() {
            return data.length;
        }
    }

    /**
     * A range of the source copied unchanged.
     *
     * @param offset the offset of the first byte
     * @param length the number of bytes
     */
    private record Copy(long offset, long length) implements Piece {
    }
}
