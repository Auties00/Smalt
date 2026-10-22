/* Ports libavif 1.3.0 (src/write.c: avifEncoderIsMiniCompatible, avifEncoderWriteFileTypeBoxAndMiniBox,
   avifEncoderWriteMiniBox and avifEncoderWriteMiniHDRProperties). Copyright 2019 Joe Drago; BSD 2-Clause License.
   Modified for Smalt. */
package com.github.auties00.smalt.internal.heif;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.internal.bits.MsbBitWriter;
import com.github.auties00.smalt.internal.io.ByteWriter;
import com.github.auties00.smalt.internal.io.FourCc;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * Writes a still image in the low-overhead image file format (ISO/IEC 23008-12:2024 Amendment 2, clause O.4): a
 * {@code ftyp} box of major brand {@code mif3}, whose minor version names the coding, and a {@code MinimizedImageBox}
 * ({@code mini}) that codes in a few bits what a {@code meta} box spells out, followed by the item data. It is the
 * counterpart of {@link MinimizedImageBox}, which expands such a box back into the equivalent {@code meta} box.
 *
 * <p>The box holds one coded image with its codec configuration, size, chroma subsampling, bit depth, CICP color
 * description and range, ICC profile, display orientation, content light level and mastering display, an optional
 * alpha auxiliary image (straight or premultiplied), and Exif and XMP metadata. Images the box cannot describe (wider
 * or taller than 32768 samples, 4:4:0 chroma, a monochrome image with a matrix other than unspecified, chunks
 * larger than its size fields, Exif data that does not start with its TIFF header) are reported as not representable,
 * so the caller can write a regular {@code meta} box instead.
 *
 * @implNote This implementation follows libavif's {@code avifEncoderWriteMiniBox} ({@code src/write.c}, BSD-2): the
 * default color description of an image without explicit CICP values, the size flags, the chunk order, a 4:2:0 image
 * signaled with centered chroma, and an alpha codec configuration omitted when it equals the main one. Unlike
 * libavif 1.3.0, it signals the mastering display volume of the image too, and does not write gain maps, whose
 * syntax in the box differs between libavif 1.3.0 and the amendment.
 */
public final class MinimizedImageWriter {
    /**
     * The largest width or height the box codes.
     */
    private static final int MAX_DIMENSION = 1 << 15;

    /**
     * The largest ICC, Exif or XMP chunk the box codes.
     */
    private static final int MAX_METADATA = 1 << 20;

    /**
     * The bound of an item data chunk: the main data is at most this size, the alpha data below it.
     */
    private static final int MAX_ITEM_DATA = 1 << 28;

    /**
     * The bound of a codec configuration chunk, exclusive.
     */
    private static final int MAX_CODEC_CONFIG = 1 << 12;

    private MinimizedImageWriter() {
        throw new AssertionError();
    }

    /**
     * Describes the image a {@code mini} box holds.
     *
     * @param itemType the type of the coded items, for example {@code "av01"}
     * @param configType the type of their codec configuration property, for example {@code "av1C"}
     * @param minorVersion the minor version of the {@code ftyp} box, {@code "avif"} for AV1 or {@code "heic"} for
     * HEVC; the codec types are written explicitly unless it implies them
     * @param width the image width, in samples
     * @param height the image height, in samples
     * @param format the chroma format of the coded image
     * @param bitDepth the bit depth of the coded image, of its alpha image too
     * @param color the CICP color description and range of the coded image, with its content light level and
     * mastering display
     * @param icc the ICC profile, or {@code null}
     * @param orientation the display orientation
     * @param mainConfig the codec configuration record of the coded image
     * @param mainData the coded image
     * @param alphaConfig the codec configuration record of the alpha image, or {@code null} without alpha
     * @param alphaData the coded alpha image, or {@code null} without alpha
     * @param alphaPremultiplied whether the color is premultiplied by the alpha
     * @param exif the Exif metadata, starting with its TIFF header, or {@code null}
     * @param xmp the XMP packet, or {@code null}
     */
    public record Content(String itemType, String configType, String minorVersion, int width, int height,
                          ChromaFormat format, int bitDepth, ColorInfo color, byte[] icc, Orientation orientation,
                          byte[] mainConfig, byte[] mainData, byte[] alphaConfig, byte[] alphaData,
                          boolean alphaPremultiplied, byte[] exif, byte[] xmp) {
        /**
         * Checks the required components.
         */
        public Content {
            Objects.requireNonNull(itemType, "itemType");
            Objects.requireNonNull(configType, "configType");
            Objects.requireNonNull(minorVersion, "minorVersion");
            Objects.requireNonNull(format, "format");
            Objects.requireNonNull(color, "color");
            Objects.requireNonNull(orientation, "orientation");
            Objects.requireNonNull(mainConfig, "mainConfig");
            Objects.requireNonNull(mainData, "mainData");
            if ((alphaConfig == null) != (alphaData == null)) {
                throw new IllegalArgumentException("the alpha configuration and data go together");
            }
        }
    }

