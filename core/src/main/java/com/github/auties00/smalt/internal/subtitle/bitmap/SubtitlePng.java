package com.github.auties00.smalt.internal.subtitle.bitmap;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.internal.limits.LimitChecks;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Decodes the PNG datastreams of subtitle images (W3C Portable Network Graphics, third edition) into 8-bit RGBA with
 * straight alpha, as the IMSC image profile and SMPTE-TT carry them.
 *
 * <p>Every color type and bit depth is read, interlaced (Adam7) or not, with a {@code tRNS} chunk's transparency;
 * 16-bit samples are rounded to 8 bits. The colors are taken as sRGB, as subtitle images are authored: the
 * ancillary color chunks ({@code gAMA}, {@code cHRM}, {@code iCCP}, {@code sRGB}) and every other ancillary chunk are
 * skipped. The CRC of every chunk is checked.
 */
public final class SubtitlePng {
    /**
     * The PNG signature.
     */
    private static final byte[] SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};

    /**
     * The starting column, row, column step and row step of each Adam7 pass.
     */
    private static final int[][] PASSES = {{0, 0, 8, 8}, {4, 0, 8, 8}, {0, 4, 4, 8}, {2, 0, 4, 4}, {0, 2, 2, 4},
            {1, 0, 2, 2}, {0, 1, 1, 2}};

    private SubtitlePng() {
        throw new AssertionError();
    }

    /**
     * Returns whether bytes start with the PNG signature.
     *
     * @param data the bytes
     * @return {@code true} for a PNG datastream
     */
    public static boolean isPng(byte[] data) {
        if (data.length < SIGNATURE.length) {
            return false;
        }
        for (var index = 0; index < SIGNATURE.length; index++) {
            if (data[index] != SIGNATURE[index]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Decodes a PNG datastream.
     *
     * @param data the datastream
     * @param limits the bounds of the picture
     * @return the picture, 8-bit RGBA with alpha
     * @throws MediaException.Malformed if the datastream is not a valid PNG image
     * @throws MediaException.Unsupported.Feature if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if the picture exceeds the limits
     */
    public static RgbaPicture decode(byte[] data, MediaLimits limits)
            throws MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        if (!isPng(data)) {
            throw new MediaException.Malformed("the subtitle image is not a PNG datastream");
        }
        var position = SIGNATURE.length;
        Header header = null;
        byte[] palette = null;
        byte[] transparency = null;
        var compressed = new ByteArrayOutputStream();
        var ended = false;
        while (!ended) {
            if (data.length - position < 12) {
                throw new MediaException.Malformed("the PNG image ends inside a chunk");
            }
            var length = u32(data, position);
            if (length > data.length - position - 12) {
                throw new MediaException.Malformed("a PNG chunk overruns the image");
            }
            var length32 = (int) length;
            var type = new String(data, position + 4, 4, StandardCharsets.ISO_8859_1);
            var crc = new CRC32();
            crc.update(data, position + 4, 4 + length32);
            if (crc.getValue() != u32(data, position + 8 + length32)) {
                throw new MediaException.Malformed("the PNG chunk " + type + " fails its CRC");
            }
            var body = position + 8;
            switch (type) {
                case "IHDR" -> {
                    if (header != null || length32 != 13) {
                        throw new MediaException.Malformed("the PNG image has an invalid IHDR chunk");
                    }
                    header = header(data, body, limits);
                }
                case "PLTE" -> {
                    if (length32 == 0 || length32 % 3 != 0 || length32 > 768) {
                        throw new MediaException.Malformed("the PNG image has an invalid palette");
                    }
                    palette = Arrays.copyOfRange(data, body, body + length32);
                }
                case "tRNS" -> transparency = Arrays.copyOfRange(data, body, body + length32);
                case "IDAT" -> compressed.write(data, body, length32);
                case "IEND" -> ended = true;
                default -> {
                    if ((data[position + 4] & 0x20) == 0) {
                        throw new MediaException.Unsupported.Feature("subtitles", "the PNG image has the unknown critical chunk "
                                + type);
                    }
                }
            }
            if (header == null && !type.equals("IHDR")) {
                throw new MediaException.Malformed("the PNG image does not start with IHDR");
            }
            position = body + length32 + 4;
        }
        if (header.colorType == 3 && palette == null) {
            throw new MediaException.Malformed("the indexed PNG image has no palette");
        }
        var raw = inflate(compressed.toByteArray(), header.rawSize(), limits);
        var picture = RgbaPicture.allocate(header.width, header.height, true);
        if (header.interlaced) {
            var offset = 0;
            for (var pass : PASSES) {
                var columns = (header.width - pass[0] + pass[2] - 1) / pass[2];
                var rows = (header.height - pass[1] + pass[3] - 1) / pass[3];
                if (columns <= 0 || rows <= 0) {
                    continue;
                }
                offset = unfilter(raw, offset, header, columns, rows, pass, palette, transparency, picture);
            }
        } else {
            unfilter(raw, 0, header, header.width, header.height, new int[]{0, 0, 1, 1}, palette, transparency,
                    picture);
        }
        return picture;
    }

    /**
     * Holds the image header.
     *
     * @param width the width in pixels
     * @param height the height in pixels
     * @param depth the bit depth
     * @param colorType the color type: 0 gray, 2 RGB, 3 indexed, 4 gray and alpha, 6 RGBA
     * @param interlaced whether the image is Adam7 interlaced
     */
    private record Header(int width, int height, int depth, int colorType, boolean interlaced) {
        /**
         * {@return the samples of a pixel}
         */
        int channels() {
            return switch (colorType) {
                case 2 -> 3;
                case 4 -> 2;
                case 6 -> 4;
                default -> 1;
            };
        }

        /**
         * Returns the bytes of a filtered row, without its filter type byte.
         *
         * @param columns the pixels of the row
         * @return the bytes
         */
        int rowBytes(int columns) {
            return (int) (((long) columns * channels() * depth + 7) / 8);
        }

        /**
         * {@return the bytes of the decompressed image data, filter type bytes included}
         */
        long rawSize() {
            if (!interlaced) {
                return (long) height * (rowBytes(width) + 1);
            }
            var size = 0L;
            for (var pass : PASSES) {
                var columns = (width - pass[0] + pass[2] - 1) / pass[2];
                var rows = (height - pass[1] + pass[3] - 1) / pass[3];
                if (columns > 0 && rows > 0) {
                    size += (long) rows * (rowBytes(columns) + 1);
                }
            }
            return size;
        }
    }

    /**
     * Reads and validates the image header.
     *
     * @param data the datastream
     * @param offset the start of the {@code IHDR} data
     * @param limits the bounds of the picture
     * @return the header
     */
    private static Header header(byte[] data, int offset, MediaLimits limits) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        var width = u32(data, offset);
        var height = u32(data, offset + 4);
        if (width == 0 || height == 0 || width > Integer.MAX_VALUE || height > Integer.MAX_VALUE) {
            throw new MediaException.Malformed("the PNG image has an invalid size " + width + "x" + height);
        }
        LimitChecks.checkPicture(limits, (int) width, (int) height);
        var depth = data[offset + 8] & 0xFF;
        var colorType = data[offset + 9] & 0xFF;
        var valid = switch (colorType) {
            case 0 -> depth == 1 || depth == 2 || depth == 4 || depth == 8 || depth == 16;
            case 3 -> depth == 1 || depth == 2 || depth == 4 || depth == 8;
            case 2, 4, 6 -> depth == 8 || depth == 16;
            default -> false;
        };
        if (!valid || data[offset + 10] != 0 || data[offset + 11] != 0 || (data[offset + 12] & 0xFF) > 1) {
            throw new MediaException.Malformed("the PNG image has an invalid header");
        }
        return new Header((int) width, (int) height, depth, colorType, data[offset + 12] == 1);
    }

    /**
     * Decompresses the image data.
     *
     * @param compressed the concatenated {@code IDAT} data
     * @param size the bytes the image needs
     * @param limits the bounds of the allocation
     * @return the decompressed bytes, exactly {@code size} of them
     */
    private static byte[] inflate(byte[] compressed, long size, MediaLimits limits) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        LimitChecks.checkAllocation(limits, size);
        var raw = new byte[(int) size];
        var inflater = new Inflater();
        try {
            inflater.setInput(compressed);
            var filled = 0;
            while (filled < raw.length) {
                var read = inflater.inflate(raw, filled, raw.length - filled);
                if (read == 0 && (inflater.finished() || inflater.needsInput() || inflater.needsDictionary())) {
                    throw new MediaException.Malformed("the PNG image data ends early");
                }
                filled += read;
            }
        } catch (DataFormatException exception) {
            throw new MediaException.Malformed("the PNG image data is not a zlib stream", exception);
        } finally {
            inflater.end();
        }
        return raw;
    }

    /**
     * Reverses the filters of the rows of one pass and stores its pixels.
     *
     * @param raw the decompressed data
     * @param offset the start of the pass
     * @param header the image header
     * @param columns the pixels of each row of the pass
     * @param rows the rows of the pass
     * @param pass the starting column, row, column step and row step of the pass
     * @param palette the palette, or {@code null}
     * @param transparency the {@code tRNS} data, or {@code null}
     * @param picture receives the pixels
     * @return the end of the pass
     */
    private static int unfilter(byte[] raw, int offset, Header header, int columns, int rows, int[] pass,
                                byte[] palette, byte[] transparency, RgbaPicture picture)
            throws MediaException.Malformed {
        var rowBytes = header.rowBytes(columns);
        var bpp = Math.max(1, header.channels() * header.depth / 8);
        var previous = new byte[rowBytes];
        var current = new byte[rowBytes];
        for (var row = 0; row < rows; row++) {
            var filter = raw[offset] & 0xFF;
            System.arraycopy(raw, offset + 1, current, 0, rowBytes);
            offset += rowBytes + 1;
            for (var index = 0; index < rowBytes; index++) {
                var left = index >= bpp ? current[index - bpp] & 0xFF : 0;
                var up = previous[index] & 0xFF;
                var corner = index >= bpp ? previous[index - bpp] & 0xFF : 0;
                var predictor = switch (filter) {
                    case 0 -> 0;
                    case 1 -> left;
                    case 2 -> up;
                    case 3 -> (left + up) >>> 1;
                    case 4 -> paeth(left, up, corner);
                    default -> throw new MediaException.Malformed("the PNG image has the filter type " + filter);
                };
                current[index] = (byte) (current[index] + predictor);
            }
            store(current, header, columns, pass[1] + row * pass[3], pass, palette, transparency, picture);
            var swap = previous;
            previous = current;
            current = swap;
        }
        return offset;
    }

    /**
     * Returns the Paeth predictor.
     *
     * @param a the byte to the left
     * @param b the byte above
     * @param c the byte above and to the left
     * @return the predictor
     */
    private static int paeth(int a, int b, int c) {
        var p = a + b - c;
        var pa = Math.abs(p - a);
        var pb = Math.abs(p - b);
        var pc = Math.abs(p - c);
        return pa <= pb && pa <= pc ? a : pb <= pc ? b : c;
    }

    /**
     * Converts one unfiltered row to RGBA and stores it.
     *
     * @param line the unfiltered row
     * @param header the image header
     * @param columns the pixels of the row
     * @param y the image row
     * @param pass the starting column, row, column step and row step of the pass
     * @param palette the palette, or {@code null}
     * @param transparency the {@code tRNS} data, or {@code null}
     * @param picture receives the pixels
     */
    private static void store(byte[] line, Header header, int columns, int y, int[] pass, byte[] palette,
                              byte[] transparency, RgbaPicture picture) throws MediaException.Malformed {
        var pixels = picture.pixels();
        var stride = picture.stride();
        var depth = header.depth;
        var maximum = (1 << Math.min(depth, 8)) - 1;
        for (var column = 0; column < columns; column++) {
            var target = y * stride + (pass[0] + column * pass[2]) * 4;
            int red;
            int green;
            int blue;
            var alpha = 255;
            switch (header.colorType) {
                case 0 -> {
                    var gray = sample(line, column, depth);
                    if (transparency != null && transparency.length >= 2 && gray == u16(transparency, 0)) {
                        alpha = 0;
                    }
                    red = green = blue = eight(gray, depth, maximum);
                }
                case 2 -> {
                    var r = sample(line, column * 3, depth);
                    var g = sample(line, column * 3 + 1, depth);
                    var b = sample(line, column * 3 + 2, depth);
                    if (transparency != null && transparency.length >= 6 && r == u16(transparency, 0)
                            && g == u16(transparency, 2) && b == u16(transparency, 4)) {
                        alpha = 0;
                    }
                    red = eight(r, depth, maximum);
                    green = eight(g, depth, maximum);
                    blue = eight(b, depth, maximum);
                }
                case 3 -> {
                    var index = sample(line, column, depth);
                    if (index * 3 + 2 >= palette.length) {
                        throw new MediaException.Malformed("the PNG image uses the missing palette entry " + index);
                    }
                    red = palette[index * 3] & 0xFF;
                    green = palette[index * 3 + 1] & 0xFF;
                    blue = palette[index * 3 + 2] & 0xFF;
                    alpha = transparency != null && index < transparency.length ? transparency[index] & 0xFF : 255;
                }
                case 4 -> {
                    red = green = blue = eight(sample(line, column * 2, depth), depth, maximum);
                    alpha = eight(sample(line, column * 2 + 1, depth), depth, maximum);
                }
                default -> {
                    red = eight(sample(line, column * 4, depth), depth, maximum);
                    green = eight(sample(line, column * 4 + 1, depth), depth, maximum);
                    blue = eight(sample(line, column * 4 + 2, depth), depth, maximum);
                    alpha = eight(sample(line, column * 4 + 3, depth), depth, maximum);
                }
            }
            pixels[target] = (byte) red;
            pixels[target + 1] = (byte) green;
            pixels[target + 2] = (byte) blue;
            pixels[target + 3] = (byte) alpha;
        }
    }

    /**
     * Reads one sample of a row.
     *
     * @param line the unfiltered row
     * @param index the index of the sample in the row
     * @param depth the bit depth
     * @return the sample
     */
    private static int sample(byte[] line, int index, int depth) {
        return switch (depth) {
            case 16 -> u16(line, index * 2);
            case 8 -> line[index] & 0xFF;
            default -> {
                var bit = index * depth;
                yield (line[bit >>> 3] & 0xFF) >>> (8 - depth - (bit & 7)) & (1 << depth) - 1;
            }
        };
    }

    /**
     * Scales a sample to 8 bits.
     *
     * @param value the sample
     * @param depth the bit depth
     * @param maximum the largest sample of a depth of at most 8 bits
     * @return the 8-bit value, rounded
     */
    private static int eight(int value, int depth, int maximum) {
        if (depth == 16) {
            return (value * 255 + 32767) / 65535;
        }
        return depth == 8 ? value : (value * 255 + maximum / 2) / maximum;
    }

    private static int u16(byte[] data, int offset) {
        return (data[offset] & 0xFF) << 8 | data[offset + 1] & 0xFF;
    }

    private static long u32(byte[] data, int offset) {
        return (data[offset] & 0xFFL) << 24 | (data[offset + 1] & 0xFF) << 16 | (data[offset + 2] & 0xFF) << 8
                | data[offset + 3] & 0xFF;
    }
}
