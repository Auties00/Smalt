package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.edit.EditPlan;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.io.ByteWriter;
import com.github.auties00.smalt.internal.io.FourCc;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.io.MediaSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.LongUnaryOperator;

/**
 * Replaces the EXIF and XMP items and the ICC color property of the primary item of a HEIC or
 * AVIF file (ISO/IEC 23008-12).
 *
 * <p>The top-level {@code meta} box is rebuilt: the item information ({@code iinf}), locations
 * ({@code iloc}), references ({@code iref}) and property associations ({@code ipma}) lose the
 * removed items and gain the new ones, which describe the primary item through {@code cdsc}
 * references and keep their data in a new {@code mdat} box appended to the file (before the
 * {@code mfra} box that ends a fragmented file, which readers locate from the end). The absolute
 * offsets of the other items move with the change in size of {@code meta}; the bytes of the
 * removed items are zeroed, so a removed GPS position leaves no trace. The image data is copied
 * unchanged.
 *
 * <p>A new ICC profile replaces the {@code colr} property of type {@code prof} or {@code rICC}
 * the primary item is associated with, in place when no other item shares it, or is added to
 * {@code ipco} and associated with the primary item before its transformative properties; a
 * removed profile loses its association, and its property is dropped when no other item uses it.
 * The {@code nclx} {@code colr} property, which carries the matrix and range the decoding needs,
 * is kept either way.
 *
 * <p>The tracks of an image sequence ({@code moov}, and the {@code moof} and {@code mfra} boxes
 * of a fragmented one) are kept: the absolute offsets they hold ({@code stco}, {@code co64} and
 * {@code saio} chunk and auxiliary-information offsets, {@code tfhd} base data offsets and
 * {@code tfra} fragment offsets) move with the data they point at; the offsets a track fragment
 * holds relative to its base ({@code trun} data offsets and the {@code saio} offsets of a
 * {@code traf}) stay as they are.
 *
 * <p>The C2PA manifest store is held in a top-level {@code uuid} box of extended type
 * {@code d8fec3d6-1b0e-483c-9297-5828877ec481} and purpose {@code manifest} (C2PA Technical
 * Specification 2.2, A.5): the purpose, an 8-byte offset of the auxiliary {@code merkle} boxes, zero
 * here, and the store. A new store replaces that box in place, or is written right after
 * {@code ftyp}; the absolute offsets after the box move with the change in its size, as they do
 * for {@code meta}.
 */
final class HeifMetaEditor<X extends Exception, Y extends Exception> {
    /**
     * The content type of XMP items.
     */
    static final String XMP_TYPE = "application/rdf+xml";

    /**
     * The extended type of the C2PA {@code uuid} boxes.
     */
    private static final byte[] C2PA_UUID = {(byte) 0xD8, (byte) 0xFE, (byte) 0xC3, (byte) 0xD6, 0x1B, 0x0E, 0x48, 0x3C,
            (byte) 0x92, (byte) 0x97, 0x58, 0x28, (byte) 0x87, 0x7E, (byte) 0xC4, (byte) 0x81};

    /**
     * The purpose of the C2PA {@code uuid} box that holds the manifest store.
     */
    private static final String MANIFEST_PURPOSE = "manifest";

    /**
     * The source.
     */
    private final Input<X, Y, ?> source;

    /**
     * The offset of the {@code meta} box.
     */
    private final long metaOffset;

    /**
     * The size of the {@code meta} box.
     */
    private final long metaSize;

    /**
     * The bytes of the {@code meta} box.
     */
    private final byte[] meta;

    /**
     * The children of {@code meta}: type, offset within {@link #meta} and size.
     */
    private final List<Object[]> children;

    /**
     * The resource bounds.
     */
    private final MediaLimits limits;

    /**
     * The offset and size of every top-level {@code moov}, {@code moof} and {@code mfra} box.
     */
    private final List<long[]> tracks;

    /**
     * The offset of the {@code mfra} box that ends the file, which readers find through the
     * {@code mfro} box at the end of the file, or the size of the file when no such box ends it;
     * the data of new items goes before it.
     */
    private final long tail;

    /**
     * The end of the {@code ftyp} box that opens the file, or {@code -1} when none opens it.
     */
    private final long ftypEnd;

    /**
     * The offset and size of the C2PA {@code uuid} box of the manifest store, or {@code null}.
     */
    private final long[] c2pa;