    /**
     * Writes the {@code ftyp} and {@code mini} boxes of an image, the whole file.
     *
     * @param content the image
     * @return the file, or empty when the box cannot describe the image
     */
    public static Optional<byte[]> write(Content content) {
        if (!representable(content)) {
            return Optional.empty();
        }
        var c = content;
        var hasAlpha = c.alphaData() != null;
        var hasIcc = c.icc() != null;
        var hasExif = c.exif() != null;
        var hasXmp = c.xmp() != null;
        var chroma = switch (c.format()) {
            case MONOCHROME -> 0;
            case YUV420 -> 1;
            case YUV422 -> 2;
            default -> 3;
        };
        var color = c.color();
        var defaultPrimaries = hasIcc ? ColorPrimaries.UNSPECIFIED : ColorPrimaries.BT709;
        var defaultTransfer = hasIcc ? TransferCharacteristics.UNSPECIFIED : TransferCharacteristics.SRGB;
        var defaultMatrix = chroma == 0 ? MatrixCoefficients.UNSPECIFIED : MatrixCoefficients.BT601;
        var explicitCicp = color.primaries() != defaultPrimaries || color.transfer() != defaultTransfer
                || color.matrix() != defaultMatrix;
        var implicitCodec = (c.minorVersion().equals("avif") && c.itemType().equals("av01")
                && c.configType().equals("av1C"))
                || (c.minorVersion().equals("heic") && c.itemType().equals("hvc1") && c.configType().equals("hvcC"));
        var hdr = hdrProperties(color);
        var hasHdr = hdr != null;

        var alphaConfigSize = hasAlpha && c.alphaData().length != 0 && !Arrays.equals(c.alphaConfig(), c.mainConfig())
                ? c.alphaConfig().length : 0;
        var largeDimensions = c.width() - 1 >= 1 << 7 || c.height() - 1 >= 1 << 7;
        var largeCodecConfig = c.mainConfig().length >= 1 << 3 || alphaConfigSize >= 1 << 3;
        var largeItemData = c.mainData().length - 1 >= 1 << 15 || (hasAlpha && c.alphaData().length >= 1 << 15);
        var largeMetadata = (hasIcc && c.icc().length - 1 >= 1 << 10) || (hasExif && c.exif().length - 1 >= 1 << 10)
                || (hasXmp && c.xmp().length - 1 >= 1 << 10);

        var bits = new MsbBitWriter(64);
        bits.write(0, 2);
        bits.writeBit(implicitCodec ? 0 : 1);
        bits.writeBit(0);
        bits.writeBit(color.range() == ColorRange.FULL ? 1 : 0);
        bits.writeBit(hasAlpha ? 1 : 0);
        bits.writeBit(explicitCicp ? 1 : 0);
        bits.writeBit(hasHdr ? 1 : 0);
        bits.writeBit(hasIcc ? 1 : 0);
        bits.writeBit(hasExif ? 1 : 0);
        bits.writeBit(hasXmp ? 1 : 0);
        bits.write(chroma, 2);
        bits.write(c.orientation().exifCode() - 1, 3);
        bits.writeBit(largeDimensions ? 1 : 0);
        var dimensionBits = largeDimensions ? 15 : 7;
        bits.write(c.width() - 1, dimensionBits);
        bits.write(c.height() - 1, dimensionBits);
        if (chroma == 1 || chroma == 2) {
            bits.writeBit(chroma == 1 ? 1 : 0); // chroma_is_horizontally_centered
        }
        if (chroma == 1) {
            bits.writeBit(1); // chroma_is_vertically_centered
        }
        bits.writeBit(c.bitDepth() > 8 ? 1 : 0);
        if (c.bitDepth() > 8) {
            bits.write(c.bitDepth() - 9, 3);
        }
        if (hasAlpha) {
            bits.writeBit(c.alphaPremultiplied() ? 1 : 0);
        }
        if (explicitCicp) {
            bits.write(color.primaries().code(), 8);
            bits.write(color.transfer().code(), 8);
            if (chroma != 0) {
                bits.write(color.matrix().code(), 8);
            }
        }
        if (!implicitCodec) {
            bits.write(FourCc.of(c.itemType()), 32);
            bits.write(FourCc.of(c.configType()), 32);
        }
        if (hasHdr) {
            bits.writeBit(0); // gainmap_flag
            bits.writeBit(hdr.clli() != null ? 1 : 0);
            bits.writeBit(hdr.mdcv() != null ? 1 : 0);
            bits.write(0, 4); // cclv_flag, amve_flag, reve_flag, ndwt_flag
            if (hdr.clli() != null) {
                writeBytes(bits, hdr.clli());
            }
            if (hdr.mdcv() != null) {
                writeBytes(bits, hdr.mdcv());
            }
        }
        if (hasIcc || hasExif || hasXmp) {
            bits.writeBit(largeMetadata ? 1 : 0);
        }
        bits.writeBit(largeCodecConfig ? 1 : 0);
        bits.writeBit(largeItemData ? 1 : 0);
        var metadataBits = largeMetadata ? 20 : 10;
        var codecConfigBits = largeCodecConfig ? 12 : 3;
        var itemDataBits = largeItemData ? 28 : 15;
        if (hasIcc) {
            bits.write(c.icc().length - 1, metadataBits);
        }
        bits.write(c.mainConfig().length, codecConfigBits);
        bits.write(c.mainData().length - 1, itemDataBits);
        if (hasAlpha) {
            bits.write(c.alphaData().length, itemDataBits);
            if (c.alphaData().length != 0) {
                bits.write(alphaConfigSize, codecConfigBits);
            }
        }
        if (hasExif || hasXmp) {
            bits.writeBit(0); // exif_xmp_compressed_flag
        }
        if (hasExif) {
            bits.write(c.exif().length - 1, metadataBits);
        }
        if (hasXmp) {
            bits.write(c.xmp().length - 1, metadataBits);
        }
        bits.alignWithZeros();

        var header = bits.toByteArray();
        var payload = new ByteWriter(header.length + c.mainConfig().length + c.mainData().length + 256);
        payload.bytes(header);
        payload.bytes(c.mainConfig());
        if (alphaConfigSize != 0) {
            payload.bytes(c.alphaConfig());
        }
        if (hasIcc) {
            payload.bytes(c.icc());
        }
        if (hasAlpha) {
            payload.bytes(c.alphaData());
        }
        payload.bytes(c.mainData());
        if (hasExif) {
            payload.bytes(c.exif());
        }
        if (hasXmp) {
            payload.bytes(c.xmp());
        }
        var mini = payload.toByteArray();
        var out = new ByteWriter(mini.length + 24);
        out.begin(FourCc.of("ftyp"));
        out.fourCc("mif3");
        out.fourCc(c.minorVersion());
        out.end();
        HeifWriter.box(out, "mini", mini);
        return Optional.of(out.toByteArray());
    }

