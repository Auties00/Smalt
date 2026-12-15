package com.github.auties00.smalt.desktop.imageio;

import com.github.auties00.smalt.desktop.internal.Interruptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.io.MediaSource;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * Finds the thumbnail of an EXIF block, the image its thumbnail directory ({@code IFD1}) locates, and adds
 * a JPEG thumbnail to a block.
 *
 * <p>A JPEG thumbnail ({@code JPEGInterchangeFormat} and {@code JPEGInterchangeFormatLength}) and an
 * uncompressed chunky 8-bit RGB thumbnail (compression 1, photometric interpretation 2) are found; a block
 * without a thumbnail directory, a thumbnail of another kind and a damaged directory give none.
 */
final class ExifThumbnails {
    /**
     * The {@code ImageWidth} tag.
     */
    private static final int IMAGE_WIDTH = 0x0100;

    /**
     * The {@code ImageLength} tag.
     */
    private static final int IMAGE_LENGTH = 0x0101;

    /**
     * The {@code BitsPerSample} tag.
     */
    private static final int BITS_PER_SAMPLE = 0x0102;

    /**
     * The {@code Compression} tag.
     */
    private static final int COMPRESSION = 0x0103;

    /**
     * The {@code PhotometricInterpretation} tag.
     */
    private static final int PHOTOMETRIC = 0x0106;

    /**
     * The {@code StripOffsets} tag.
     */
    private static final int STRIP_OFFSETS = 0x0111;

    /**
     * The {@code SamplesPerPixel} tag.
     */
    private static final int SAMPLES_PER_PIXEL = 0x0115;

    /**
     * The {@code StripByteCounts} tag.
     */
    private static final int STRIP_BYTE_COUNTS = 0x0117;

    /**
     * The {@code PlanarConfiguration} tag.
     */
    private static final int PLANAR_CONFIGURATION = 0x011C;

    /**
     * The {@code JPEGInterchangeFormat} tag.
     */
    private static final int JPEG_OFFSET = 0x0201;

    /**
     * The {@code JPEGInterchangeFormatLength} tag.
     */
    private static final int JPEG_LENGTH = 0x0202;

    /**
     * The most entries a directory may declare.
     */
    private static final int MAX_ENTRIES = 1024;

    /**
     * The {@code Orientation} tag.
     */
    private static final int ORIENTATION = 0x0112;

    /**
     * The {@code XResolution} tag.
     */
    private static final int X_RESOLUTION = 0x011A;

    /**
     * The {@code YResolution} tag.
     */
    private static final int Y_RESOLUTION = 0x011B;

    /**
     * The {@code ResolutionUnit} tag.
     */
    private static final int RESOLUTION_UNIT = 0x0128;

    /**
     * The TIFF {@code SHORT} field type.
     */
    private static final int SHORT = 3;

    /**
     * The TIFF {@code LONG} field type.
     */
    private static final int LONG = 4;

    /**
     * The TIFF {@code RATIONAL} field type.
     */
    private static final int RATIONAL = 5;

    /**
     * The {@code Compression} value of a JPEG thumbnail.
     */
    private static final int JPEG_COMPRESSION = 6;

    /**
     * The entries of the thumbnail directory {@link #withThumbnail} writes.
     */
    private static final int THUMBNAIL_ENTRIES = 6;

    /**
     * The block.
     */
    private final byte[] tiff;

    /**
     * Whether the block is big-endian.
     */
    private final boolean bigEndian;

    /**
     * Constructs a reader of a block.
     *
     * @param tiff the block
     * @param bigEndian whether the block is big-endian
     */
    private ExifThumbnails(byte[] tiff, boolean bigEndian) {
        this.tiff = tiff;
        this.bigEndian = bigEndian;
    }

    /**
     * Returns the thumbnail of an EXIF block.
     *
     * @param exif the block, a TIFF structure starting with its byte-order mark
     * @return the thumbnail, or empty when the block has none the class finds
     */
    static Optional<ImageThumbnail> find(byte[] exif) throws IOException {
        if (exif.length < 8) {
            return Optional.empty();
        }
        boolean bigEndian;
        if (exif[0] == 'I' && exif[1] == 'I') {
            bigEndian = false;
        } else if (exif[0] == 'M' && exif[1] == 'M') {
            bigEndian = true;
        } else {
            return Optional.empty();
        }
        try {
            return new ExifThumbnails(exif, bigEndian).thumbnail();
        } catch (Outside _) {
            return Optional.empty();
        }
    }