    /**
     * Parses the top-level boxes and the {@code meta} box.
     *
     * @param source the HEIF file
     * @param limits the resource bounds
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the boxes are corrupt or {@code meta} is missing from a
     * file without tracks
     * @throws MediaException.Unsupported if the file is an image sequence without a {@code meta}
     * box
     * @throws MediaException if the content cannot be handled for another reason
     * @throws Y if the thread is interrupted while it waits for the input
     */
    HeifMetaEditor(Input<X, Y, ?> source, MediaLimits limits) throws X, MediaException, Y {
        this.source = source;
        this.limits = limits;
        this.tracks = new ArrayList<>();
        var size = source.size();
        var position = 0L;
        var count = 0;
        long found = -1;
        long foundSize = -1;
        var last = "";
        var lastOffset = 0L;
        var firstEnd = -1L;
        long[] store = null;
        while (size - position >= 8) {
            LimitChecks.checkEntries(limits, ++count, "top-level HEIF boxes");
            var header = ImageFiles.readAvailable(source, position, 16);
            long boxSize = u32(header, 0);
            if (boxSize == 1 && header.length == 16) {
                boxSize = ByteArrays.i64be(header, 8);
            } else if (boxSize == 0) {
                boxSize = size - position;
            }
            if (boxSize < 8 || boxSize > size - position) {
                throw new MediaException.Malformed("invalid HEIF box size " + boxSize + " at offset " + position);
            }
            var type = new String(header, 4, 4, StandardCharsets.ISO_8859_1);
            if (type.equals("moov") || type.equals("moof") || type.equals("mfra")) {
                tracks.add(new long[]{position, boxSize});
            }
            if (type.equals("meta") && found < 0) {
                found = position;
                foundSize = boxSize;
            }
            if (position == 0 && type.equals("ftyp")) {
                firstEnd = boxSize;
            }
            if (type.equals("uuid") && store == null && c2paStore(source, position, boxSize, limits) != null) {
                store = new long[]{position, boxSize};
            }
            last = type;
            lastOffset = position;
            position += boxSize;
        }
        this.tail = last.equals("mfra") && position == size && lastOffset > found ? lastOffset : size;
        if (found < 0 && !tracks.isEmpty()) {
            throw new MediaException.Unsupported.Feature("heif", "a HEIF image sequence without a primary item cannot be edited");
        }
        if (found < 0) {
            throw new MediaException.Malformed("HEIF file without a meta box");
        }
        this.ftypEnd = firstEnd;
        this.c2pa = store;
        this.metaOffset = found;
        this.metaSize = foundSize;
        this.meta = ImageFiles.read(source, found, foundSize, limits);
        var headerSize = u32(meta, 0) == 1 ? 16 : 8;
        this.children = new ArrayList<>();
        var at = headerSize + 4;
        while (meta.length - at >= 8) {
            LimitChecks.checkEntries(limits, children.size() + 1L, "children of a HEIF meta box");
            long childSize = u32(meta, at);
            if (childSize < 8 || childSize > meta.length - at) {
                throw new MediaException.Malformed("invalid HEIF meta child size " + childSize);
            }
            children.add(new Object[]{new String(meta, at + 4, 4, StandardCharsets.ISO_8859_1), at, (int) childSize});
            at += (int) childSize;
        }
    }

    /**
     * Reads the C2PA manifest store of a top-level {@code uuid} box.
     *
     * @param source the HEIF file
     * @param offset the offset of the box
     * @param size the size of the box
     * @param limits the resource bounds
     * @return the superbox of the store, or {@code null} when the box is not a C2PA box of purpose
     * {@code manifest} holding a well-formed store
     */
    static <X extends Exception, Y extends Exception> JumbfBox c2paStore(Input<X, Y, ?> source, long offset, long size,
            MediaLimits limits) throws X, MediaException, Y {
        var head = ImageFiles.readAvailable(source, offset, 16);
        var header = head.length >= 8 && u32(head, 0) == 1 ? 16 : 8;
        var purposeStart = header + 16 + 4;
        if (size < purposeStart + MANIFEST_PURPOSE.length() + 1 + 8) {
            return null;
        }
        var id = ImageFiles.readAvailable(source, offset + header, 16);
        if (!Arrays.equals(id, C2PA_UUID)) {
            return null;
        }
        var box = ImageFiles.read(source, offset, size, limits);
        var purpose = MANIFEST_PURPOSE.getBytes(StandardCharsets.ISO_8859_1);
        if (!Arrays.equals(box, purposeStart, purposeStart + purpose.length, purpose, 0, purpose.length)
                || box[purposeStart + purpose.length] != 0) {
            return null;
        }
        var store = purposeStart + purpose.length + 1 + 8;
        var superbox = ImageFiles.jumbf(box, store, box.length - store, limits);
        return superbox != null && superbox.type().equals(C2paManifestStore.TYPE) ? superbox : null;
    }