    /**
     * Returns whether every field of an image fits the {@code mini} box.
     *
     * @param c the image
     * @return {@code true} when the box can describe it
     */
    private static boolean representable(Content c) {
        if (c.width() < 1 || c.height() < 1 || c.width() > MAX_DIMENSION || c.height() > MAX_DIMENSION) {
            return false;
        }
        if (c.format() == ChromaFormat.YUV440 || c.bitDepth() < 8 || c.bitDepth() > 16) {
            return false;
        }
        var color = c.color();
        if (color.primaries().code() > 255 || color.transfer().code() > 255 || color.matrix().code() > 255) {
            return false;
        }
        if (c.format() == ChromaFormat.MONOCHROME && color.matrix() != MatrixCoefficients.UNSPECIFIED) {
            return false;
        }
        if (c.mainData().length == 0 || c.mainData().length > MAX_ITEM_DATA
                || c.mainConfig().length >= MAX_CODEC_CONFIG) {
            return false;
        }
        if (c.alphaData() != null && (c.alphaData().length >= MAX_ITEM_DATA
                || c.alphaConfig().length >= MAX_CODEC_CONFIG)) {
            return false;
        }
        for (var chunk : new byte[][]{c.icc(), c.exif(), c.xmp()}) {
            if (chunk != null && (chunk.length == 0 || chunk.length > MAX_METADATA)) {
                return false;
            }
        }
        // the box stores the Exif data without the offset of its TIFF header, which must therefore be 0
        return c.exif() == null || tiffHeaderAt(c.exif(), 0);
    }

