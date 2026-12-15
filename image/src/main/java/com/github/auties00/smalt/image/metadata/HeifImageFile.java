package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.internal.codec.XmpPackets;
import com.github.auties00.smalt.internal.edit.EditPlan;
import com.github.auties00.smalt.internal.heif.HeifFile;
import com.github.auties00.smalt.internal.heif.HeifProperty;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.XmpPacket;

import java.io.EOFException;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Reads the metadata of a HEIC or AVIF file: the {@code Exif} and XMP ({@code mime} item of type
 * {@code application/rdf+xml}) items that describe the primary item, and its ICC color
 * property; edits replace or remove the EXIF and XMP items and the ICC property through
 * {@link HeifMetaEditor}, in still images and in image sequences alike, and the C2PA manifest
 * store of the top-level C2PA {@code uuid} box.
 */
final class HeifImageFile<X extends Exception, Y extends Exception> implements ImageFile<X, Y> {
    /**
     * The source.
     */
    private final Input<X, Y, ?> source;

    /**
     * The resource bounds.
     */
    private final MediaLimits limits;

    /**
     * The parsed file.
     */
    private final HeifFile file;

    /**
     * The format, HEIC or AVIF.
     */
    private final ImageFormat format;

    /**
     * Parses the file's boxes.
     *
     * @param source the HEIF file
     * @param limits the resource bounds
     * @param format the format detected
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the boxes are corrupt
     * @throws MediaException.Unsupported.Feature if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws Y if the thread is interrupted while it waits for the input
     */
    HeifImageFile(Input<X, Y, ?> source, MediaLimits limits, ImageFormat format)
            throws X, MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded, Y {
        this.source = source;
        this.limits = limits;
        this.format = format;
        this.file = HeifFile.parse(source, limits, true, DataReferenceResolver.none());
    }

    @Override
    public boolean holdsC2pa() {
        return true;
    }

    /**
     * Reads the C2PA manifest store of the first top-level C2PA {@code uuid} box of purpose
     * {@code manifest}.
     *
     * @return the superbox in a list, or an empty list when the file has none
     */
    private List<JumbfBox> jumbf() throws X, MediaException, Y {
        var size = source.size();
        var position = 0L;
        for (var count = 0; count < limits.maxEntries() && size - position >= 8; count++) {
            var header = ImageFiles.readAvailable(source, position, 16);
            long boxSize = ByteArrays.u32be(header, 0);
            if (boxSize == 1 && header.length == 16) {
                boxSize = ByteArrays.i64be(header, 8);
            } else if (boxSize == 0) {
                boxSize = size - position;
            }
            if (boxSize < 8 || boxSize > size - position) {
                break;
            }
            if (header[4] == 'u' && header[5] == 'u' && header[6] == 'i' && header[7] == 'd') {
                var store = HeifMetaEditor.c2paStore(source, position, boxSize, limits);
                if (store != null) {
                    return List.of(store);
                }
            }
            position += boxSize;
        }
        return List.of();
    }

    @Override
    public ImageMetadata metadata() throws X, MediaException, Y {
        var primary = file.hasMeta() ? file.primaryItem() : null;
        if (primary == null) {
            return new ImageMetadata(format, null, null, null, null, List.of(), Map.of(), jumbf());
        }
        byte[] exif = null;
        XmpPacket xmp = null;
        for (var item : file.descriptionsOf(primary.id())) {
            if (!item.isLocated()) {
                continue;
            }
            if (item.type().equals("Exif") && exif == null) {
                exif = HeifFile.exifTiff(file.readItem(source, item, limits));
            } else if (item.type().equals("mime") && xmp == null
                    && item.contentType() != null && item.contentType().toLowerCase(Locale.ROOT).startsWith(HeifMetaEditor.XMP_TYPE)) {
                try {
                    xmp = XmpPackets.parse(file.readItem(source, item, limits), limits);
                } catch (MediaException.Malformed ignored) {
                    // a packet that does not parse is left out
                }
            }
        }
        var icc = primary.property(HeifProperty.ColorIcc.class);
        return new ImageMetadata(format, exif, xmp, null, icc != null ? icc.profile().clone() : null, List.of(), Map.of(),
                jumbf());
    }

    @Override
    public EditPlan plan(Resolved target) throws X, MediaException, Y {
        if ((target.iptc() instanceof ImageMetadataEdit.Change.Replace && target.iptcData() != null && !target.iptcData().isEmpty())
                || (target.comments() instanceof ImageMetadataEdit.Change.Replace && !target.commentList().isEmpty())
                || (target.text() instanceof ImageMetadataEdit.Change.Replace && !target.textEntries().isEmpty())) {
            throw ImageFiles.unsupported(format, "IPTC data, comments or text");
        }
        var replaceExif = !(target.exif() instanceof ImageMetadataEdit.Change.Keep);
        var replaceXmp = !(target.xmp() instanceof ImageMetadataEdit.Change.Keep);
        var replaceIcc = !(target.icc() instanceof ImageMetadataEdit.Change.Keep);
        if (replaceIcc && target.iccProfile() == null && metadata().iccProfile().isEmpty()) {
            replaceIcc = false;
        }
        if (!replaceExif && !replaceXmp && !replaceIcc && !target.changesC2pa()) {
            return EditPlan.builder().copy(0, source.size()).build();
        }
        return new HeifMetaEditor<>(source, limits).plan(replaceExif, target.exifBytes(), replaceXmp,
                target.xmpPacket() != null ? target.xmpPacket().toBytes() : null, replaceIcc, target.iccProfile(),
                target.changesC2pa(), target.c2paBytes());
    }
}
