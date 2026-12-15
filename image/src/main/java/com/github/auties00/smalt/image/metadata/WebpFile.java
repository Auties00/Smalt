package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.webp.WebpContainer;
import com.github.auties00.smalt.internal.codec.XmpPackets;
import com.github.auties00.smalt.internal.edit.EditPlan;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.XmpPacket;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Reads and rewrites the {@code EXIF}, {@code XMP } and {@code ICCP} chunks of a WebP file
 * through {@link WebpContainer}, which keeps the image chunks unchanged and the {@code VP8X}
 * flags consistent.
 *
 * <p>The C2PA manifest store is the content of a {@code C2PA} chunk, which ends the RIFF payload
 * (C2PA Technical Specification 2.2, A.3.6); a new store replaces the chunks of the old one and
 * is appended after every other chunk.
 */
final class WebpFile<X extends Exception, Y extends Exception> implements ImageFile<X, Y> {
    /**
     * The four-character code of the chunk of the C2PA manifest store.
     */
    private static final String C2PA = "C2PA";

    /**
     * The whole file.
     */
    private final byte[] file;

    private final MediaLimits limits;

    /**
     * Reads and validates the file.
     *
     * @param source the WebP file
     * @param limits the resource bounds
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the RIFF structure is invalid
     * @throws MediaException if the content cannot be handled for another reason
     * @throws Y if the thread is interrupted while it waits for the input
     */
    WebpFile(Input<X, Y, ?> source, MediaLimits limits) throws X, MediaException, Y {
        this.limits = limits;
        this.file = ImageFiles.read(source, 0, source.size(), limits);
        WebpContainer.parse(file);
    }

    @Override
    public boolean holdsC2pa() {
        return true;
    }

    @Override
    public ImageMetadata metadata() throws MediaException {
        var exif = WebpContainer.exif(file).orElse(null);
        if (exif != null && exif.length >= 6 && exif[0] == 'E' && exif[1] == 'x' && exif[2] == 'i' && exif[3] == 'f'
                && exif[4] == 0 && exif[5] == 0) {
            exif = Arrays.copyOfRange(exif, 6, exif.length);
        }
        var xmpBytes = WebpContainer.xmp(file).orElse(null);
        XmpPacket xmp = null;
        if (xmpBytes != null) {
            try {
                xmp = XmpPackets.parse(xmpBytes, limits);
            } catch (MediaException.Malformed ignored) {
                // a packet that does not parse is left out
            }
        }
        var icc = WebpContainer.iccProfile(file).orElse(null);
        var jumbf = new ArrayList<JumbfBox>();
        for (var chunk : WebpContainer.parse(file)) {
            if (chunk.fourCc().equals(C2PA)) {
                jumbf.addAll(ImageFiles.c2pa(file, chunk.payloadOffset(), chunk.size(), limits));
            }
        }
        return new ImageMetadata(ImageFormat.WEBP, exif, xmp, null, icc, List.of(), Map.of(), jumbf);
    }

    /**
     * Rebuilds a file without its {@code C2PA} chunks, with a new one appended when there is a store.
     *
     * @param webp the WebP file
     * @param store the superbox of the new store, or {@code null} to remove it
     * @return the new file
     */
    private static byte[] withC2pa(byte[] webp, byte[] store) throws MediaException {
        var out = new ByteArrayOutputStream(webp.length + (store != null ? store.length + 9 : 0));
        out.write(webp, 0, 12);
        for (var chunk : WebpContainer.parse(webp)) {
            if (!chunk.fourCc().equals(C2PA)) {
                out.write(webp, chunk.offset(), Math.min(chunk.end(), webp.length) - chunk.offset());
                for (var pad = webp.length; pad < chunk.end(); pad++) {
                    out.write(0);
                }
            }
        }
        if (store != null) {
            var header = new byte[8];
            System.arraycopy(C2PA.getBytes(StandardCharsets.ISO_8859_1), 0, header, 0, 4);
            ByteArrays.put32le(header, 4, store.length);
            out.writeBytes(header);
            out.writeBytes(store);
            if ((store.length & 1) != 0) {
                out.write(0);
            }
        }
        var result = out.toByteArray();
        if (result.length - 8L > 0xFFFF_FFFFL) {
            throw new MediaException.CapacityExceeded("WebP file of " + result.length + " bytes exceeds a RIFF file");
        }
        ByteArrays.put32le(result, 4, result.length - 8L);
        return result;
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
        var result = file;
        if (!(target.exif() instanceof ImageMetadataEdit.Change.Keep)) {
            var exif = target.exifBytes();
            result = exif != null ? WebpContainer.withExif(result, exif) : WebpContainer.removeExif(result);
        }
        if (!(target.icc() instanceof ImageMetadataEdit.Change.Keep)) {
            var icc = target.iccProfile();
            result = icc != null ? WebpContainer.withIccProfile(result, icc) : WebpContainer.removeIccProfile(result);
        }
        if (!(target.xmp() instanceof ImageMetadataEdit.Change.Keep)) {
            result = target.xmpPacket() != null ? WebpContainer.withXmp(result, target.xmpPacket().toBytes())
                    : WebpContainer.removeXmp(result);
        }
        if (target.changesC2pa()) {
            result = withC2pa(result, target.c2paBytes());
        }
        if (result == file) {
            return EditPlan.builder().copy(0, file.length).build();
        }
        return EditPlan.builder().bytes(result).build();
    }
}
