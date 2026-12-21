package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.exif.ExifData;
import com.github.auties00.smalt.image.exif.ExifReader;
import com.github.auties00.smalt.image.exif.ExifValue;
import com.github.auties00.smalt.image.exif.ExifWriter;
import com.github.auties00.smalt.internal.codec.XmpLocations;
import com.github.auties00.smalt.internal.codec.XmpPackets;
import com.github.auties00.smalt.internal.edit.EditPlan;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.tiff.Ifd;
import com.github.auties00.smalt.internal.tiff.TiffHeader;
import com.github.auties00.smalt.internal.tiff.TiffTypes;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.XmpPacket;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Reads the metadata of a TIFF or BigTIFF file, whose first directory (IFD0) is itself an EXIF
 * directory, and plans the edits of it.
 *
 * <p>The descriptive entries of IFD0, with the Exif, GPS and interoperability directories, form
 * the EXIF block; the entries that lay out and describe the coded image ({@link #isStructural(int)})
 * are left out of it. The XMP packet (tag 700), the IPTC-IIM data (tag 33723, or else the IPTC
 * resource of the Photoshop image resources in tag 34377) and the ICC profile (tag 34675) come
 * from their IFD0 entries. Only IFD0 and its sub-directories are read for them; the directories of
 * the other pages are reached only by {@link TiffRewriter}, which keeps them.
 *
 * <p>The C2PA manifest store is the value of a tag 52545 entry (C2PA Technical Specification 2.2,
 * A.3.5): that of the directory that ends the main chain with it as its only entry, as the
 * specification puts it, or else that of IFD0, where earlier versions of the specification put it.
 */
final class TiffFile<X extends Exception, Y extends Exception> implements ImageFile<X, Y> {
    /**
     * The tag of the XMP packet.
     */
    static final int XMP = 700;

    /**
     * The tag of the IPTC-IIM data.
     */
    static final int IPTC = 33723;

    /**
     * The tag of the ICC profile.
     */
    static final int ICC = 34675;

    /**
     * The tag of the Photoshop image resources.
     */
    static final int PHOTOSHOP = 34377;

    /**
     * The tag of the offsets of the child directories ({@code SubIFDs}).
     */
    static final int SUB_IFDS = 330;

    /**
     * The tag of the offset of the {@code GlobalParametersIFD} directory.
     */
    static final int GLOBAL_PARAMETERS = 400;

    /**
     * The tag of the C2PA manifest store (C2PA Technical Specification 2.2, A.3.5).
     */
    static final int C2PA = 52545;

    /**
     * The tag of the image description, the comment of a TIFF file.
     */
    static final int IMAGE_DESCRIPTION = 270;

    /**
     * The ASCII tags of IFD0 read as text, keyed by their TIFF names.
     */
    static final Map<String, Integer> TEXT = textTags();

    /**
     * The tags of IFD0 that TIFF 6.0 requires and EXIF counts as descriptive: {@code XResolution},
     * {@code YResolution} and {@code ResolutionUnit}.
     */
    static final Set<Integer> REQUIRED = Set.of(282, 283, 296);

    /**
     * The directory policy: up to 65536 entries, a directory cut off by the end of the file
     * clamped to its whole entries, unknown types kept with an unknown size.
     */
    static final Ifd.Policy POLICY = new Ifd.Policy(true, 0);

    /**
     * The tags of TIFF 6.0, its technical notes and the extensions in common use that lay out or
     * describe the coded image, below the DNG range ({@link #isStructural(int)}).
     */
    private static final Set<Integer> STRUCTURE = Set.of(
            254, 255, 256, 257, 258, 259, 262, 263, 264, 265, 266, 273, 277, 278, 279, 280, 281, 284, 286, 287,
            288, 289, 290, 291, 292, 293, 297, 301, 317, 318, 319, 320, 321, 322, 323, 324, 325, 326, 327, 328,
            SUB_IFDS, 332, 333, 334, 336, 338, 339, 340, 341, 342, 343, 344, 345, 346, 347, 351, GLOBAL_PARAMETERS, 401,
            402, 403, 404, 405, 433, 434, 512, 513, 514, 515, 517, 518, 519, 520, 521, 529, 530, 531, 532, 559,
            32995, 32996, 32997, 32998, 33421, 33422, 33550, 33922, 34264, 34735, 34736, 34737, 37724, 42112,
            42113);

    /**
     * The first tag of the DNG range, every tag of which is structural.
     */
    private static final int DNG_FIRST = 50706;

    /**
     * The last tag of the DNG range.
     */
    private static final int DNG_LAST = 52600;

    /**
     * The format of the file.
     */
    final ImageFormat format = ImageFormat.TIFF;

    /**
     * The file.
     */
    final Input<X, Y, ?> source;

    /**
     * The resource bounds.
     */
    final MediaLimits limits;

    /**
     * The file, as the directory reader sees it.
     */
    final Input<X, Y, ?> input;

    /**
     * The header.
     */
    final TiffHeader header;

    /**
     * The first directory.
     */
    final Ifd<X, Y> ifd0;

    /**
     * Whether IFD0 holds every entry it declares and its next-directory pointer.
     */
    final boolean ifd0Complete;

    /**
     * The decoded IFD0, Exif, GPS and interoperability directories, keyed by kind; a directory
     * that is absent or unreadable is missing.
     */
    final Map<ExifData.Directory, Directory<X, Y>> directories;

    /**
     * The directory that ends the main chain after IFD0 and holds the C2PA manifest store as its
     * only entry, or {@code null}.
     */
    final Ifd<X, Y> c2paIfd;

    /**
     * The last directory of the main chain other than {@link #c2paIfd}, which a new C2PA directory
     * follows.
     */
    final Ifd<X, Y> lastIfd;

    /**
     * Whether {@link #lastIfd} holds every entry it declares and its next-directory pointer, where a directory can be
     * linked.
     */
    final boolean lastIfdComplete;

    /**
     * The directories of the main chain after IFD0, the other pages, without {@link #c2paIfd}.
     */
    final List<Ifd<X, Y>> pages;

    /**
     * The superbox of the C2PA manifest store: the value of the tag 52545 entry of
     * {@link #c2paIfd}, or else of IFD0; {@code null} when there is none.
     */
    private final byte[] c2paStore;

    /**
     * Reads the header and the metadata directories of a TIFF or BigTIFF file.
     *
     * @param source the TIFF or BigTIFF file
     * @param limits the resource bounds
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the header is invalid or IFD0 cannot be read
     * @throws MediaException.Unsupported.Feature if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if the metadata values exceed the allocation limit
     * @throws Y if the thread is interrupted while it waits for the input
     */
    TiffFile(Input<X, Y, ?> source, MediaLimits limits)
            throws X, MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded, Y {
        this.source = source;
        this.limits = limits;
        this.input = source;
        var header = TiffHeader.read(input, 0);
        if (header == null) {
            throw new MediaException.Malformed("not a TIFF file: missing byte order mark or version");
        }
        this.header = header;
        var first = header.firstIfd();
        if (first < headerSize() || first >= source.size()) {
            throw new MediaException.Malformed("IFD0 offset " + first + " lies outside the " + source.size()
                    + " byte file");
        }
        this.ifd0 = Ifd.read(input, 0, header, first, POLICY, limits);
        this.ifd0Complete = declaredEntries(first) == ifd0.count() && endOf(ifd0) <= source.size();
        var budget = new long[]{0};
        var result = new HashMap<ExifData.Directory, Directory<X, Y>>();
        var visited = new HashSet<Long>();
        visited.add(first);
        result.put(ExifData.Directory.IFD0, read(ExifData.Directory.IFD0, ifd0, budget));
        var exif = child(ifd0, ExifData.EXIF_IFD_POINTER, visited);
        if (exif != null) {
            result.put(ExifData.Directory.EXIF, read(ExifData.Directory.EXIF, exif, budget));
        }
        var gps = child(ifd0, ExifData.GPS_IFD_POINTER, visited);
        if (gps != null) {
            result.put(ExifData.Directory.GPS, read(ExifData.Directory.GPS, gps, budget));
        }
        var interop = exif == null ? null : child(exif, ExifData.INTEROP_IFD_POINTER, visited);
        if (interop != null) {
            result.put(ExifData.Directory.INTEROP, read(ExifData.Directory.INTEROP, interop, budget));
        }
        this.directories = Collections.unmodifiableMap(result);
        Ifd<X, Y> store = null;
        var last = ifd0;
        var others = new ArrayList<Ifd<X, Y>>();
        var chained = new HashSet<Long>();
        chained.add(first);
        var pages = Math.max(1024, limits.maxFrames());
        for (var next = ifd0.next(); next >= headerSize() && next < source.size() && chained.add(next)
                && chained.size() <= pages; ) {
            Ifd<X, Y> ifd;
            try {
                ifd = Ifd.read(input, 0, header, next, POLICY, limits);
            } catch (MediaException.Malformed exception) {
                break;
            }
            if (ifd.count() == 1 && ifd.tag(0) == C2PA && ifd.next() == 0) {
                store = ifd;
                break;
            }
            last = ifd;
            others.add(ifd);
            next = ifd.next();
        }
        this.c2paIfd = store;
        this.lastIfd = last;
        this.lastIfdComplete = last == ifd0 ? ifd0Complete
                : declaredEntries(last.offset()) == last.count() && endOf(last) <= source.size();
        this.pages = List.copyOf(others);
        var c2paStore = store != null ? value(store, C2PA) : null;
        this.c2paStore = c2paStore != null ? c2paStore : owned(C2PA);
    }

    /**
     * Reads the value of the first entry of a tag.
     *
     * @param ifd the directory
     * @param tag the tag number looked up
     * @return the value bytes, or {@code null} when the directory has no readable entry of the tag
     */
    private byte[] value(Ifd<X, Y> ifd, int tag)
            throws X, MediaException.LimitExceeded, Y {
        var index = first(ifd, tag);
        if (index < 0 || ifd.byteLength(index) < 0) {
            return null;
        }
        try {
            return ifd.value(index, limits);
        } catch (MediaException.Malformed exception) {
            return null;
        }
    }

    @Override
    public boolean holdsC2pa() {
        return true;
    }

    /**
     * Returns whether an IFD0 tag lays out or describes the coded image, so that it is never part
     * of the EXIF block and an edit keeps its entry as stored.
     *
     * @param tag the IFD0 tag number
     * @return {@code true} for the layout, sample format, color, compression, fax, tiling, JPEG,
     * YCbCr, GeoTIFF, color filter array, layer and DNG tags
     */
    static boolean isStructural(int tag) {
        return STRUCTURE.contains(tag) || (tag >= DNG_FIRST && tag <= DNG_LAST && tag != C2PA);
    }

    /**
     * Returns whether an IFD0 tag is kept out of the EXIF block because the metadata of another
     * kind owns it.
     *
     * @param tag the IFD0 tag number
     * @return {@code true} for the XMP, IPTC, ICC, Photoshop and C2PA entries
     */
    static boolean isOwned(int tag) {
        return tag == XMP || tag == IPTC || tag == ICC || tag == PHOTOSHOP || tag == C2PA;
    }

    /**
     * {@return the ASCII tags of IFD0 read as text, keyed by their TIFF names, in tag order}
     */
    private static Map<String, Integer> textTags() {
        var tags = new LinkedHashMap<String, Integer>();
        tags.put("DocumentName", 269);
        tags.put("Make", 271);
        tags.put("Model", 272);
        tags.put("PageName", 285);
        tags.put("Software", 305);
        tags.put("DateTime", 306);
        tags.put("Artist", 315);
        tags.put("HostComputer", 316);
        tags.put("Copyright", 33432);
        return Collections.unmodifiableMap(tags);
    }

    @Override
    public ImageMetadata metadata() throws MediaException {
        var ifd0 = directory(ExifData.Directory.IFD0).values();
        var exifData = new ExifData(ifd0, directory(ExifData.Directory.EXIF).values(),
                directory(ExifData.Directory.GPS).values(), directory(ExifData.Directory.INTEROP).values(), Map.of(),
                Optional.empty());
        byte[] exif = null;
        if (!exifData.ifd0().isEmpty() || !exifData.exif().isEmpty() || !exifData.gps().isEmpty()
                || !exifData.interop().isEmpty()) {
            exif = ExifWriter.write(exifData, header.little() ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        }
        XmpPacket xmp = null;
        var xmpBytes = owned(XMP);
        if (xmpBytes != null) {
            try {
                xmp = XmpPackets.parse(xmpBytes, limits);
            } catch (MediaException.Malformed ignored) {
                // a packet that does not parse is left out
            }
        }
        var iptc = iptc();
        var ifd0Values = directory(ExifData.Directory.IFD0).values();
        var comments = ifd0Values.get(IMAGE_DESCRIPTION) instanceof ExifValue.Ascii(var description)
                ? List.of(description) : List.<String>of();
        var text = new LinkedHashMap<String, String>();
        for (var entry : TEXT.entrySet()) {
            if (ifd0Values.get(entry.getValue()) instanceof ExifValue.Ascii(var value)) {
                text.put(entry.getKey(), value);
            }
        }
        return new ImageMetadata(format, exif, xmp, iptc != null && !iptc.isEmpty() ? iptc : null, owned(ICC),
                comments, text, ImageFiles.c2pa(c2paStore, limits));
    }

    /**
     * Folds a change of the comments or the text into the EXIF block, whose IFD0 holds them.
     *
     * @param target the resolved metadata
     * @return the resolved metadata with the comments and the text kept and the EXIF block replaced
     * when they change, or {@code target} when they do not
     * @throws X if reading the input fails
     * @throws MediaException.Unsupported if the text names a key that is not one of {@link #TEXT}
     * @throws MediaException if the content cannot be handled for another reason
     * @throws Y if the thread is interrupted while it waits for the input
     */
    private Resolved foldText(Resolved target) throws X, MediaException, Y {
        var comments = target.comments();
        var text = target.text();
        if (comments instanceof ImageMetadataEdit.Change.Keep && text instanceof ImageMetadataEdit.Change.Keep) {
            return target;
        }
        for (var key : target.textEntries().keySet()) {
            if (!TEXT.containsKey(key)) {
                throw ImageFiles.unsupported(format, "the text " + key + "; the text keys of TIFF are " + TEXT.keySet());
            }
        }
        ExifData exif;
        if (target.exif() instanceof ImageMetadataEdit.Change.Remove) {
            exif = ExifData.EMPTY;
        } else if (target.exifBytes() != null) {
            exif = ExifReader.parse(target.exifBytes());
        } else {
            var current = metadata().exif();
            exif = current.orElse(ExifData.EMPTY);
        }
        if (!(comments instanceof ImageMetadataEdit.Change.Keep)) {
            exif = exif.without(ExifData.Directory.IFD0, IMAGE_DESCRIPTION);
            if (!target.commentList().isEmpty()) {
                exif = exif.with(ExifData.Directory.IFD0, IMAGE_DESCRIPTION,
                        new ExifValue.Ascii(String.join("\n", target.commentList())));
            }
        }
        if (!(text instanceof ImageMetadataEdit.Change.Keep)) {
            for (var tag : TEXT.values()) {
                exif = exif.without(ExifData.Directory.IFD0, tag);
            }
            for (var entry : target.textEntries().entrySet()) {
                exif = exif.with(ExifData.Directory.IFD0, TEXT.get(entry.getKey()), new ExifValue.Ascii(entry.getValue()));
            }
        }
        var empty = exif.ifd0().isEmpty() && exif.exif().isEmpty() && exif.gps().isEmpty() && exif.interop().isEmpty()
                && exif.thumbnail().isEmpty();
        ImageMetadataEdit.Change<byte[]> folded = empty ? new ImageMetadataEdit.Change.Remove<>()
                : new ImageMetadataEdit.Change.Replace<>(ExifWriter.write(exif,
                header.little() ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN));
        return new Resolved(folded, target.xmp(), target.iptc(), target.icc(), target.hdrColor(),
                new ImageMetadataEdit.Change.Keep<>(), new ImageMetadataEdit.Change.Keep<>(), target.c2pa(),
                target.removeOther(), target.removeLocation());
    }

    /**
     * Returns whether a page after IFD0 records a location that an edit that removes the location
     * drops: a GPS directory, or location properties in its XMP packet or IPTC data.
     *
     * @return {@code true} when a page records a location
     * @throws X if reading the input fails
     * @throws MediaException.LimitExceeded if an XMP packet of a page exceeds the limits
     * @throws Y if the thread is interrupted while it waits for the input
     */
    private boolean pagesHaveLocation() throws X, MediaException.LimitExceeded, Y {
        for (var page : pages) {
            for (var index = 0; index < page.count(); index++) {
                var tag = page.tag(index);
                if (tag == ExifData.GPS_IFD_POINTER) {
                    return true;
                }
                if (tag != XMP && tag != IPTC && tag != PHOTOSHOP) {
                    continue;
                }
                byte[] value;
                try {
                    value = page.value(index, limits);
                } catch (MediaException.Malformed exception) {
                    continue;
                }
                if (withoutLocation(tag, value, limits) != null) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Returns the value of an XMP, IPTC or Photoshop entry without the location it records: the
     * location properties of an XMP packet ({@link XmpLocations#isLocation}), the place fields of
     * IPTC-IIM data, and those of the IPTC resource of Photoshop image resources.
     *
     * @param tag the tag of the entry
     * @param value the value bytes
     * @param limits the bounds of an XMP packet
     * @return the new value, empty when nothing else is left, or {@code null} when the value records
     * no location, does not parse or belongs to another tag
     * @throws MediaException.LimitExceeded if an XMP packet exceeds the limits
     */
    static byte[] withoutLocation(int tag, byte[] value, MediaLimits limits) throws MediaException.LimitExceeded {
        switch (tag) {
            case XMP -> {
                XmpPacket packet;
                try {
                    packet = XmpPackets.parse(value, limits);
                } catch (MediaException.Malformed exception) {
                    return null;
                }
                var located = packet.withoutIf(XmpLocations::isLocation);
                if (located.equals(packet)) {
                    return null;
                }
                return located.isEmpty() ? new byte[0] : located.toBytes();
            }
            case IPTC -> {
                var iptc = IptcData.parse(value);
                if (!iptc.hasLocation()) {
                    return null;
                }
                var located = iptc.withoutLocation();
                return located.isEmpty() ? new byte[0] : located.toBytes();
            }
            case PHOTOSHOP -> {
                var resources = PhotoshopResources.parse(value, 0, value.length);
                var iptc = PhotoshopResources.iptc(resources);
                if (iptc == null || !iptc.hasLocation()) {
                    return null;
                }
                var located = iptc.withoutLocation();
                var kept = PhotoshopResources.withIptc(resources, located.isEmpty() ? null : located);
                return kept.isEmpty() ? new byte[0] : PhotoshopResources.encode(kept);
            }
            default -> {
                return null;
            }
        }
    }

    @Override
    public EditPlan plan(Resolved target) throws X, MediaException, Y {
        if (target.keepsAll() && !(target.removeLocation() && pagesHaveLocation())) {
            return EditPlan.builder().copy(0, source.size()).build();
        }
        return new TiffRewriter<>(this, foldText(target)).plan();
    }

    /**
     * Returns the IPTC-IIM data: the IPTC entry, or else the IPTC resource of the Photoshop image
     * resources.
     *
     * @return the data, or {@code null} when there is none or it does not parse
     */
    private IptcData iptc() {
        var bytes = owned(IPTC);
        if (bytes != null) {
            return IptcData.parse(bytes);
        }
        var resources = photoshopResources();
        return resources.isEmpty() ? null : PhotoshopResources.iptc(resources);
    }

    /**
     * {@return the Photoshop image resources of IFD0, empty when the file has none}
     */
    List<PhotoshopResources.Resource> photoshopResources() {
        var bytes = owned(PHOTOSHOP);
        return bytes == null ? List.of() : PhotoshopResources.parse(bytes, 0, bytes.length);
    }

    /**
     * Returns the stored value of an IFD0 entry that the metadata of another kind owns.
     *
     * @param tag the tag, as {@link #isOwned(int)} accepts
     * @return the value bytes, or {@code null} when the entry is absent or unreadable
     */
    byte[] owned(int tag) {
        return directory(ExifData.Directory.IFD0).owned().get(tag);
    }

    /**
     * Returns a decoded directory.
     *
     * @param kind the directory
     * @return the directory, or an empty one when the file has none
     */
    Directory<X, Y> directory(ExifData.Directory kind) {
        var directory = directories.get(kind);
        return directory != null ? directory : new Directory<>(null, Map.of(), Map.of(), Map.of());
    }

    /**
     * {@return the size of the header: 8, or 16 for a BigTIFF}
     */
    int headerSize() {
        return header.big() ? TiffHeader.BIG_SIZE : TiffHeader.SIZE;
    }

    /**
     * Returns the byte after the last one of a directory's table: the entry count, the entries and
     * the next-directory pointer.
     *
     * @param ifd the directory
     * @return the end offset
     */
    long endOf(Ifd<X, Y> ifd) {
        return ifd.offset() + (header.big() ? 8 : 2) + (long) ifd.count() * header.entrySize() + header.fieldSize();
    }

    /**
     * Returns the first entry of a directory with a tag, whatever its type.
     *
     * @param ifd the directory
     * @param tag the tag to look for
     * @return the entry index, or {@code -1}
     */
    static int first(Ifd<?, ?> ifd, int tag) {
        for (var index = 0; index < ifd.count(); index++) {
            if (ifd.tag(index) == tag) {
                return index;
            }
        }
        return -1;
    }

    /**
     * Returns the number of entries a directory declares.
     *
     * @param offset the offset of the directory
     * @return the declared count, or {@code -1} when it cannot be read
     */
    long declaredEntries(long offset) throws X, Y {
        var bytes = new byte[header.big() ? 8 : 2];
        if (input.readAvailable(offset, bytes, 0, bytes.length) < bytes.length) {
            return -1;
        }
        if (header.big()) {
            return header.little() ? ByteArrays.i64le(bytes, 0) : ByteArrays.i64be(bytes, 0);
        }
        return ByteArrays.u16(bytes, 0, header.little());
    }

    /**
     * Reads the directory a pointer entry points at.
     *
     * @param parent the directory holding the pointer
     * @param tag the tag of the pointer
     * @param visited the offsets of the directories already read, updated
     * @return the directory, or {@code null} when the pointer is absent, invalid, points at a
     * directory already read or at one that cannot be read
     */
    private Ifd<X, Y> child(Ifd<X, Y> parent, int tag, Set<Long> visited)
            throws X, MediaException.LimitExceeded, Y {
        var offset = pointer(parent, tag);
        if (offset < headerSize() || offset >= source.size() || !visited.add(offset)) {
            return null;
        }
        try {
            return Ifd.read(input, 0, header, offset, POLICY, limits);
        } catch (MediaException.Malformed exception) {
            return null;
        }
    }

    /**
     * Returns the offset a pointer entry holds.
     *
     * @param ifd the directory
     * @param tag the tag of the pointer
     * @return the offset, or {@code -1} when the entry is absent, not an integer or unreadable
     */
    static <X extends Exception, Y extends Exception> long pointer(Ifd<X, Y> ifd, int tag) throws X, Y {
        var index = first(ifd, tag);
        if (index < 0 || !TiffTypes.isInteger(ifd.type(index)) || ifd.valueCount(index) < 1) {
            return -1;
        }
        try {
            return ifd.firstInteger(index, -1);
        } catch (MediaException.Malformed exception) {
            return -1;
        }
    }

    /**
     * Decodes the entries of a directory that the EXIF model represents.
     *
     * <p>A repeated tag keeps its first entry. Entries of other types, and entries whose value lies
     * outside the file, are skipped. In IFD0 the structural entries are skipped and the entries of
     * {@link #isOwned(int)} tags are kept as stored bytes, whatever their type.
     *
     * @param kind the directory
     * @param ifd the directory as read
     * @param budget a one-element array holding the bytes of values read so far, updated
     * @return the directory
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.LimitExceeded if the values read exceed the allocation limit
     * @throws Y if the thread is interrupted while it waits for the input
     */
    private Directory<X, Y> read(ExifData.Directory kind, Ifd<X, Y> ifd, long[] budget)
            throws X, MediaException.Malformed, MediaException.LimitExceeded, Y {
        var values = new LinkedHashMap<Integer, ExifValue>();
        var stored = new HashMap<Integer, byte[]>();
        var owned = new HashMap<Integer, byte[]>();
        var seen = new HashSet<Integer>();
        for (var index = 0; index < ifd.count(); index++) {
            var tag = ifd.tag(index);
            if (!seen.add(tag) || (kind == ExifData.Directory.IFD0 && isStructural(tag))) {
                continue;
            }
            var ownedTag = kind == ExifData.Directory.IFD0 && isOwned(tag);
            var type = TiffValues.type(ifd.type(index));
            var length = ifd.byteLength(index);
            if ((type == null && !ownedTag) || length < 0) {
                continue;
            }
            byte[] bytes;
            try {
                bytes = ifd.value(index, limits);
            } catch (MediaException.Malformed exception) {
                continue;
            }
            budget[0] += length;
            LimitChecks.checkAllocation(limits, budget[0]);
            if (ownedTag) {
                owned.put(tag, bytes);
            } else {
                values.put(tag, TiffValues.decode(type, bytes, header.little()));
                stored.put(tag, bytes);
            }
        }
        return new Directory<>(ifd, Collections.unmodifiableMap(values), stored, owned);
    }

    /**
     * Holds one decoded directory.
     *
     * @param ifd the directory as read, or {@code null} for an absent one
     * @param values the entries the EXIF model represents, in file order
     * @param stored the stored bytes of each of those entries
     * @param owned the stored bytes of the {@link #isOwned(int)} entries of IFD0
     * @param <X> the exception of a failed read of the file
     * @param <Y> the exception of an interrupted wait
     */
    record Directory<X extends Exception, Y extends Exception>(Ifd<X, Y> ifd, Map<Integer, ExifValue> values,
                                                               Map<Integer, byte[]> stored,
                                                               Map<Integer, byte[]> owned) {
    }
}