    /**
     * Returns whether a TIFF header starts at an offset.
     *
     * @param data the bytes
     * @param offset the index the header would start at
     * @return {@code true} for {@code II*\0} or {@code MM\0*}
     */
    private static boolean tiffHeaderAt(byte[] data, int offset) {
        if (data.length < offset + 4) {
            return false;
        }
        return (data[offset] == 'I' && data[offset + 1] == 'I' && data[offset + 2] == 42 && data[offset + 3] == 0)
                || (data[offset] == 'M' && data[offset + 1] == 'M' && data[offset + 2] == 0
                && data[offset + 3] == 42);
    }

    /**
     * The high dynamic range properties of an image, each its box payload.
     *
     * @param clli the content light level payload, or {@code null}
     * @param mdcv the mastering display color volume payload, or {@code null}
     */
    private record Hdr(byte[] clli, byte[] mdcv) {
    }

    /**
     * Returns the high dynamic range properties of a color description, as the {@code clli} and {@code mdcv}
     * properties of a {@code meta} box code them.
     *
     * @param color the color description
     * @return the properties, or {@code null} when it has neither
     */
    private static Hdr hdrProperties(ColorInfo color) {
        byte[] clli = null;
        byte[] mdcv = null;
        for (var property : HeifWriter.colorProperties(color, null)) {
            var box = property.box();
            var type = FourCc.toString(((box[4] & 0xFF) << 24) | ((box[5] & 0xFF) << 16) | ((box[6] & 0xFF) << 8)
                    | (box[7] & 0xFF));
            if (type.equals("clli")) {
                clli = Arrays.copyOfRange(box, 8, box.length);
            } else if (type.equals("mdcv")) {
                mdcv = Arrays.copyOfRange(box, 8, box.length);
            }
        }
        return clli == null && mdcv == null ? null : new Hdr(clli, mdcv);
    }

    /**
     * Writes bytes as 8-bit fields.
     *
     * @param bits the writer
     * @param bytes the bytes to write
     */
    private static void writeBytes(MsbBitWriter bits, byte[] bytes) {
        for (var b : bytes) {
            bits.write(b & 0xFF, 8);
        }
    }
}
