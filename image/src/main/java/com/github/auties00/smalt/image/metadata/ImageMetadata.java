package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.image.exif.ExifData;
import com.github.auties00.smalt.image.exif.ExifReader;
import com.github.auties00.smalt.internal.codec.XmpLocations;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.XmpPacket;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Holds the metadata embedded in an image file: EXIF, XMP, IPTC, the ICC color profile,
 * comments, text and the JUMBF superboxes, among them the C2PA manifest store.
 *
 * <p>{@link #read(MediaSource)} recognizes the format from the content and reads:
 * <ul>
 *   <li>JPEG: the {@code APP1 Exif} segment, the {@code APP1} XMP packet with its Extended XMP
 *       segments merged in, the {@code APP2 ICC_PROFILE} segments, the IPTC-IIM data of the
 *       {@code APP13 Photoshop 3.0} segment, and the {@code COM} comments;</li>
 *   <li>PNG: the {@code eXIf} chunk, the {@code iTXt XML:com.adobe.xmp} chunk, the {@code iCCP}
 *       chunk, the IPTC-IIM data of the {@code Raw profile type iptc} text, and the other
 *       {@code tEXt}, {@code zTXt} and {@code iTXt} text, the {@code Comment} keyword giving the
 *       comments;</li>
 *   <li>WebP: the {@code EXIF}, {@code XMP } and {@code ICCP} chunks;</li>
 *   <li>GIF: the comment extensions, the {@code XMP DataXMP} application extension and the
 *       {@code ICCRGBG1} application extension;</li>
 *   <li>HEIC and AVIF: the {@code Exif} and XMP items describing the primary item, and its ICC
 *       color property;</li>
 *   <li>TIFF and BigTIFF: the descriptive entries of IFD0 and its Exif, GPS and interoperability
 *       directories as EXIF (the entries that lay out the coded image are left out), with the XMP
 *       (tag 700), IPTC (tag 33723, or else the IPTC resource of the Photoshop image resources in
 *       tag 34377) and ICC (tag 34675) entries; the {@code ImageDescription} entry is the comment,
 *       and the ASCII entries {@code DocumentName}, {@code Make}, {@code Model}, {@code PageName},
 *       {@code Software}, {@code DateTime}, {@code Artist}, {@code HostComputer} and
 *       {@code Copyright} are the text, keyed by those names;</li>
 *   <li>DNG and the TIFF-structured camera raw files (Canon CR2, Nikon NEF and NRW, Sony ARW, SR2
 *       and SRF, Pentax PEF, Samsung SRW, Olympus ORF, Panasonic RW2): their first directory, as
 *       for TIFF (in RW2 files the Panasonic tags below 254 are left out too);</li>
 *   <li>Canon CR3: the {@code CMT1}, {@code CMT2} and {@code CMT4} directories of the Canon
 *       {@code uuid} box combined into one EXIF block, and the XMP {@code uuid} box; Fujifilm RAF:
 *       the EXIF block and XMP packet of the embedded JPEG preview; Minolta MRW: the TIFF
 *       structure of the {@code TTW} block;</li>
 *   <li>JPEG XL: the {@code Exif} and {@code xml } boxes of the container, also when compressed in
 *       {@code brob} boxes, and the ICC profile of the codestream;</li>
 *   <li>JPEG 2000 (JP2 and JPX): the EXIF, XMP and IPTC {@code uuid} boxes, an {@code xml } box
 *       holding an XMP packet, and the ICC profile of the color specification of the JP2 header
 *       box; the text comment marker segments of the first codestream's main header are the
 *       comments, those of a raw codestream too;</li>
 *   <li>BMP: the ICC profile a V5 header embeds;</li>
 *   <li>PSD and PSB: the EXIF data 1 (1058), XMP (1060), IPTC-NAA (1028) and ICC profile (1039)
 *       image resources;</li>
 *   <li>JPEG XR: the EXIF block of the container's directory (its descriptive entries) and its EXIF
 *       and GPS directories, the XMP packet, the IPTC-IIM data and the ICC profile;</li>
 *   <li>OpenEXR: the {@code string} attributes of the first part's header, {@code comments}
 *       giving the comment and the others the text, keyed by attribute name;</li>
 *   <li>TGA: the author comments of the TGA 2.0 extension area as the comment, and its other
 *       fields and the image identification field as text ({@code ImageID}, {@code Author},
 *       {@code DateTime}, {@code JobName}, {@code JobTime}, {@code Software});</li>
 *   <li>Radiance HDR: the header's {@code NAME=value} variables as text keyed by name, its other
 *       lines as text under {@code Command}, and its {@code #} lines as comments;</li>
 *   <li>Netpbm: the {@code #} comments of the first image's header.</li>
 * </ul>
 *
 * <p>The C2PA manifest store ({@link #c2pa()}) and the other JUMBF superboxes ({@link #jumbf()})
 * are read from the {@code APP11} segments of JPEG, the {@code caBX} chunk of PNG, the
 * {@code C2PA} chunk of WebP, the {@code C2PA_GIF} application extension of GIF, the C2PA
 * {@code uuid} box of HEIC and AVIF, the tag 52545 entry of TIFF and DNG, and the top-level
 * {@code jumb} boxes of JPEG XL and JPEG 2000.
 *
 * <p>Reading a Canon CRW or Sigma X3F file, which holds no EXIF block, raises
 * {@link MediaException.Unsupported}.
 *
 * <p>Instances are immutable and thread-safe; the byte-array accessors return copies.
 *
 * @apiNote Change the metadata of a file with {@link ImageMetadataEditor}, which rewrites only
 * the metadata and copies the compressed pixels byte for byte.
 */
public final class ImageMetadata {
    /**
     * The keyword of the PNG text that holds comments.
     */
    static final String COMMENT_KEYWORD = "Comment";

    /**
     * The format of the file.
     */
    private final ImageFormat format;

    /**
     * The EXIF block, starting with its byte-order mark, or {@code null}.
     */
    private final byte[] exif;

    /**
     * The XMP packet, or {@code null}.
     */
    private final XmpPacket xmp;

    /**
     * The IPTC-IIM data, or {@code null}.
     */
    private final IptcData iptc;

    /**
     * The ICC profile, or {@code null}.
     */
    private final byte[] iccProfile;

    /**
     * The comments.
     */
    private final List<String> comments;

    /**
     * The other text entries, keyed by keyword.
     */
    private final Map<String, String> text;

    /**
     * The JUMBF superboxes.
     */
    private final List<JumbfBox> jumbf;

    /**
     * Creates an instance.
     *
     * @param format the format of the file read
     * @param exif the EXIF block, or {@code null}
     * @param xmp the XMP packet, or {@code null}
     * @param iptc the IPTC data, or {@code null}
     * @param iccProfile the ICC profile, or {@code null}
     * @param comments the comments, in file order
     * @param text the other text entries
     */
    ImageMetadata(ImageFormat format, byte[] exif, XmpPacket xmp, IptcData iptc, byte[] iccProfile,
            List<String> comments, Map<String, String> text) {
        this(format, exif, xmp, iptc, iccProfile, comments, text, List.of());
    }

    /**
     * Creates an instance with JUMBF superboxes.
     *
     * @param format the format of the file read
     * @param exif the EXIF block, or {@code null}
     * @param xmp the XMP packet, or {@code null}
     * @param iptc the IPTC data, or {@code null}
     * @param iccProfile the ICC profile, or {@code null}
     * @param comments the comments, in file order
     * @param text the other text entries
     * @param jumbf the JUMBF superboxes, in file order
     */
    ImageMetadata(ImageFormat format, byte[] exif, XmpPacket xmp, IptcData iptc, byte[] iccProfile,
            List<String> comments, Map<String, String> text, List<JumbfBox> jumbf) {
        this.jumbf = List.copyOf(jumbf);
        this.format = Objects.requireNonNull(format, "format");
        this.exif = exif;
        this.xmp = xmp;
        this.iptc = iptc;
        this.iccProfile = iccProfile;
        this.comments = List.copyOf(comments);
        this.text = Collections.unmodifiableMap(new LinkedHashMap<>(text));
    }

    /**
     * Reads the metadata of an image under {@link MediaLimits#DEFAULT}.
     *
     * @param source the image, read from offset zero; not closed
     * @return the metadata
     * @throws NullPointerException         if {@code source} is {@code null}
     * @throws IOException            if reading fails
     * @throws MediaException.Malformed     if the file structure is corrupt
     * @throws MediaException.Unsupported   if the format is not recognized, or is a camera raw format
     *                                     whose metadata is not read (Canon CRW, Sigma X3F)
     * @throws MediaException.LimitExceeded if a metadata item exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static ImageMetadata read(MediaSource source) throws IOException, MediaException, InterruptedException {
        return read(source, MediaLimits.DEFAULT);
    }

    /**
     * Reads the metadata of an image.
     *
     * <p>A metadata item that is itself corrupt (an XMP packet that is not well-formed XML, an
     * ICC profile cut short) is left out; only a corrupt file structure fails the read.
     *
     * @param source the image, read from offset zero; not closed
     * @param limits the resource bounds
     * @return the metadata
     * @throws NullPointerException         if an argument is {@code null}
     * @throws IOException            if reading fails
     * @throws MediaException.Malformed     if the file structure is corrupt
     * @throws MediaException.Unsupported   if the format is not recognized, or is a camera raw format
     *                                     whose metadata is not read (Canon CRW, Sigma X3F)
     * @throws MediaException.LimitExceeded if a metadata item exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static ImageMetadata read(MediaSource source, MediaLimits limits)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(limits, "limits");
        return ImageFiles.open(source, limits).metadata();
    }

    /**
     * Reads the metadata of an in-memory image under {@link MediaLimits#DEFAULT}.
     *
     * @param image the complete image file; not copied, and not modified
     * @return the metadata
     * @throws NullPointerException if {@code image} is {@code null}
     * @throws MediaException.Malformed if the file structure is corrupt or ends early
     * @throws MediaException.Unsupported if the format is not recognized, or is a camera raw format
     * whose metadata is not read (Canon CRW, Sigma X3F)
     * @throws MediaException.LimitExceeded if a metadata item exceeds the default limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     * @see #read(byte[], MediaLimits)
     */
    public static ImageMetadata read(byte[] image) throws MediaException, InterruptedException {
        return read(image, MediaLimits.DEFAULT);
    }

    /**
     * Reads the metadata of an in-memory image, as {@link #read(MediaSource, MediaLimits)} reads it.
     *
     * @param image the complete image file; not copied, and not modified
     * @param limits the resource bounds
     * @return the metadata
     * @throws NullPointerException if an argument is {@code null}
     * @throws MediaException.Malformed if the file structure is corrupt or ends early
     * @throws MediaException.Unsupported if the format is not recognized, or is a camera raw format
     * whose metadata is not read (Canon CRW, Sigma X3F)
     * @throws MediaException.LimitExceeded if a metadata item exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static ImageMetadata read(byte[] image, MediaLimits limits) throws MediaException, InterruptedException {
        Objects.requireNonNull(image, "image");
        Objects.requireNonNull(limits, "limits");
        return ImageFiles.open(image, limits).metadata();
    }

    /**
     * Reads the metadata of an image file under {@link MediaLimits#DEFAULT}.
     *
     * @param file the path of the image file
     * @return the metadata
     * @throws NullPointerException if {@code file} is {@code null}
     * @throws IOException if the file cannot be read
     * @throws MediaException.Malformed if the file structure is corrupt
     * @throws MediaException.Unsupported if the format is not recognized, or is a camera raw format
     * whose metadata is not read (Canon CRW, Sigma X3F)
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static ImageMetadata read(Path file) throws IOException, MediaException, InterruptedException {
        try (var source = MediaSource.of(file)) {
            return read(source);
        }
    }

    /**
     * Returns the format of the file.
     *
     * @return the format
     */
    public ImageFormat format() {
        return format;
    }

    /**
     * {@return a copy of the EXIF block, the TIFF structure starting with its byte-order mark, or
     * empty when the file has none}
     *
     * <p>The block is returned as stored, even when it is not a readable TIFF structure;
     * {@link #exif()} parses it.
     */
    public Optional<byte[]> exifBytes() {
        return exif == null ? Optional.empty() : Optional.of(exif.clone());
    }

    /**
     * {@return the parsed EXIF directories, or empty when the file has no EXIF block or it is not
     * a readable TIFF structure}
     *
     * <p>{@link #exifBytes()} returns the block as stored.
     */
    public Optional<ExifData> exif() {
        if (exif == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(ExifReader.parse(exif));
        } catch (MediaException exception) {
            return Optional.empty();
        }
    }

    /**
     * Returns the display orientation the EXIF block records.
     *
     * @return the orientation, {@link Orientation#NORMAL} when absent
     */
    public Orientation orientation() {
        return ExifReader.orientation(exif);
    }

    /**
     * Returns the XMP packet.
     *
     * @return the packet, or empty when the file has none
     */
    public Optional<XmpPacket> xmp() {
        return Optional.ofNullable(xmp);
    }

    /**
     * Returns the IPTC-IIM data.
     *
     * @return the data, or empty when the file has none
     */
    public Optional<IptcData> iptc() {
        return Optional.ofNullable(iptc);
    }

    /**
     * Returns the embedded ICC color profile.
     *
     * @return a copy of the profile, or empty when the file has none
     */
    public Optional<byte[]> iccProfile() {
        return iccProfile == null ? Optional.empty() : Optional.of(iccProfile.clone());
    }

    /**
     * Returns the embedded ICC color profile, parsed.
     *
     * @return the profile, or empty when the file has none or it is not a valid profile
     */
    public Optional<ColorProfile> colorProfile() {
        if (iccProfile == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(ColorProfile.parse(iccProfile));
        } catch (MediaException exception) {
            return Optional.empty();
        }
    }

    /**
     * Returns the comments: JPEG {@code COM} segments, GIF comment extensions, PNG
     * {@code Comment} text, the TIFF {@code ImageDescription}, JPEG 2000 {@code COM} marker
     * segments, and the comments of the OpenEXR, TGA, Radiance and Netpbm headers.
     *
     * @return the comments in file order; unmodifiable
     */
    public List<String> comments() {
        return comments;
    }

    /**
     * Returns the text entries other than the comments: the PNG text other than the comments, the
     * XMP packet and the raw IPTC profile, the TIFF ASCII entries of IFD0, and the text of the
     * OpenEXR, TGA and Radiance headers (see the class description).
     *
     * @return the text keyed by keyword, in file order; unmodifiable, empty for the other formats
     */
    public Map<String, String> text() {
        return text;
    }

    /**
     * {@return the JUMBF superboxes the file embeds, in file order; unmodifiable}
     *
     * <p>They are the {@code APP11} JPEG XT boxes of type {@code jumb} of a JPEG file (their
     * segments joined by box instance and sequence number), the top-level {@code jumb} boxes of a
     * JPEG XL or JPEG 2000 file (also when compressed in a {@code brob} box), and the C2PA manifest
     * store of the other formats that carry one: the {@code caBX} chunk of PNG, the {@code C2PA}
     * chunk of WebP, the {@code C2PA_GIF} application extension of GIF, the C2PA {@code uuid} box
     * of HEIC and AVIF, and the tag 52545 entry of TIFF and DNG. A superbox that is not well formed
     * is left out.
     */
    public List<JumbfBox> jumbf() {
        return jumbf;
    }

    /**
     * {@return the C2PA manifest store, the Content Credentials of the file: the first JUMBF
     * superbox of type {@link C2paManifestStore#TYPE}; empty when the file has none}
     * @throws MediaException.Malformed if that superbox is not a well-formed manifest store
     * @throws MediaException.LimitExceeded if it exceeds the {@linkplain MediaLimits#defaults() default limits}
     * @throws MediaException if the content cannot be handled for another reason
     */
    public Optional<C2paManifestStore> c2pa() throws MediaException {
        for (var box : jumbf) {
            if (box.type().equals(C2paManifestStore.TYPE)) {
                return Optional.of(C2paManifestStore.of(box));
            }
        }
        return Optional.empty();
    }

    /**
     * Returns whether the metadata records where the picture was taken: GPS coordinates in EXIF
     * or XMP, or place names in XMP or IPTC.
     *
     * @return {@code true} when a location is recorded
     */
    public boolean hasLocation() {
        if (exif().map(ExifData::hasLocation).orElse(false)) {
            return true;
        }
        if (xmp != null) {
            for (var property : xmp.properties()) {
                if (XmpLocations.isLocation(property)) {
                    return true;
                }
            }
        }
        return iptc != null && iptc.hasLocation();
    }

    /**
     * Returns whether the file holds no metadata at all.
     *
     * @return {@code true} without EXIF, XMP, IPTC, ICC profile, comments, text and JUMBF superboxes
     */
    public boolean isEmpty() {
        return exif == null && xmp == null && iptc == null && iccProfile == null && comments.isEmpty() && text.isEmpty()
                && jumbf.isEmpty();
    }

    /**
     * Returns the EXIF block without copying it.
     *
     * @return the block, or {@code null}
     */
    byte[] rawExif() {
        return exif;
    }

    @Override
    public String toString() {
        return "ImageMetadata[format=" + format + ", exif=" + (exif != null ? exif.length + " bytes" : "none") + ", xmp="
                + (xmp != null ? xmp.properties().size() + " properties" : "none") + ", iptc="
                + (iptc != null ? iptc.dataSets().size() + " data sets" : "none") + ", iccProfile="
                + (iccProfile != null ? iccProfile.length + " bytes" : "none") + ", comments=" + comments.size()
                + ", text=" + text.keySet() + ", jumbf=" + jumbf.size() + "]";
    }
}