    /**
     * Returns an EXIF block whose thumbnail is a JPEG image.
     *
     * <p>A new thumbnail directory ({@code IFD1}) is appended to the block and linked from {@code IFD0},
     * holding the entries EXIF 3.0 requires of a JPEG thumbnail: {@code Compression} 6, {@code XResolution}
     * and {@code YResolution} 72, {@code ResolutionUnit} 2 (inches), {@code JPEGInterchangeFormat} and
     * {@code JPEGInterchangeFormatLength}, followed by the JPEG data. The rest of the block is kept byte for
     * byte, so its offsets stay valid; a thumbnail directory the block already links is left unreferenced,
     * with its data. Without a block, the result is a little-endian block whose {@code IFD0} holds only
     * {@code Orientation} 1 (normal).
     *
     * @param exif the block, a TIFF structure starting with its byte-order mark, or {@code null} for none
     * @param jpeg the thumbnail, a complete JPEG file
     * @return the block with the thumbnail
     * @throws IllegalArgumentException if {@code exif} is not a TIFF structure whose first directory lies
     * inside it
     */
    static byte[] withThumbnail(byte[] exif, byte[] jpeg) {
        Objects.requireNonNull(jpeg, "jpeg");
        var base = exif != null ? exif : minimalBlock();
        boolean bigEndian;
        if (base.length >= 8 && base[0] == 'I' && base[1] == 'I') {
            bigEndian = false;
        } else if (base.length >= 8 && base[0] == 'M' && base[1] == 'M') {
            bigEndian = true;
        } else {
            throw new IllegalArgumentException("the EXIF block does not start with a TIFF byte-order mark");
        }
        var reader = new ExifThumbnails(base, bigEndian);
        long link;
        try {
            if (reader.u16(2) != 42) {
                throw new IllegalArgumentException("the EXIF block is not a TIFF structure");
            }
            var ifd0 = reader.u32(4);
            if (ifd0 < 8) {
                throw new Outside();
            }
            link = ifd0 + 2 + 12L * reader.u16(ifd0);
            reader.check(link, 4);
        } catch (Outside _) {
            throw new IllegalArgumentException("the first directory of the EXIF block lies outside it");
        }
        // TIFF aligns directories and values on word boundaries
        var start = base.length + (base.length & 1);
        var rationals = start + 2 + 12 * THUMBNAIL_ENTRIES + 4;
        var data = rationals + 16;
        var result = Arrays.copyOf(base, Math.addExact(data, jpeg.length));
        var writer = new ExifThumbnails(result, bigEndian);
        writer.put32((int) link, start);
        writer.put16(start, THUMBNAIL_ENTRIES);
        var entry = start + 2;
        writer.putEntry(entry, COMPRESSION, SHORT, JPEG_COMPRESSION);
        writer.putEntry(entry + 12, X_RESOLUTION, RATIONAL, rationals);
        writer.putEntry(entry + 24, Y_RESOLUTION, RATIONAL, rationals + 8);
        writer.putEntry(entry + 36, RESOLUTION_UNIT, SHORT, 2);
        writer.putEntry(entry + 48, JPEG_OFFSET, LONG, data);
        writer.putEntry(entry + 60, JPEG_LENGTH, LONG, jpeg.length);
        writer.put32(entry + 72, 0);
        for (var rational = rationals; rational < data; rational += 8) {
            writer.put32(rational, 72);
            writer.put32(rational + 4, 1);
        }
        System.arraycopy(jpeg, 0, result, data, jpeg.length);
        return result;
    }

    /**
     * Returns a little-endian block whose only directory holds {@code Orientation} 1.
     *
     * @return the block
     */
    private static byte[] minimalBlock() {
        var block = new byte[8 + 2 + 12 + 4];
        block[0] = 'I';
        block[1] = 'I';
        var writer = new ExifThumbnails(block, false);
        writer.put16(2, 42);
        writer.put32(4, 8);
        writer.put16(8, 1);
        writer.putEntry(10, ORIENTATION, SHORT, 1);
        return block;
    }