    /**
     * Builds the C2PA {@code uuid} box of a manifest store.
     *
     * @param store the superbox of the store
     * @return the box
     */
    private static byte[] c2paBox(byte[] store) {
        var box = new ByteWriter(store.length + 64);
        box.begin(FourCc.of("uuid"));
        box.bytes(C2PA_UUID);
        box.u32be(0);
        box.bytes(MANIFEST_PURPOSE.getBytes(StandardCharsets.ISO_8859_1));
        box.u8(0);
        box.zeros(8);
        box.bytes(store);
        box.end();
        return box.toByteArray();
    }

    /**
     * Plans the output with the EXIF and XMP items and the ICC profile of the primary item
     * replaced.
     *
     * @param replaceExif whether the EXIF items change
     * @param exif the new EXIF block, or {@code null} to remove the items
     * @param replaceXmp whether the XMP items change
     * @param xmp the new XMP packet bytes, or {@code null} to remove the items
     * @param replaceIcc whether the ICC profile changes
     * @param icc the new ICC profile, or {@code null} to remove it
     * @param replaceC2pa whether the C2PA manifest store changes
     * @param store the superbox of the new store, or {@code null} to remove it
     * @return the plan
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if an item box or a track box is corrupt
     * @throws MediaException.Unsupported.Feature if the file has no primary item, or a track holds item
     * locations of its own
     * @throws MediaException.LimitExceeded if a moved offset no longer fits its field
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws Y if the thread is interrupted while it waits for the input
     */
    EditPlan plan(boolean replaceExif, byte[] exif, boolean replaceXmp, byte[] xmp, boolean replaceIcc, byte[] icc,
            boolean replaceC2pa, byte[] store)
            throws X, MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded, Y {
        var iloc = Iloc.parse(child("iloc"), limits);
        var infos = parseInfos(child("iinf"), limits);
        var pitm = child("pitm");
        if (pitm == null || pitm.length < 14) {
            throw new MediaException.Unsupported.Feature("heif", "a HEIF file without a primary item cannot be edited");
        }
        var primary = (pitm[8] & 0xFF) == 0 ? u16(pitm, 12) : u32(pitm, 12);
        var removed = new HashSet<Long>();
        var maxId = 0L;
        for (var info : infos) {
            maxId = Math.max(maxId, info.id());
            if ((replaceExif && info.type().equals("Exif")) || (replaceXmp && info.type().equals("mime")
                    && info.contentType().toLowerCase(Locale.ROOT).startsWith(XMP_TYPE))) {
                removed.add(info.id());
            }
        }
        var added = new ArrayList<Object[]>();
        if (replaceExif && exif != null) {
            var payload = new byte[4 + exif.length];
            System.arraycopy(exif, 0, payload, 4, exif.length);
            added.add(new Object[]{++maxId, "Exif", "", payload});
        }
        if (replaceXmp && xmp != null) {
            added.add(new Object[]{++maxId, "mime", XMP_TYPE, xmp});
        }
        if (!added.isEmpty()) {
            checkExtents(iloc, removed);
        }
        var wide = maxId > 0xFFFF || primary > 0xFFFF;
        var zeros = new ArrayList<long[]>();
        var idatZeros = new ArrayList<long[]>();
        for (var item : iloc.items()) {
            if (!removed.contains(item.id())) {
                continue;
            }
            for (var extent : item.extents()) {
                var range = new long[]{item.baseOffset() + extent[0], extent[1]};
                if (item.method() == 0) {
                    zeros.add(range);
                } else if (item.method() == 1) {
                    idatZeros.add(range);
                }
            }
        }
        var newDataLength = 0L;
        for (var item : added) {
            newDataLength += ((byte[]) item[3]).length;
        }
        var colors = new IccChange(replaceIcc, icc);
        var metaEnd = metaOffset + metaSize;
        var c2paStart = 0L;
        var c2paEnd = 0L;
        var c2paBox = new byte[0];
        if (replaceC2pa) {
            if (c2pa == null && ftypEnd < 0) {
                throw new MediaException.Unsupported.Feature("heif", "a HEIF file that does not start with an ftyp box "
                        + "cannot hold a C2PA manifest store");
            }
            c2paStart = c2pa != null ? c2pa[0] : ftypEnd;
            c2paEnd = c2pa != null ? c2pa[0] + c2pa[1] : ftypEnd;
            c2paBox = store != null ? c2paBox(store) : c2paBox;
        }
        var c2paDelta = c2paBox.length - (c2paEnd - c2paStart);
        var draft = buildMeta(iloc, infos, removed, added, primary, wide, offset -> offset, 0, idatZeros, colors);
        var delta = draft.length - metaSize;
        var cut = c2paEnd;
        LongUnaryOperator moved = offset -> offset + (offset >= metaEnd ? delta : 0) + (offset >= cut ? c2paDelta : 0);
        var mdatStart = moved.applyAsLong(tail);
        var built = buildMeta(iloc, infos, removed, added, primary, wide, moved, mdatStart + 8, idatZeros, colors);
        zeros.sort((a, b) -> Long.compare(a[0], b[0]));
        var patched = new ArrayList<Object[]>();
        for (var track : tracks) {
            var bytes = ImageFiles.read(source, track[0], track[1], limits);
            // the shift of the later position first, so that the earlier one sees original offsets
            if (cut <= metaOffset) {
                shift(bytes, metaEnd, delta);
                shift(bytes, cut, c2paDelta);
            } else {
                shift(bytes, cut, c2paDelta);
                shift(bytes, metaEnd, delta);
            }
            patched.add(new Object[]{track[0], bytes});
        }
        var mdat = new byte[0];
        if (!added.isEmpty()) {
            var writer = new ByteWriter((int) Math.min(Integer.MAX_VALUE - 8, 8 + newDataLength));
            writer.begin(FourCc.of("mdat"));
            for (var item : added) {
                writer.bytes((byte[]) item[3]);
            }
            writer.end();
            mdat = writer.toByteArray();
        }
        var splices = new ArrayList<Object[]>();
        splices.add(new Object[]{metaOffset, metaEnd, built});
        splices.add(new Object[]{tail, tail, mdat});
        if (replaceC2pa) {
            splices.add(new Object[]{c2paStart, c2paEnd, c2paBox});
        }
        // a zero-length insertion goes before a replaced box that starts at the same offset
        splices.sort(Comparator.comparingLong((Object[] splice) -> (long) splice[0])
                .thenComparingLong(splice -> (long) splice[1]));
        var plan = EditPlan.builder();
        var position = 0L;
        for (var splice : splices) {
            copyPatched(plan, position, (long) splice[0], zeros, patched);
            var bytes = (byte[]) splice[2];
            if (bytes.length > 0) {
                plan.bytes(bytes);
            }
            position = (long) splice[1];
        }
        copyPatched(plan, position, source.size(), zeros, patched);
        return plan.build();
    }

    /**
     * Checks that the data of every kept item lies inside the file, since the new items are written at its end, where
     * a reader would take them for the part that is missing.
     *
     * @param iloc the parsed locations
     * @param removed the identifiers of the removed items
     * @throws MediaException.Malformed if an extent of a kept item runs past the end of the file
     */
    private void checkExtents(Iloc iloc, Set<Long> removed) throws MediaException.Malformed {
        var size = source.size();
        for (var item : iloc.items()) {
            if (item.method() != 0 || item.reference() != 0 || removed.contains(item.id())) {
                continue;
            }
            for (var extent : item.extents()) {
                var start = item.baseOffset() + extent[0];
                if (extent[1] != 0 && (start < 0 || extent[1] < 0 || start > size - extent[1])) {
                    throw new MediaException.Malformed("item " + item.id() + " runs past the end of the HEIF file, where "
                            + "the edit would write metadata");
                }
            }
        }
    }

    /**
     * Shifts the offsets of a track box.
     *
     * @param box the track box, patched in place
     * @param from the first original offset that moves
     * @param delta the shift
     */
    private static void shift(byte[] box, long from, long delta)
            throws MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.CapacityExceeded {
        if (delta != 0) {
            TrackOffsets.shift(box, from, delta);
        }
    }

    /**
     * Copies a range of the original, writing the patched track boxes in place of the original
     * ones and zeros over the parts of removed items.
     *
     * @param plan the plan receiving the pieces
     * @param start the offset of the range
     * @param end the end of the range
     * @param zeros the ranges of removed items, sorted by offset
     * @param patched the patched track boxes: offset and bytes, in file order
     */
    private static void copyPatched(EditPlan.Builder plan, long start, long end, List<long[]> zeros,
            List<Object[]> patched) {
        var position = start;
        for (var box : patched) {
            var offset = (long) box[0];
            var bytes = (byte[]) box[1];
            if (offset < start || offset >= end) {
                continue;
            }
            copyZeroed(plan, position, offset, zeros);
            plan.bytes(bytes);
            position = offset + bytes.length;
        }
        copyZeroed(plan, position, end, zeros);
    }

    /**
     * Copies a range of the original, writing zeros over the parts of removed items.
     *
     * @param plan the plan receiving the pieces
     * @param start the offset of the range
     * @param end the end of the range
     * @param zeros the ranges of removed items, sorted by offset
     */
    private static void copyZeroed(EditPlan.Builder plan, long start, long end, List<long[]> zeros) {
        var position = start;
        for (var range : zeros) {
            var from = Math.max(position, range[0]);
            var to = Math.min(end, range[0] + range[1]);
            if (to <= from) {
                continue;
            }
            plan.copy(position, from - position);
            for (var at = from; at < to; at += Integer.MAX_VALUE / 2) {
                plan.bytes(new byte[(int) Math.min(Integer.MAX_VALUE / 2, to - at)]);
            }
            position = to;
        }
        plan.copy(position, end - position);
    }