    /**
     * Writes a directory entry of one value.
     *
     * @param at the offset of the entry
     * @param tag the tag number
     * @param type the field type, {@code SHORT}, {@code LONG} or {@code RATIONAL}
     * @param value the value, or the offset of a {@code RATIONAL} value, which does not fit in the entry
     */
    private void putEntry(int at, int tag, int type, long value) {
        put16(at, tag);
        put16(at + 2, type);
        put32(at + 4, 1);
        if (type == SHORT) {
            // a SHORT value is left-justified in the 4-byte value field
            put16(at + 8, (int) value);
            put16(at + 10, 0);
        } else {
            put32(at + 8, value);
        }
    }

    /**
     * Writes an unsigned 16-bit value in the block's byte order.
     *
     * @param offset the offset of the first byte
     * @param value the value, of which the low 16 bits are written
     */
    private void put16(int offset, int value) {
        if (bigEndian) {
            tiff[offset] = (byte) (value >>> 8);
            tiff[offset + 1] = (byte) value;
        } else {
            tiff[offset] = (byte) value;
            tiff[offset + 1] = (byte) (value >>> 8);
        }
    }

    /**
     * Writes an unsigned 32-bit value in the block's byte order.
     *
     * @param offset the offset of the first byte
     * @param value the value, of which the low 32 bits are written
     */
    private void put32(int offset, long value) {
        if (bigEndian) {
            put16(offset, (int) (value >>> 16));
            put16(offset + 2, (int) value);
        } else {
            put16(offset, (int) value);
            put16(offset + 2, (int) (value >>> 16));
        }
    }

    /**
     * Locates the thumbnail directory and reads its thumbnail.
     *
     * @return the thumbnail, or empty
     * @throws IOException if reading the source fails
     * @throws Outside if a directory or a value lies outside the block
     */
    private Optional<ImageThumbnail> thumbnail() throws IOException, Outside {
        try {
            if (u16(2) != 42) {
                return Optional.empty();
            }
            var ifd0 = u32(4);
            var count0 = u16(ifd0);
            if (count0 > MAX_ENTRIES) {
                return Optional.empty();
            }
            var ifd1 = u32(ifd0 + 2 + 12L * count0);
            if (ifd1 == 0 || ifd1 == ifd0) {
                return Optional.empty();
            }
            var count = u16(ifd1);
            if (count > MAX_ENTRIES) {
                return Optional.empty();
            }
            var values = new long[0x0203];
            Arrays.fill(values, -1);
            long[] stripOffsets = null;
            long[] stripCounts = null;
            var bitsAllEight = true;
            for (var i = 0; i < count; i++) {
                var entry = ifd1 + 2 + 12L * i;
                var tag = u16(entry);
                var type = u16(entry + 2);
                var length = u32(entry + 4);
                if (tag == STRIP_OFFSETS || tag == STRIP_BYTE_COUNTS) {
                    var array = values(entry, type, length);
                    if (tag == STRIP_OFFSETS) {
                        stripOffsets = array;
                    } else {
                        stripCounts = array;
                    }
                } else if (tag == BITS_PER_SAMPLE) {
                    for (var bits : values(entry, type, length)) {
                        bitsAllEight &= bits == 8;
                    }
                } else if (tag < values.length && length >= 1) {
                    // entries of other types, such as the RATIONAL resolutions of every thumbnail directory,
                    // are skipped
                    var value = values(entry, type, length);
                    if (value.length >= 1) {
                        values[tag] = value[0];
                    }
                }
            }
            if (values[JPEG_OFFSET] >= 0 && values[JPEG_LENGTH] > 0) {
                var jpeg = slice(values[JPEG_OFFSET], values[JPEG_LENGTH]);
                if (jpeg == null) {
                    return Optional.empty();
                }
                try {
                    var source = MediaSource.of(jpeg);
                    if (Images.detect(source).filter(ImageFormat.JPEG::equals).isEmpty()) {
                        return Optional.empty();
                    }
                    var info = Images.probe(source);
                    return Optional.of(new ImageThumbnail.Jpeg(jpeg, info.width(), info.height()));
                } catch (MediaException | EOFException exception) {
                    return Optional.empty();
                }
            }
            var width = values[IMAGE_WIDTH];
            var height = values[IMAGE_LENGTH];
            if (values[COMPRESSION] == 1 && values[PHOTOMETRIC] == 2 && width > 0 && height > 0 && bitsAllEight
                    && (values[SAMPLES_PER_PIXEL] == 3 || values[SAMPLES_PER_PIXEL] == -1)
                    && (values[PLANAR_CONFIGURATION] == 1 || values[PLANAR_CONFIGURATION] == -1)
                    && stripOffsets != null && stripCounts != null && stripOffsets.length == stripCounts.length) {
                // strips lie in the block and do not overlap, so the samples fit in it
                if (width > tiff.length || height > tiff.length / 3 / width) {
                    return Optional.empty();
                }
                var size = width * height * 3;
                var samples = new ByteArrayOutputStream();
                for (var strip = 0; strip < stripOffsets.length && samples.size() < size; strip++) {
                    var data = slice(stripOffsets[strip], stripCounts[strip]);
                    if (data == null) {
                        return Optional.empty();
                    }
                    samples.writeBytes(data);
                }
                if (samples.size() < size) {
                    return Optional.empty();
                }
                return Optional.of(new ImageThumbnail.Rgb(Arrays.copyOf(samples.toByteArray(), (int) size), (int) width,
                        (int) height));
            }
            return Optional.empty();
        } catch (InterruptedException exception) {
            throw Interruptions.restore(exception);
        }
    }