    /**
     * Builds the new {@code meta} box.
     *
     * @param iloc the parsed locations
     * @param infos the parsed item information
     * @param removed the identifiers of the removed items
     * @param added the new items: identifier, type, content type and data
     * @param primary the primary item identifier
     * @param wide whether identifiers need 32 bits
     * @param moved the new position of each original absolute offset
     * @param dataStart the offset of the new items' data
     * @param idatZeros the ranges of the {@code idat} data to zero
     * @param colors the change of the primary item's ICC profile
     * @return the box
     */
    private byte[] buildMeta(Iloc iloc, List<Info> infos, Set<Long> removed, List<Object[]> added, long primary,
            boolean wide, LongUnaryOperator moved, long dataStart, List<long[]> idatZeros, IccChange colors)
            throws MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded {
        var body = new ByteWriter(meta.length + 256);
        var headerSize = u32(meta, 0) == 1 ? 16 : 8;
        body.begin(FourCc.of("meta"));
        body.bytes(meta, headerSize, 4);
        var irefWritten = false;
        for (var child : children) {
            var type = (String) child[0];
            var offset = (int) child[1];
            var size = (int) child[2];
            switch (type) {
                case "iloc" -> iloc.encode(body, removed, added, moved, dataStart);
                case "iinf" -> encodeInfos(body, meta, offset, infos, removed, added);
                case "iref" -> {
                    encodeReferences(body, Arrays.copyOfRange(meta, offset, offset + size), removed, added, primary,
                            wide, limits);
                    irefWritten = true;
                }
                case "iprp" -> ItemProperties.encode(body, Arrays.copyOfRange(meta, offset, offset + size), removed,
                        primary,
                        colors.replace(), colors.icc(), limits);
                case "idat" -> {
                    var idat = Arrays.copyOfRange(meta, offset, offset + size);
                    for (var range : idatZeros) {
                        var from = 8 + range[0];
                        for (var at = from; at < from + range[1] && at < idat.length; at++) {
                            if (at >= 8) {
                                idat[(int) at] = 0;
                            }
                        }
                    }
                    body.bytes(idat);
                }
                default -> body.bytes(meta, offset, size);
            }
            if (type.equals("iinf") && !added.isEmpty() && child("iref") == null && !irefWritten) {
                encodeReferences(body, null, removed, added, primary, wide, limits);
                irefWritten = true;
            }
        }
        body.end();
        return body.toByteArray();
    }

    /**
     * Returns the bytes of the first child of {@code meta} with a type.
     *
     * @param type the four-character box type
     * @return the box, or {@code null}
     */
    private byte[] child(String type) {
        for (var child : children) {
            if (child[0].equals(type)) {
                var offset = (int) child[1];
                return Arrays.copyOfRange(meta, offset, offset + (int) child[2]);
            }
        }
        return null;
    }

    /**
     * Parses the item information entries.
     *
     * @param iinf the {@code iinf} box
     * @param limits the bounds of the box
     * @return the entries
     * @throws MediaException.Malformed if the box is missing or corrupt
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     */
    private static List<Info> parseInfos(byte[] iinf, MediaLimits limits)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        if (iinf == null || iinf.length < 14) {
            throw new MediaException.Malformed("HEIF file without an iinf box");
        }
        var version = iinf[8] & 0xFF;
        var at = version == 0 ? 14 : 16;
        var result = new ArrayList<Info>();
        while (iinf.length - at >= 8) {
            LimitChecks.checkEntries(limits, result.size() + 1L, "items of a HEIF iinf box");
            var size = (int) u32(iinf, at);
            if (size < 8 || size > iinf.length - at) {
                throw new MediaException.Malformed("invalid HEIF infe box size " + size);
            }
            var infeVersion = iinf[at + 8] & 0xFF;
            if (infeVersion < 2 || size < 20) {
                result.add(new Info(-1, "", "", at, size));
                at += size;
                continue;
            }
            var idSize = infeVersion == 2 ? 2 : 4;
            var position = at + 12;
            var id = idSize == 2 ? u16(iinf, position) : u32(iinf, position);
            position += idSize + 2;
            if (position + 4 > at + size) {
                throw new MediaException.Malformed("truncated HEIF infe box");
            }
            var type = new String(iinf, position, 4, StandardCharsets.ISO_8859_1);
            position += 4;
            var contentType = "";
            var nameEnd = terminator(iinf, position, at + size);
            if (type.equals("mime") && nameEnd + 1 < at + size) {
                var typeEnd = terminator(iinf, nameEnd + 1, at + size);
                contentType = new String(iinf, nameEnd + 1, typeEnd - nameEnd - 1, StandardCharsets.UTF_8);
            }
            result.add(new Info(id, type, contentType, at, size));
            at += size;
        }
        return result;
    }

    /**
     * Writes the item information box without the removed items and with the new ones.
     *
     * @param out the destination
     * @param meta the bytes of {@code meta}
     * @param offset the offset of {@code iinf} within {@code meta}
     * @param infos the parsed entries
     * @param removed the removed identifiers
     * @param added the new items
     */
    private static void encodeInfos(ByteWriter out, byte[] meta, int offset, List<Info> infos, Set<Long> removed,
                                    List<Object[]> added) {
        var version = meta[offset + 8] & 0xFF;
        var count = (long) added.size();
        for (var info : infos) {
            if (!removed.contains(info.id())) {
                count++;
            }
        }
        var wideCount = version != 0 || count > 0xFFFF;
        out.beginFull(FourCc.of("iinf"), wideCount ? 1 : 0, 0);
        uint(out, count, wideCount ? 4 : 2);
        for (var info : infos) {
            if (!removed.contains(info.id())) {
                out.bytes(meta, offset + info.offset(), info.size());
            }
        }
        for (var item : added) {
            var id = (long) item[0];
            var type = (String) item[1];
            var contentType = (String) item[2];
            out.beginFull(FourCc.of("infe"), id > 0xFFFF ? 3 : 2, 0);
            uint(out, id, id > 0xFFFF ? 4 : 2);
            out.u16be(0);
            out.bytes(type.getBytes(StandardCharsets.ISO_8859_1));
            out.u8(0);
            if (!contentType.isEmpty()) {
                out.cString(contentType);
            }
            out.end();
        }
        out.end();
    }

    /**
     * Writes the item reference box without references from or to removed items and with a
     * {@code cdsc} reference from every new item to the primary item; nothing is written when no
     * reference remains.
     *
     * @param out the destination
     * @param iref the old box, or {@code null}
     * @param removed the removed identifiers
     * @param added the new items
     * @param primary the primary item identifier
     * @param wide whether identifiers need 32 bits
     * @param limits the bounds of the box
     * @throws MediaException.Malformed if the old box is corrupt
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     */
    private static void encodeReferences(ByteWriter out, byte[] iref, Set<Long> removed, List<Object[]> added,
                                         long primary, boolean wide, MediaLimits limits)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        var references = new ArrayList<Object[]>();
        var version = 0;
        if (iref != null) {
            if (iref.length < 12) {
                throw new MediaException.Malformed("truncated HEIF iref box");
            }
            version = iref[8] & 0xFF;
            var idSize = version == 0 ? 2 : 4;
            var at = 12;
            while (iref.length - at >= 8 + idSize + 2) {
                LimitChecks.checkEntries(limits, references.size() + 1L, "references of a HEIF iref box");
                var size = (int) u32(iref, at);
                if (size < 8 + idSize + 2 || size > iref.length - at) {
                    throw new MediaException.Malformed("invalid HEIF reference box size " + size);
                }
                var type = new String(iref, at + 4, 4, StandardCharsets.ISO_8859_1);
                var from = idSize == 2 ? u16(iref, at + 8) : u32(iref, at + 8);
                var count = u16(iref, at + 8 + idSize);
                var targets = new ArrayList<Long>();
                var position = at + 8 + idSize + 2;
                for (var i = 0; i < count && position + idSize <= at + size; i++) {
                    var to = idSize == 2 ? u16(iref, position) : u32(iref, position);
                    if (!removed.contains(to)) {
                        targets.add(to);
                    }
                    position += idSize;
                }
                if (!removed.contains(from) && !targets.isEmpty()) {
                    references.add(new Object[]{type, from, targets});
                }
                at += size;
            }
        }
        for (var item : added) {
            references.add(new Object[]{"cdsc", item[0], List.of(primary)});
        }
        if (references.isEmpty()) {
            return;
        }
        var idSize = version == 1 || wide ? 4 : 2;
        out.beginFull(FourCc.of("iref"), idSize == 4 ? 1 : 0, 0);
        for (var reference : references) {
            @SuppressWarnings("unchecked")
            var targets = (List<Long>) reference[2];
            out.begin(FourCc.of((String) reference[0]));
            uint(out, (long) reference[1], idSize);
            out.u16be(targets.size());
            for (var target : targets) {
                uint(out, target, idSize);
            }
            out.end();
        }
        out.end();
    }

    /**
     * Returns the index of the next NUL byte.
     *
     * @param data the bytes
     * @param start the index to search from
     * @param end the end of the region
     * @return the index, or {@code end} when there is none
     */
    private static int terminator(byte[] data, int start, int end) {
        for (var i = start; i < end; i++) {
            if (data[i] == 0) {
                return i;
            }
        }
        return end;
    }

    /**
     * Writes a big-endian unsigned integer of a size.
     *
     * @param out the destination
     * @param value the value; bits above the field are dropped
     * @param size the field size in bytes
     */
    private static void uint(ByteWriter out, long value, int size) {
        for (var i = size - 1; i >= 0; i--) {
            out.u8((int) (value >>> (8 * i)));
        }
    }

    /**
     * {@return a big-endian unsigned 16-bit integer}
     *
     * @param data the bytes
     * @param offset the index of the first byte
     */
    private static long u16(byte[] data, int offset) {
        return ByteArrays.u16be(data, offset);
    }

    /**
     * {@return a big-endian unsigned 32-bit integer}
     *
     * @param data the bytes
     * @param offset the index of the first byte
     */
    private static long u32(byte[] data, int offset) {
        return ByteArrays.u32be(data, offset);
    }

    /**
     * Reads a big-endian unsigned integer of a size.
     *
     * @param data the bytes
     * @param offset the index of the first byte
     * @param size the size in bytes, 0, 4 or 8
     * @return the value, {@code 0} for size 0
     */
    private static long uint(byte[] data, int offset, int size) throws MediaException.Malformed {
        return switch (size) {
            case 0 -> 0;
            case 4 -> u32(data, offset);
            case 8 -> ByteArrays.i64be(data, offset);
            default -> throw new MediaException.Malformed("invalid HEIF iloc field size " + size);
        };
    }

    /**
     * Holds the change of the primary item's ICC profile.
     *
     * @param replace whether the profile changes
     * @param icc the new profile, or {@code null} to remove it
     */
    private record IccChange(boolean replace, byte[] icc) {
    }

    /**
     * Holds one item information entry.
     *
     * @param id the item identifier, {@code -1} for an entry of an old version
     * @param type the item type
     * @param contentType the content type of a {@code mime} item
     * @param offset the offset of the {@code infe} box within {@code iinf}
     * @param size the size of the {@code infe} box
     */
    private record Info(long id, String type, String contentType, int offset, int size) {
    }

    /**
     * Holds a parsed item location box.
     *
     * @param version the box version
     * @param offsetSize the size of offset fields
     * @param lengthSize the size of length fields
     * @param baseOffsetSize the size of base offset fields
     * @param indexSize the size of extent index fields
     * @param items the item locations, in box order
     */
    private record Iloc(int version, int offsetSize, int lengthSize, int baseOffsetSize, int indexSize,
            List<Item> items) {
        /**
         * Parses a box.
         *
         * @param iloc the box
         * @param limits the bounds of the item count
         * @return the parsed box
         * @throws MediaException.Malformed if the box is missing or corrupt
         * @throws MediaException.Unsupported.Feature if the input uses a feature that is not supported
         * @throws MediaException.LimitExceeded if a declared size exceeds the limits
         */
        static Iloc parse(byte[] iloc, MediaLimits limits)
                throws MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded {
            if (iloc == null || iloc.length < 16) {
                throw new MediaException.Malformed("HEIF file without an iloc box");
            }
            var version = iloc[8] & 0xFF;
            if (version > 2) {
                throw new MediaException.Unsupported.Feature("heif", "iloc version " + version);
            }
            var offsetSize = (iloc[12] & 0xFF) >>> 4;
            var lengthSize = iloc[12] & 0x0F;
            var baseOffsetSize = (iloc[13] & 0xFF) >>> 4;
            var indexSize = version >= 1 ? iloc[13] & 0x0F : 0;
            var at = 14;
            long count;
            if (version < 2) {
                count = u16(iloc, at);
                at += 2;
            } else {
                count = u32(iloc, at);
                at += 4;
            }
            LimitChecks.checkEntries(limits, count, "items of a HEIF iloc box");
            var items = new ArrayList<Item>();
            for (var i = 0L; i < count; i++) {
                var need = (version < 2 ? 2 : 4) + (version >= 1 ? 2 : 0) + 2 + baseOffsetSize + 2;
                if (at + need > iloc.length) {
                    throw new MediaException.Malformed("truncated HEIF iloc box");
                }
                var id = version < 2 ? u16(iloc, at) : u32(iloc, at);
                at += version < 2 ? 2 : 4;
                var method = 0;
                if (version >= 1) {
                    method = (int) (u16(iloc, at) & 0x0F);
                    at += 2;
                }
                var reference = (int) u16(iloc, at);
                at += 2;
                var base = uint(iloc, at, baseOffsetSize);
                at += baseOffsetSize;
                var extentCount = (int) u16(iloc, at);
                at += 2;
                var extents = new ArrayList<long[]>();
                for (var e = 0; e < extentCount; e++) {
                    if (at + indexSize + offsetSize + lengthSize > iloc.length) {
                        throw new MediaException.Malformed("truncated HEIF iloc extent");
                    }
                    var index = indexSize > 0 ? uint(iloc, at, indexSize) : 0;
                    at += indexSize;
                    var offset = uint(iloc, at, offsetSize);
                    at += offsetSize;
                    var length = uint(iloc, at, lengthSize);
                    at += lengthSize;
                    extents.add(new long[]{offset, length, index});
                }
                items.add(new Item(id, method, reference, base, extents));
            }
            return new Iloc(version, offsetSize, lengthSize, baseOffsetSize, indexSize, items);
        }

        /**
         * Writes the box without the removed items, with the new ones, and with the absolute
         * offsets moved.
         *
         * <p>A base offset that moves moves the extents of its item with it; otherwise each extent
         * offset moves on its own.
         *
         * @param out the destination
         * @param removed the removed identifiers
         * @param added the new items: identifier, type, content type and data
         * @param moved the new position of each original absolute offset
         * @param dataStart the offset of the new items' data
         * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
         */
        void encode(ByteWriter out, Set<Long> removed, List<Object[]> added, LongUnaryOperator moved,
                    long dataStart) throws MediaException.CapacityExceeded {
            var wideIds = version == 2;
            for (var item : added) {
                wideIds |= (long) item[0] > 0xFFFF;
            }
            var newVersion = wideIds ? 2 : version;
            var newOffsetSize = Math.max(offsetSize, 4);
            var newLengthSize = Math.max(lengthSize, 4);
            var kept = 0L;
            for (var item : items) {
                if (!removed.contains(item.id())) {
                    kept++;
                }
            }
            var countSize = newVersion < 2 ? 2 : 4;
            out.beginFull(FourCc.of("iloc"), newVersion, 0);
            out.u8(newOffsetSize << 4 | newLengthSize);
            out.u8(baseOffsetSize << 4 | (newVersion >= 1 ? indexSize : 0));
            uint(out, kept + added.size(), countSize);
            for (var item : items) {
                if (removed.contains(item.id())) {
                    continue;
                }
                var base = item.baseOffset();
                var shiftBase = item.method() == 0 && baseOffsetSize > 0 && base > 0 && moved.applyAsLong(base) != base;
                writeItemHeader(out, item.id(), newVersion, item.method(), item.reference(),
                        shiftBase ? moved.applyAsLong(base) : base, item.extents().size());
                for (var extent : item.extents()) {
                    if (indexSize > 0) {
                        uint(out, extent[2], indexSize);
                    }
                    var offset = extent[0];
                    if (item.method() == 0 && !shiftBase && offsetSize != 0) {
                        offset = moved.applyAsLong(base + offset) - base;
                    }
                    writeChecked(out, offset, newOffsetSize);
                    writeChecked(out, extent[1], newLengthSize);
                }
            }
            for (var item : added) {
                var data = (byte[]) item[3];
                writeItemHeader(out, (long) item[0], newVersion, 0, 0, 0, 1);
                if (indexSize > 0) {
                    uint(out, 0, indexSize);
                }
                writeChecked(out, dataStart, newOffsetSize);
                writeChecked(out, data.length, newLengthSize);
                dataStart += data.length;
            }
            out.end();
        }

        /**
         * Writes the fixed part of an item entry.
         *
         * @param out the destination
         * @param id the item identifier
         * @param version the box version
         * @param method the construction method
         * @param reference the data reference index
         * @param base the base offset
         * @param extentCount the number of extents
         */
        private void writeItemHeader(ByteWriter out, long id, int version, int method, int reference, long base,
                                     int extentCount) throws MediaException.CapacityExceeded {
            uint(out, id, version < 2 ? 2 : 4);
            if (version >= 1) {
                out.u16be(method);
            }
            out.u16be(reference);
            if (baseOffsetSize > 0) {
                writeChecked(out, base, baseOffsetSize);
            }
            out.u16be(extentCount);
        }

        /**
         * Writes an unsigned value that must fit its field.
         *
         * @param out the destination
         * @param value the unsigned value
         * @param size the field size, 4 or 8
         * @throws MediaException.CapacityExceeded if the value does not fit
         */
        private static void writeChecked(ByteWriter out, long value, int size) throws MediaException.CapacityExceeded {
            if (size == 4 && (value < 0 || value > 0xFFFFFFFFL)) {
                throw new MediaException.CapacityExceeded("HEIF offset " + value + " does not fit 32 bits");
            }
            uint(out, value, size);
        }
    }

    /**
     * Holds one item location.
     *
     * @param id the item identifier
     * @param method the construction method: 0 file offsets, 1 {@code idat} offsets
     * @param reference the data reference index
     * @param baseOffset the base offset
     * @param extents the extents: offset, length and index
     */
    private record Item(long id, int method, int reference, long baseOffset, List<long[]> extents) {
    }
}