    /**
     * Reads the values of a directory entry of the SHORT or LONG type.
     *
     * @param entry the offset of the entry
     * @param type the field type
     * @param count the number of values to read
     * @return the values, empty for another type
     * @throws Outside if the values lie outside the block
     */
    private long[] values(long entry, int type, long count) throws Outside {
        var size = switch (type) {
            case 3 -> 2;
            case 4 -> 4;
            default -> 0;
        };
        if (size == 0 || count > MAX_ENTRIES * 64L) {
            return new long[0];
        }
        var total = size * count;
        var at = total <= 4 ? entry + 8 : u32(entry + 8);
        check(at, total);
        var result = new long[(int) count];
        for (var i = 0; i < count; i++) {
            result[i] = size == 2 ? u16(at + 2L * i) : u32(at + 4L * i);
        }
        return result;
    }

    /**
     * Returns a range of the block.
     *
     * @param offset the offset of the first byte
     * @param length the number of bytes
     * @return a copy of the range, or {@code null} when it is not inside the block
     */
    private byte[] slice(long offset, long length) {
        if (offset < 0 || length <= 0 || offset + length > tiff.length) {
            return null;
        }
        return Arrays.copyOfRange(tiff, (int) offset, (int) (offset + length));
    }

    /**
     * Reads an unsigned 16-bit value in the block's byte order.
     *
     * @param offset the offset of the first byte
     * @return the value
     * @throws Outside if the value lies outside the block
     */
    private int u16(long offset) throws Outside {
        check(offset, 2);
        var at = (int) offset;
        var first = tiff[at] & 0xFF;
        var second = tiff[at + 1] & 0xFF;
        return bigEndian ? first << 8 | second : second << 8 | first;
    }

    /**
     * Reads an unsigned 32-bit value in the block's byte order.
     *
     * @param offset the offset of the first byte
     * @return the value
     * @throws Outside if the value lies outside the block
     */
    private long u32(long offset) throws Outside {
        var first = u16(offset);
        var second = u16(offset + 2);
        return bigEndian ? (long) first << 16 | second : (long) second << 16 | first;
    }

    /**
     * Checks that a range lies within the block.
     *
     * @param offset the offset of the first byte
     * @param length the number of bytes
     * @throws Outside if it does not
     */
    private void check(long offset, long length) throws Outside {
        if (offset < 0 || length < 0 || offset > tiff.length - length) {
            throw new Outside();
        }
    }

    /**
     * Signals that a structure of the block points outside it.
     */
    private static final class Outside extends Exception {
        /**
         * Constructs the signal, without a stack trace.
         */
        private Outside() {
            super(null, null, false, false);
        }
    }
}
